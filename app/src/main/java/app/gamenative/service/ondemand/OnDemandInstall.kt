package app.gamenative.service.ondemand

import `in`.dragonbra.javasteam.enums.EDepotFileFlag
import `in`.dragonbra.javasteam.steam.cdn.DepotChunk
import `in`.dragonbra.javasteam.types.ChunkData
import `in`.dragonbra.javasteam.types.DepotManifest
import `in`.dragonbra.javasteam.types.FileData
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request

/** One depot of the game: what its files are and how to decrypt them. */
class OnDemandDepot(val id: Int, val key: ByteArray, val manifest: DepotManifest)

/**
 * Marks a file that has its final size but no data. The sticky bit means nothing on a regular file, stays with the
 * inode, and can be read with one fstat, which is what `cpp/ondemand/ondemand_hooks.c` does before each read.
 */
internal object Placeholder {
    private const val STICKY = 0x200 // S_ISVTX
    private const val OWNER_READ_WRITE = 0x180 // 0600

    fun isMarked(file: File): Boolean =
        (Files.getAttribute(file.toPath(), "unix:mode") as Int) and STICKY != 0

    fun mark(file: File) = setMode(file, OWNER_READ_WRITE or STICKY)

    fun clear(file: File) = setMode(file, OWNER_READ_WRITE)

    private fun setMode(file: File, mode: Int) {
        Files.setAttribute(file.toPath(), "unix:mode", mode)
    }

    /** Makes [file] a placeholder of [size]. The mark comes first, so an interruption never leaves unmarked zeros. */
    fun create(file: File, size: Long) {
        file.parentFile?.mkdirs()
        if (!file.exists()) file.createNewFile()
        mark(file)
        RandomAccessFile(file, "rw").use {
            it.setLength(0)
            it.setLength(size)
        }
    }

    /** Whether [dir] keeps the mark. Cards and shared storage do not, and those also reserve space for empty files. */
    fun worksIn(dir: File): Boolean = runCatching {
        dir.mkdirs()
        val probe = File(dir, ".ondemand_probe")
        try {
            create(probe, PROBE_BYTES)
            val marked = isMarked(probe)
            clear(probe)
            marked && !isMarked(probe)
        } finally {
            probe.delete()
        }
    }.getOrDefault(false)

    private const val PROBE_BYTES = 4096L
}

/**
 * A Steam install whose big data files are downloaded when the game first reads them. Every file exists with its right
 * name and size from the start; the ones [isOnDemand] accepts begin as [Placeholder]s. The bytes are Steam's own,
 * checked chunk by chunk.
 */
