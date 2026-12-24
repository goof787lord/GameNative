package app.gamenative.gamefixes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.winlator.container.Container
import com.winlator.core.envvars.EnvVars
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PathOfExile2FixTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var container: Container
    private val config
        get() = File(
            container.rootDir,
            ".wine/drive_c/users/xuser/Documents/My Games/Path of Exile 2/poe2_production_Config.ini",
        )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        container = Container("STEAM_2694490").apply { rootDir = tempFolder.newFolder() }
    }

    private fun apply() = STEAM_Fix_2694490.apply(context, "2694490", "", "A:\\", container)

    @Test
    fun defaults_lowerMemoryUse_onlyOnLowMemoryDevices() {
        val gb = 1024L * 1024 * 1024
        assertEquals("TextureQualityLow", pathOfExile2Defaults(7 * gb)["texture_quality"])
        assertFalse(pathOfExile2Defaults(11 * gb).containsKey("texture_quality"))
        assertFalse(pathOfExile2Defaults(0).containsKey("texture_quality"))
        assertEquals("0", pathOfExile2Defaults(11 * gb)["global_illumination_detail"])
    }

    @Test
    fun apply_writesRendererAndDefaults_onFirstLaunch() {
        apply()
        val lines = config.readLines()
        assertEquals("[DISPLAY]", lines.first())
        assertTrue("renderer_type=DirectX12" in lines)
        assertTrue("use_dynamic_resolution=true" in lines)
    }

    @Test
    fun apply_keepsGraphicsSettingsThePlayerChose() {
        config.parentFile?.mkdirs()
        config.writeText("[DISPLAY]\nrenderer_type=Vulkan\nuse_dynamic_resolution=false\n")
        apply()
        val lines = config.readLines()
        assertTrue("renderer_type=DirectX12" in lines)
        assertTrue("use_dynamic_resolution=false" in lines)
        assertFalse("use_dynamic_resolution=true" in lines)
    }

    @Test
    fun apply_removesOldShaderModelDefault() {
        container.envVars = "WINEESYNC=1 VKD3D_SHADER_MODEL=6_0 TU_DEBUG=noconform"
        apply()
        assertEquals("WINEESYNC=1 TU_DEBUG=noconform", container.envVars)
        assertTrue(container.configFile.exists())
    }

    @Test
    fun apply_keepsShaderModelTheUserChose() {
        container.envVars = "VKD3D_SHADER_MODEL=6_6"
        apply()
        assertEquals("6_6", EnvVars(container.envVars).get("VKD3D_SHADER_MODEL"))
    }
}
