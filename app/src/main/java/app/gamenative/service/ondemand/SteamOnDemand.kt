package app.gamenative.service.ondemand

import android.app.ActivityManager
import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Build
import app.gamenative.BuildConfig
import app.gamenative.SingleGame
import app.gamenative.service.SteamService
import app.gamenative.service.download.GameDownloadService
import app.gamenative.ui.util.SnackbarManager
import app.gamenative.utils.DepotManifestFiles
import com.winlator.container.Container
import com.winlator.core.GPUInformation
import com.winlator.core.envvars.EnvVars
import `in`.dragonbra.javasteam.steam.cdn.Client
import `in`.dragonbra.javasteam.steam.cdn.Server
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.types.DepotManifest
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/** Connects [OnDemandInstall] with Steam, the installed game and the running session. */
object SteamOnDemand {
    class DepotRequest(val id: Int, val gid: Long, val key: ByteArray, val requestCode: Long)

    /** What the size dialog shows: about 8 GB at first, and room for the data that playing adds. */
    const val DOWNLOAD_BYTES = 8_500_000_000L
    const val INSTALL_BYTES = 40_000_000_000L

    /** Older data goes when a session starts above this, so that the session's new data still ends below 80 GB. */
    private const val KEEP_BYTES = 60_000_000_000L
    private const val FREE_FOR_SESSION_BYTES = 10_000_000_000L

    private const val INSTALL_GIVE_UP_MS = 600_000L

    private const val STATE_FILE = ".DepotDownloader/ondemand.json"
    private const val LIBRARY = "libgnondemand.so"
    private const val MAX_LOG_BYTES = 2L * 1024 * 1024