class OnDemandInstall(
    root: File,
    private val depots: List<OnDemandDepot>,
    @Volatile var hosts: List<String>,
    private val http: OkHttpClient,
    private val isOnDemand: (String) -> Boolean,
    private val giveUpAfterMs: Long = 120_000,
    private val log: (String) -> Unit = {},
) : AutoCloseable {
    /** Told about the bytes of required files while they arrive. */
    @Volatile private var onRequiredBytes: ((Long) -> Unit)? = null

    private class Entry(val depot: OnDemandDepot, val data: FileData)

    private val root = root.canonicalFile
    private val entries: Map<String, Entry> = buildMap {
        for (depot in depots) {
            for (file in depot.manifest.files) {
                val name = relativeName(file.fileName)
                if (name != null && EDepotFileFlag.Directory !in file.flags) put(name, Entry(depot, file))
            }
        }
    }
    private val running = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
    private val chunkPool = Executors.newFixedThreadPool(CHUNK_THREADS)
    private val filePool = Executors.newFixedThreadPool(FILE_THREADS)

    /** Bytes that [install] has to have on disk before the game can start. */
    val requiredBytes: Long = entries.filterKeys { !isOnDemand(it) }.values.sumOf { it.data.totalSize }

    /**
     * Creates or updates the install. Files the game needs at once are downloaded or checked, the others become
     * placeholders. Data that is already there and still current stays. [previous] is the installed build, by depot id.
     * Data files of a download without a recorded build are dropped: they may be incomplete, and checking them all
     * can take longer than loading the few that are needed.
     */
    fun install(
        previous: Map<Int, DepotManifest>,
        verifyAll: Boolean,
        onBytes: (Long) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        val old = previous.values.flatMap { it.files }.mapNotNull { file -> relativeName(file.fileName)?.let { it to file } }.toMap()
        for (depot in depots) {
            for (file in depot.manifest.files) {
                if (EDepotFileFlag.Directory in file.flags) relativeName(file.fileName)?.let { File(root, it).mkdirs() }
            }
        }

        // The placeholders come first: they free the space that a full download may have left without room.
        for ((name, entry) in entries) {
            if (!isOnDemand(name)) continue
            if (isCancelled()) throw CancellationException("cancelled")
            val file = File(root, name)
            if (!keepsData(file, entry.data, old[name], verifyAll)) Placeholder.create(file, entry.data.totalSize)
        }

        onRequiredBytes = onBytes
        val kept = AtomicInteger()
        val jobs = mutableListOf<Future<*>>()
        for ((name, entry) in entries) {
            if (isOnDemand(name)) continue
            val file = File(root, name)
            jobs += filePool.submit {
                if (isCancelled()) throw CancellationException("cancelled")
                if (isComplete(file, entry.data) && hasHash(file, entry.data.fileHash)) {
                    kept.incrementAndGet()
                    onBytes(entry.data.totalSize)
                } else {
                    Placeholder.create(file, entry.data.totalSize)
                    download(file, entry, isCancelled)
                }
            }
        }
        try {
            jobs.forEach { it.get() }
            log("${jobs.size} nötige Dateien fertig, ${kept.get()} waren schon da")
        } catch (e: ExecutionException) {
            jobs.forEach { it.cancel(false) }
            if (isCancelled()) throw CancellationException("cancelled")
            throw e.cause ?: e
        }

        // Only names of the same depots: a depot that was not part of this run keeps its files.
        for ((name, _) in old) {
            if (name !in entries) File(root, name).delete()
        }
    }

    private fun keepsData(file: File, data: FileData, old: FileData?, verify: Boolean): Boolean {
        if (!file.isFile || file.length() != data.totalSize) return false
        if (Placeholder.isMarked(file)) return true
        if (old == null) return false
        if (verify) return hasHash(file, data.fileHash)
        return old.fileHash.contentEquals(data.fileHash)
    }

    private fun isComplete(file: File, data: FileData) =
        file.isFile && file.length() == data.totalSize && !Placeholder.isMarked(file)

    /** The name inside the install of [path], or null when it is not a file of the game. */
    fun nameOf(path: String): String? {
        val name = File(path).canonicalFile.relativeToOrNull(root)?.invariantSeparatorsPath
        return name?.takeIf { it in entries }
    }

    /** Downloads [name] when it is still a placeholder. Callers that ask for the same file wait for one download. */
    fun fetch(name: String, isCancelled: () -> Boolean = { false }): Boolean {
        val entry = entries[name] ?: return false
        val mine = CompletableFuture<Boolean>()
        running.putIfAbsent(name, mine)?.let { return it.get() }
        var ok = false
        try {
            val file = File(root, name)
            if (!isComplete(file, entry.data)) {
                val start = System.nanoTime()
                download(file, entry, isCancelled)
                log("geladen $name ${entry.data.totalSize / 1024} KiB in ${(System.nanoTime() - start) / 1_000_000} ms")
            }
            ok = true
        } catch (e: IOException) {
            log("FEHLER $name: ${e.message}")
        } finally {
            running.remove(name)
            mine.complete(ok)
        }
        return ok
    }

    private fun download(file: File, entry: Entry, isCancelled: () -> Boolean) {
        val size = entry.data.totalSize
        if (root.usableSpace < size + MIN_FREE_BYTES) throw IOException("Speicher voll, ${root.usableSpace / MIB} MiB frei")
        val progress = onRequiredBytes
        FileChannel.open(file.toPath(), StandardOpenOption.WRITE).use { channel ->
            val chunks = entry.data.chunks.map { chunk ->
                chunkPool.submit {
                    writeFully(channel, loadChunk(entry.depot, chunk, isCancelled), chunk.offset)
                    progress?.invoke(chunk.uncompressedLength.toLong())
                }
            }
            var failure: Throwable? = null
            for (chunk in chunks) {
                try {
                    chunk.get()
                } catch (e: ExecutionException) {
                    failure = failure ?: e.cause
                }
            }
            failure?.let { throw it as? IOException ?: IOException(it) }
            // Data before mark: after a power loss an unmarked file must never hold zeros.
            channel.force(false)
        }
        Placeholder.clear(file)
    }

    private fun writeFully(channel: FileChannel, data: ByteArray, offset: Long) {
        val buffer = ByteBuffer.wrap(data)
        while (buffer.hasRemaining()) channel.write(buffer, offset + buffer.position())
    }

    private fun loadChunk(depot: OnDemandDepot, chunk: ChunkData, isCancelled: () -> Boolean): ByteArray {
        val id = chunk.chunkID?.joinToString("") { "%02x".format(it) } ?: throw IOException("Chunk without id")
        val deadline = System.nanoTime() + giveUpAfterMs * 1_000_000
        var attempt = 0
        while (true) {
            if (isCancelled()) throw CancellationException("cancelled")
            val servers = hosts
            if (servers.isEmpty()) throw IOException("Keine Steam-Server bekannt")
            val host = servers[(id.hashCode() + attempt).mod(servers.size)]
            try {
                val request = Request.Builder().url("$host/depot/${depot.id}/chunk/$id").build()
                val body = http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    response.body.bytes()
                }
                val out = ByteArray(chunk.uncompressedLength)
                // process() decrypts, unpacks and compares the checksum; it throws when one of them fails.
                val written = DepotChunk.process(chunk, body, out, depot.key)
                if (written != out.size) throw IOException("Chunk has $written of ${out.size} bytes")
                return out
            } catch (e: Exception) {
                attempt++
                if (System.nanoTime() >= deadline) throw IOException("Chunk $id: ${e.message}", e)
                if (attempt == 1 || attempt % 10 == 0) log("Versuch $attempt bei $host: ${e.message}")
                Thread.sleep(minOf(100L * attempt, 2_000L))
            }
        }
    }

    /**
     * Turns the data files that were downloaded longest ago back into placeholders until the install takes at most
     * [limitBytes]. Only call this while the game is not running.
     */
    fun trimTo(limitBytes: Long): Long {
        val loaded = entries.mapNotNull { (name, entry) ->
            val file = File(root, name)
            if (isComplete(file, entry.data)) name to file else null
        }
        var used = loaded.sumOf { it.second.length() }
        val before = used
        for ((name, file) in loaded.filter { isOnDemand(it.first) }.sortedBy { it.second.lastModified() }) {
            if (used <= limitBytes) break
            val size = entries.getValue(name).data.totalSize
            Placeholder.create(file, size)
            used -= size
        }
        log("belegt ${used / MIB} MiB, freigegeben ${(before - used) / MIB} MiB, frei ${root.usableSpace / MIB} MiB")
        return used
    }

    override fun close() {
        filePool.shutdownNow()
        chunkPool.shutdownNow()
    }

    companion object {
        private const val CHUNK_THREADS = 24
        private const val FILE_THREADS = 8
        private const val MIB = 1024 * 1024
        private const val MIN_FREE_BYTES = 1024L * MIB

        internal fun relativeName(manifestName: String): String? {
            val name = manifestName.replace('\\', '/').trimEnd('\u0000', '\n').trim('/')
            return name.takeIf { it.isNotEmpty() && it.split('/').none { part -> part == ".." || part.isEmpty() } }
        }

        internal fun hasHash(file: File, sha1: ByteArray): Boolean {
            val digest = MessageDigest.getInstance("SHA-1")
            val buffer = ByteArray(1 shl 18)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().contentEquals(sha1)
        }
    }
}
