package app.gamenative.service.ondemand

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.winlator.container.Container
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RemoteSettingsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun parse_dropsEverythingThatIsNotAKnownSetting() {
        val settings = RemoteSettings.parse(
            """{"version":2,"ini":{"shadow_type":"Low","bad key":"1","x":"a\nb"},
               "env":{"TU_DEBUG":"noconform","LD_PRELOAD":"evil.so","WINEDLLPATH":"x","DXVK_CONFIG_FILE":"/sdcard/x"},
               "screenSize":"big","fpsLimit":5}""",
        )
        assertEquals(mapOf("shadow_type" to "Low"), settings.ini)
        assertEquals(mapOf("TU_DEBUG" to "noconform"), settings.env)
        assertNull(settings.screenSize)
        assertNull(settings.fpsLimit)
    }

    @Test
    fun apply_runsOncePerVersion() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val container = Container("STEAM_2694490").apply { rootDir = temp.newFolder() }
        var text = """{"version":1,"env":{"TU_DEBUG":"sysmem"},"screenSize":"800x450","fpsLimit":25}"""
        val fix = RemoteSettingsFix("x.ini") { RemoteSettings.parse(text) }
        assertTrue(fix.apply(context, "2694490", "", "A:\\", container))
        assertEquals("800x450", container.screenSize)
        assertTrue("TU_DEBUG=sysmem" in container.envVars)

        container.screenSize = "1280x720"
        assertFalse(fix.apply(context, "2694490", "", "A:\\", container))
        assertEquals("1280x720", container.screenSize)

        text = """{"version":2,"env":{"TU_DEBUG":""},"screenSize":"640x360"}"""
        assertTrue(fix.apply(context, "2694490", "", "A:\\", container))
        assertEquals("640x360", container.screenSize)
        assertFalse("TU_DEBUG" in container.envVars)
    }
}
