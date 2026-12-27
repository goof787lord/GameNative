package app.gamenative.gamefixes

import app.gamenative.data.GameSource
import app.gamenative.service.ondemand.RemoteSettingsFix
import app.gamenative.utils.DxWrapperSelection
import com.winlator.xenvironment.ImageFs

/** Settings that lower GPU load, CPU load and memory use. This build targets slow phones, so all devices get them. */
internal val PATH_OF_EXILE_2_DEFAULTS = mapOf(
    "global_illumination_detail" to "0",
    "use_dynamic_particle_culling2" to "true",
    "use_dynamic_resolution" to "true",
    "dynamic_resolution_fps" to "30",
    "texture_quality" to "TextureQualityLow",
    "shadow_type" to "Low",
    "light_quality" to "0",
    "water_detail" to "0",
    "screenspace_effects_resolution" to "0",
    "texture_filtering" to "1",
)

private const val SETTINGS_FILE = "users/${ImageFs.USER}/Documents/My Games/Path of Exile 2/poe2_production_Config.ini"

/**
 * Path of Exile 2 (Steam)
 *
 * The game starts on its Vulkan renderer and crashes. Its DirectX 12 renderer runs.
 * DirectX 12 needs vkd3d-proton: a container stored as "dxvk" with a DXVK older than 2.1 gets Wine's builtin instead.
 * Containers made before the app stopped forcing shader model 6.0 still carry that limit.
 * The graphics defaults only fill in keys the settings file does not have yet.
 */
val STEAM_Fix_2694490: KeyedGameFix = KeyedCompositeGameFix(
    gameSource = GameSource.STEAM,
    gameId = "2694490",
    fixes = listOf(
        PrefixIniKeyFix(
            driveCRelativePath = SETTINGS_FILE,
            section = "DISPLAY",
            values = mapOf("renderer_type" to "DirectX12"),
            defaults = { PATH_OF_EXILE_2_DEFAULTS },
        ),
        DxWrapperFix(DxWrapperSelection.VKD3D),
        LightContainerDefaultsOnceFix("poe2LightDefaults", fpsLimit = 30),
        RemoveWineEnvVarOnceFix("poe2ShaderModelLimitRemoved", mapOf("VKD3D_SHADER_MODEL" to "6_0")),
        // Last, so that it wins over the defaults above.
        RemoteSettingsFix(SETTINGS_FILE),
    ),
)