    /**
     * Path of Exile 2 data that a session reads only in part. In several hours of play it opened about a fifth of it.
     * The DirectX 12 shaders are not in the list, because the game goes through nearly all shaders of its renderer.
     */
    private val dataFolders = listOf(
        "bundles2/highq/",
        "bundles2/streaming/",
        "bundles2/shadersvulkan/",
        "bundles2/shadersdx11/",
        "fmod/",
        "art/videos/",
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val support = ConcurrentHashMap<String, Boolean>()

    @Volatile private var logFile: File? = null
    private var session: AutoCloseable? = null

    internal fun isOnDemand(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return !lower.endsWith(".dll") && !lower.endsWith(".exe") && dataFolders.any { lower.startsWith(it) }
    }

    /** Whether [appId] can be installed this way into [installDir]. Needs storage with sparse files and unix modes. */
    fun isSupported(appId: Int, installDir: String): Boolean {
        if (appId != SingleGame.STEAM_APP_ID) return false
        val base = generateSequence(File(installDir)) { it.parentFile }.firstOrNull { it.isDirectory } ?: return false
        return support.getOrPut(base.path) { Placeholder.worksIn(base) }
    }

    fun isInstalled(installDir: String): Boolean = File(installDir, STATE_FILE).isFile

    /** Downloads or updates [requests] of the game in [installDir]. Blocks its thread. */
    suspend fun install(
        context: Context,
        installDir: String,
        requests: List<DepotRequest>,
        steamClient: SteamClient,
        servers: List<Server>,
        verify: Boolean,
        onStart: (requiredBytes: Long) -> Unit,
        onBytes: (Long) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        startLog(context, if (verify) "Überprüfung" else "Installation")
        log("Depots ${requests.map { it.id }}, ${servers.size} Server, frei ${File(installDir).usableSpaceOfParent() shr 20} MiB")
        val hosts = hostUrls(servers)
        if (hosts.isEmpty()) throw IOException("Steam returned no download servers")
        val depots = Client(steamClient).use { cdn ->
            requests.map { OnDemandDepot(it.id, it.key, downloadManifest(cdn, it, servers)) }
        }
        val installed = DepotManifestFiles.installedManifests(installDir)
        val previous = requests.mapNotNull { request ->
            val gid = installed[request.id] ?: return@mapNotNull null
            loadManifest(installDir, request.id, gid.toLong(), request.key)?.let { request.id to it }
        }.toMap()

        OnDemandInstall(File(installDir), depots, hosts, http, ::isOnDemand, INSTALL_GIVE_UP_MS, ::log).use { install ->
            onStart(install.requiredBytes)
            log("Manifeste geladen, nötig ${install.requiredBytes shr 20} MiB, vorheriger Stand ${previous.keys}")
            install.install(previous, verify, onBytes, isCancelled)
        }

        val completed = DepotManifestFiles.completedDir(installDir).apply { mkdirs() }
        for ((request, depot) in requests.zip(depots)) {
            val name = "${request.id}_${request.gid.toULong()}.manifest"
            depot.manifest.saveToFile(File(completed, name).path)
            completed.listFiles { file -> file.name.startsWith("${request.id}_") && file.name != name }?.forEach { it.delete() }
        }
        saveState(installDir, requests, hosts)
        log("Installation fertig")
    }

    private fun File.usableSpaceOfParent(): Long =
        generateSequence(this) { it.parentFile }.firstOrNull { it.exists() }?.usableSpace ?: 0L

    /** Ends the requests of a cancelled download now, so that it can be resumed at once. */
    fun cancelRequests() = http.dispatcher.cancelAll()

    /** Notes why a download did not start or stopped, and tells the player. */
    fun reportDownloadProblem(context: Context, appId: Int, problem: String) {
        if (appId != SingleGame.STEAM_APP_ID) return
        if (logFile == null) startLog(context, "Download")
        log("FEHLER Download: $problem")
        SnackbarManager.show("Download angehalten: $problem")
    }

    private suspend fun downloadManifest(cdn: Client, request: DepotRequest, servers: List<Server>): DepotManifest {
        var last: Exception? = null
        for (server in servers.filter { !it.steamChinaOnly }.take(6)) {
            try {
                val manifest = cdn.downloadManifestFuture(request.id, request.gid, request.requestCode, server, request.key).await()
                if (manifest.filenamesEncrypted && !manifest.decryptFilenames(request.key)) throw IOException("file names stay encrypted")
                return manifest
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                Timber.w(e, "Manifest of depot ${request.id} failed on ${server.host}")
            }
        }
        throw IOException("Could not download the manifest of depot ${request.id}: ${last?.message}", last)
    }

    private fun loadManifest(installDir: String, depotId: Int, gid: Long, key: ByteArray): DepotManifest? =
        DepotManifest.loadFromFile(DepotManifestFiles.manifestFile(installDir, depotId, gid).path)
            ?.takeIf { !it.filenamesEncrypted || it.decryptFilenames(key) }

    private fun hostUrls(servers: List<Server>): List<String> = servers
        .filter { !it.steamChinaOnly }
        .mapNotNull { server -> (server.vHost?.ifEmpty { null } ?: server.host)?.ifEmpty { null } }
        .distinct()
        // Some caches only answer without TLS. Every chunk is encrypted and checked anyway.
        .let { names -> names.map { "https://$it" } + names.map { "http://$it" } }

    private fun saveState(installDir: String, requests: List<DepotRequest>, hosts: List<String>) {
        val file = File(installDir, STATE_FILE)
        val keys = if (file.isFile) JSONObject(file.readText()).getJSONObject("keys") else JSONObject()
        requests.forEach { request -> keys.put("${request.id}", request.key.joinToString("") { "%02x".format(it) }) }
        val temp = File(file.path + ".tmp")
        temp.writeText(JSONObject().put("keys", keys).put("hosts", JSONArray(hosts)).toString())
        if (!temp.renameTo(file)) throw IOException("Could not save $file")
    }

    /**
     * Serves the placeholders of the game in [container] while it runs, and adds the library that asks for them to
     * [envVars]. Does nothing for a normal install. Throws when the game would read empty files.
     */
    @JvmStatic
    fun prepareLaunch(context: Context, container: Container, envVars: EnvVars) {
        if (container.id != "STEAM_${SingleGame.STEAM_APP_ID}") return
        startLog(context, "Start")
        log(
            "Wine ${container.wineVersion}, ${container.containerVariant}, ${container.dxWrapper}, ${container.dxWrapperConfig}, " +
                "Treiber ${container.graphicsDriver} ${container.graphicsDriverConfig}, ${container.screenSize}",
        )
        val installDir = SteamService.getAppDirPath(SingleGame.STEAM_APP_ID)
        val state = File(installDir, STATE_FILE)
        if (!state.isFile) {
            log("Normale Installation ohne Nachladen in $installDir")
            return
        }
        val library = File(context.applicationInfo.nativeLibraryDir, LIBRARY)
        check(library.isFile) { fail("$LIBRARY fehlt") }
        // x86-64 Wine reads through box64, which does not see preloaded functions.
        check(container.wineVersion.contains("arm64ec")) {
            fail("Das Nachladen braucht eine arm64ec-Version von Proton, eingestellt ist ${container.wineVersion}")
        }

        val json = JSONObject(state.readText())
        val keys = json.getJSONObject("keys")
        val gids = DepotManifestFiles.installedManifests(installDir)
        val depots = keys.keys().asSequence().map { id ->
            val key = keys.getString(id).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val manifest = gids[id.toInt()]?.let { loadManifest(installDir, id.toInt(), it.toLong(), key) }
            OnDemandDepot(id.toInt(), key, checkNotNull(manifest) { fail("Manifest von Depot $id fehlt") })
        }.toList()
        val hosts = json.getJSONArray("hosts").let { array -> List(array.length()) { array.getString(it) } }

        synchronized(this) {
            session?.close()
            session = null
            val install = OnDemandInstall(File(installDir), depots, hosts, http, ::isOnDemand, log = ::log)
            val free = File(installDir).usableSpace
            val keep = RemoteSettings.cached(context)?.keepGb?.let { it * 1_000_000_000L } ?: KEEP_BYTES
            val used = install.trimTo(keep)
            if (free < FREE_FOR_SESSION_BYTES) install.trimTo(used - (FREE_FOR_SESSION_BYTES - free))

            val name = "gamenative-ondemand-${android.os.Process.myPid()}-${System.nanoTime()}"
            session = Session(name, install)
            thread(name = "ondemand-hosts") {
                val fresh = runCatching { runBlocking { hostUrls(GameDownloadService.cdnServers()) } }.getOrDefault(emptyList())
                if (fresh.isNotEmpty()) install.hosts = fresh
                log("${install.hosts.size} Steam-Server")
            }
            // Last in the list: a library that hooks the same functions for its own files keeps going first.
            val preload = envVars.get("LD_PRELOAD")
            envVars.put("LD_PRELOAD", if (preload.isEmpty()) library.path else "$preload:${library.path}")
            envVars.put("GN_ONDEMAND_SOCKET", name)
        }
        log("Nachladen bereit")
    }

    private class Session(name: String, private val install: OnDemandInstall) : AutoCloseable {
        private val server = LocalServerSocket(name)
        private val pool = Executors.newCachedThreadPool()

        @Volatile private var closed = false

        init {
            thread(name = "ondemand-server", isDaemon = true) {
                while (!closed) {
                    val client = try {
                        server.accept()
                    } catch (e: IOException) {
                        if (!closed) log("FEHLER Server: ${e.message}")
                        break
                    }
                    if (closed) client.close() else pool.execute { answer(client) }
                }
                server.close()
            }
        }

        private fun answer(client: LocalSocket) = client.use {
            val ok = runCatching {
                val path = it.inputStream.bufferedReader().readLine() ?: return@runCatching false
                val name = install.nameOf(path)
                if (name == null) log("FEHLER unbekannte Datei $path")
                name != null && install.fetch(name)
            }.onFailure { e -> log("FEHLER Anfrage: $e") }.getOrDefault(false)
            runCatching { it.outputStream.write(if (ok) '1'.code else '0'.code) }
            Unit
        }

        override fun close() {
            closed = true
            // accept() only returns for a connection, so make one.
            runCatching { LocalSocket().use { it.connect(server.localSocketAddress) } }
            pool.shutdownNow()
            install.close()
        }
    }

    fun reportFile(context: Context): File = File(context.cacheDir, "poe2_protokoll.txt")

    private fun startLog(context: Context, title: String) {
        val file = reportFile(context)
        if (file.length() > MAX_LOG_BYTES) file.delete()
        logFile = file
        val memory = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
        val gpu = runCatching { GPUInformation.getRenderer(context) }.getOrNull()
        log(
            "\n===== $title =====\nApp ${BuildConfig.VERSION_NAME}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, " +
                "Chip ${Build.HARDWARE}, GPU $gpu, RAM ${memory.totalMem shr 20} MiB (frei ${memory.availMem shr 20})",
        )
    }

    private fun fail(message: String): String = message.also { log("FEHLER $it") }

    fun log(message: String) {
        Timber.tag("OnDemand").i(message)
        val file = logFile ?: return
        val time = SimpleDateFormat("dd.MM. HH:mm:ss", Locale.GERMANY).format(Date())
        synchronized(support) { runCatching { file.appendText("$time $message\n") } }
    }
}
