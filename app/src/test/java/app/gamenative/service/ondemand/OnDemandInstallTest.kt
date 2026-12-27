package app.gamenative.service.ondemand

import `in`.dragonbra.javasteam.enums.EDepotFileFlag
import `in`.dragonbra.javasteam.types.ChunkData
import `in`.dragonbra.javasteam.types.DepotManifest
import `in`.dragonbra.javasteam.types.FileData
import `in`.dragonbra.javasteam.util.Adler32
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OnDemandInstallTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val key = Random(1).nextBytes(32)
    private val chunks = ConcurrentHashMap<String, ByteArray>()
    private val requests = AtomicInteger()
    private val failuresLeft = AtomicInteger()
    private val server = MockWebServer()
    private lateinit var root: File

    @Before
    fun setUp() {
        root = temp.newFolder()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.incrementAndGet()
                if (failuresLeft.getAndDecrement() > 0) return MockResponse(code = 503)
                val data = chunks[request.url.pathSegments.last()] ?: return MockResponse(code = 404)
                return MockResponse.Builder().body(Buffer().write(data)).build()
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private fun sha1(data: ByteArray) = MessageDigest.getInstance("SHA-1").digest(data)

    private fun chunk(data: ByteArray, offset: Long): ChunkData {
        val zip = ByteArrayOutputStream()
        ZipOutputStream(zip).use {
            // Steam's zips name the sizes up front, which java.util.zip only does for stored entries.
            it.putNextEntry(
                ZipEntry("z").apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                },
            )
            it.write(data)
            it.closeEntry()
        }
        val aes = SecretKeySpec(key, "AES")
        val iv = Random(offset).nextBytes(16)
        val body = Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(Cipher.ENCRYPT_MODE, aes, IvParameterSpec(iv)) }
            .doFinal(zip.toByteArray())
        val head = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, aes) }.doFinal(iv)
        val id = sha1(data)
        chunks[id.joinToString("") { "%02x".format(it) }] = head + body
        return ChunkData(id, Adler32.calculate(data), offset, head.size + body.size, data.size)
    }

    private fun manifest(files: Map<String, ByteArray>) = DepotManifest().apply {
        this.files = ArrayList(
            files.map { (name, data) ->
                var offset = 0L
                val parts = data.toList().chunked(CHUNK).mapTo(mutableListOf()) { part ->
                    chunk(part.toByteArray(), offset).also { offset += part.size }
                }
                FileData(name, sha1(name.toByteArray()), parts, EnumSet.noneOf(EDepotFileFlag::class.java), data.size.toLong(), sha1(data), null)
            },
        )
    }

    private fun open(manifest: DepotManifest, giveUpAfterMs: Long = 5_000) = OnDemandInstall(
        root,
        listOf(OnDemandDepot(7, key, manifest)),
        listOf(server.url("/").toString().trimEnd('/')),
        OkHttpClient(),
        { it.startsWith("Data/") },
        giveUpAfterMs,
        ::println,
    )

    private fun OnDemandInstall.install(previous: DepotManifest? = null, verify: Boolean = false, onBytes: (Long) -> Unit = {}) =
        install(previous?.let { mapOf(7 to it) }.orEmpty(), verify, onBytes, { false })

    private val exe = Random(2).nextBytes(100_000)
    private val big = Random(3).nextBytes(150_000)
    private val other = Random(4).nextBytes(50_000)
    private val build = mapOf("Game.exe" to exe, "Data\\a.bin" to big, "Data\\b.bin" to other)

    @Test
    fun install_downloadsRequiredFiles_andLeavesPlaceholders() {
        open(manifest(build)).use { it.install() }
        assertArrayEquals(exe, File(root, "Game.exe").readBytes())
        val data = File(root, "Data/a.bin")
        assertEquals(big.size.toLong(), data.length())
        assertTrue(Placeholder.isMarked(data))
        assertFalse(Placeholder.isMarked(File(root, "Game.exe")))
    }

    @Test
    fun fetch_writesTheRealBytes_onceForManyReaders() {
        open(manifest(build)).use { install ->
            install.install()
            requests.set(0)
            val pool = Executors.newFixedThreadPool(8)
            val results = (1..8).map { pool.submit<Boolean> { install.fetch("Data/a.bin") } }.map { it.get(10, TimeUnit.SECONDS) }
            pool.shutdown()
            assertTrue(results.all { it })
            assertEquals(3, requests.get())
        }
        assertArrayEquals(big, File(root, "Data/a.bin").readBytes())
        assertFalse(Placeholder.isMarked(File(root, "Data/a.bin")))
    }

    @Test
    fun install_resumes_andFreesTheDataOfAFullDownload() {
        File(root, "Data").mkdirs()
        // Right size, but nothing says that this older download ever finished.
        File(root, "Data/a.bin").writeBytes(ByteArray(big.size))
        File(root, "Game.exe").writeBytes(exe)
        val done = AtomicLong()
        open(manifest(build + ("Other.exe" to other))).use { install ->
            install.install { done.addAndGet(it) }
            assertEquals(install.requiredBytes, done.get())
        }
        assertEquals(1, requests.get())
        assertTrue(Placeholder.isMarked(File(root, "Data/a.bin")))
        assertArrayEquals(other, File(root, "Other.exe").readBytes())
    }

    @Test
    fun fetch_retriesAfterServerErrors() {
        open(manifest(build)).use { install ->
            install.install()
            failuresLeft.set(4)
            assertTrue(install.fetch("Data/a.bin"))
        }
        assertArrayEquals(big, File(root, "Data/a.bin").readBytes())
    }

    @Test
    fun fetch_neverAcceptsDamagedData() {
        val build = manifest(build)
        chunks.replaceAll { _, data -> data.clone().also { it[data.size / 2] = (it[data.size / 2] + 1).toByte() } }
        open(build, giveUpAfterMs = 300).use { install ->
            Placeholder.create(File(root, "Data/a.bin"), big.size.toLong())
            assertFalse(install.fetch("Data/a.bin"))
        }
        assertTrue(Placeholder.isMarked(File(root, "Data/a.bin")))
    }

    @Test
    fun update_keepsUnchangedData_resetsChangedData_andRemovesOldFiles() {
        val first = manifest(build + ("Data\\old.bin" to other))
        open(first).use {
            it.install()
            assertTrue(it.fetch("Data/a.bin") && it.fetch("Data/b.bin"))
        }
        val changed = Random(5).nextBytes(60_000)
        open(manifest(mapOf("Game.exe" to exe, "Data\\a.bin" to big, "Data\\b.bin" to changed))).use { it.install(previous = first) }
        assertArrayEquals(big, File(root, "Data/a.bin").readBytes())
        assertTrue(Placeholder.isMarked(File(root, "Data/b.bin")))
        assertEquals(changed.size.toLong(), File(root, "Data/b.bin").length())
        assertFalse(File(root, "Data/old.bin").exists())
    }

    @Test
    fun verify_replacesDamagedFiles() {
        val build = manifest(build)
        open(build).use {
            it.install()
            it.fetch("Data/a.bin")
        }
        for (name in listOf("Game.exe", "Data/a.bin")) File(root, name).let { file ->
            file.writeBytes(file.readBytes().also { it[10] = (it[10] + 1).toByte() })
        }
        open(build).use { it.install(previous = build, verify = true) }
        assertArrayEquals(exe, File(root, "Game.exe").readBytes())
        assertTrue(Placeholder.isMarked(File(root, "Data/a.bin")))
    }

    @Test
    fun trimTo_dropsTheOldestDataOnly() {
        open(manifest(build)).use {
            it.install()
            it.fetch("Data/a.bin")
            it.fetch("Data/b.bin")
            File(root, "Data/a.bin").setLastModified(1_000_000)
            assertEquals((exe.size + other.size).toLong(), it.trimTo(200_000))
        }
        assertTrue(Placeholder.isMarked(File(root, "Data/a.bin")))
        assertArrayEquals(other, File(root, "Data/b.bin").readBytes())
        assertArrayEquals(exe, File(root, "Game.exe").readBytes())
    }

    @Test
    fun names_stayInsideTheInstall() {
        assertNull(OnDemandInstall.relativeName("..\\x"))
        assertNull(OnDemandInstall.relativeName("a/../../x"))
        assertEquals("a/b", OnDemandInstall.relativeName("a\\b"))
        open(manifest(build)).use {
            assertEquals("Data/a.bin", it.nameOf(File(root, "Data/a.bin").path))
            assertNull(it.nameOf("/etc/passwd"))
        }
    }

    @Test
    fun placeholders_workInAppStorage() = assertTrue(Placeholder.worksIn(root))

    private companion object {
        const val CHUNK = 64 * 1024
    }
}
