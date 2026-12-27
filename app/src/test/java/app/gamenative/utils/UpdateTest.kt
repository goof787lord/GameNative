package app.gamenative.utils

import app.gamenative.Constants
import java.io.IOException
import java.security.MessageDigest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UpdateTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun json(part: String) =
        """{"versionCode":99,"versionName":"poe2-v9","parts":["$part"],"size":5,"sha256":"00","extra":1}"""

    @Test
    fun parse_acceptsOnlyFilesOfTheRepository() {
        assertNotNull(UpdateChecker.parse(json(Constants.Misc.UPDATE_ROOT_URL + "app-v9/a.00")))
        assertNull(UpdateChecker.parse(json("https://example.com/a.apk")))
        assertNull(UpdateChecker.parse(json(Constants.Misc.UPDATE_ROOT_URL + "../../other/a.apk")))
    }

    @Test
    fun download_joinsParts_andRejectsDamage() {
        val data = ByteArray(200_000) { (it * 7).toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        MockWebServer().use { server ->
            repeat(2) {
                server.enqueue(MockResponse.Builder().body(Buffer().write(data, 0, 150_000)).build())
                server.enqueue(MockResponse.Builder().body(Buffer().write(data, 150_000, 50_000)).build())
            }
            server.start()
            val url = server.url("/x").toString()
            val update = UpdateInfo(99, "v9", listOf(url, url), data.size.toLong(), sha)
            val target = temp.newFile()
            UpdateInstaller.download(update, target) {}
            assertArrayEquals(data, target.readBytes())
            assertThrows(IOException::class.java) { UpdateInstaller.download(update.copy(sha256 = "00"), target) {} }
            assertFalse(target.exists())
        }
    }
}
