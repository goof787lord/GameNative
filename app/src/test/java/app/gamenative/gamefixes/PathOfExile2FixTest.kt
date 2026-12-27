package app.gamenative.gamefixes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.gamenative.service.ondemand.RemoteSettings
import app.gamenative.utils.IntentLaunchManager
import com.winlator.container.Container
import com.winlator.container.ContainerManager
import com.winlator.core.envvars.EnvVars
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.io.File
import org.junit.After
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
        mockkObject(RemoteSettings.Companion)
        every { RemoteSettings.load(any(), any()) } returns null
    }

    @After
    fun tearDown() = unmockkAll()

    private fun apply() = STEAM_Fix_2694490.apply(context, "2694490", "", "A:\\", container)

    @Test
    fun apply_lowersResolutionAndFrameRate_onlyOnce() {
        apply()
        assertEquals("960x540", container.screenSize)
        assertEquals("30", container.getExtra("fpsLimiterTarget"))
        container.screenSize = "1280x720"
        container.putExtra("fpsLimiterTarget", 60)
        apply()
        assertEquals("1280x720", container.screenSize)
        assertEquals("60", container.getExtra("fpsLimiterTarget"))
    }

    @Test
    fun apply_keepsResolutionThePlayerChose() {
        container.screenSize = "1920x1080"
        apply()
        assertEquals("1920x1080", container.screenSize)
    }

    @Test
    fun apply_writesRendererAndDefaults_onFirstLaunch() {
        apply()
        val lines = config.readLines()
        assertEquals("[DISPLAY]", lines.first())
        assertTrue("renderer_type=DirectX12" in lines)
        assertTrue("use_dynamic_resolution=true" in lines)
        assertTrue("texture_quality=TextureQualityLow" in lines)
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

    @Test
    fun apply_removesShaderModelOnlyOnce() {
        apply()
        container.envVars = "VKD3D_SHADER_MODEL=6_0"
        apply()
        assertEquals("VKD3D_SHADER_MODEL=6_0", container.envVars)
    }

    @Test
    fun apply_switchesToVkd3d() {
        container.dxWrapper = "dxvk"
        apply()
        assertEquals("vkd3d", container.dxWrapper)
    }

    @Test
    fun apply_withTemporaryOverride_savesOnlyTheFixToTheStoredContainer() {
        val stored = Container(container.id).apply {
            rootDir = tempFolder.newFolder()
            screenSize = "1600x900"
            dxWrapper = "dxvk"
        }
        mockkObject(IntentLaunchManager)
        every { IntentLaunchManager.hasTemporaryOverride(container.id) } returns true
        mockkConstructor(ContainerManager::class)
        every { anyConstructed<ContainerManager>().getContainerById(container.id) } returns stored
        container.screenSize = "1920x1080"
        container.dxWrapper = "dxvk"

        apply()

        assertEquals("vkd3d", container.dxWrapper)
        assertFalse(container.configFile.exists())
        assertEquals("vkd3d", stored.dxWrapper)
        assertEquals("1600x900", stored.screenSize)
        assertTrue(stored.configFile.exists())
    }
}
