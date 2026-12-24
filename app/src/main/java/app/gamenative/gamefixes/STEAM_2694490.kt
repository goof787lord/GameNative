package app.gamenative.gamefixes

import android.app.ActivityManager
import android.content.Context
import app.gamenative.data.GameSource
import com.winlator.xenvironment.ImageFs

/** Phones and handhelds sold with 8 GB or less report below this. Their GPU shares that memory with the game. */
private const val LOW_MEMORY_LIMIT_BYTES = 10L * 1024 * 1024 * 1024

/** Settings that lower GPU and CPU load. */
private val LIGHT_SETTINGS = mapOf(
    "global_illumination_detail" to "0",
    "use_dynamic_particle_culling2" to "true",
    "use_dynamic_resolution" to "true",
    "dynamic_resolution_fps" to "30",
)

/** Settings that also lower memory use. */
private val LOW_MEMORY_SETTINGS = mapOf(
    "texture_quality" to "TextureQualityLow",
    "shadow_type" to "Low",
    "light_quality" to "0",
    "water_detail" to "0",
)

internal fun pathOfExile2Defaults(totalMemBytes: Long): Map<String, String> =
    if (totalMemBytes in 1 until LOW_MEMORY_LIMIT_BYTES) LIGHT_SETTINGS + LOW_MEMORY_SETTINGS else LIGHT_SETTINGS

private fun totalMemBytes(context: Context): Long {
    val memInfo = ActivityManager.MemoryInfo()
    (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memInfo)
    return memInfo.totalMem
}

/**
 * Path of Exile 2 (Steam)
 *
 * The game starts on its Vulkan renderer and crashes. Its DirectX 12 renderer runs.
 * Containers made before the app stopped forcing shader model 6.0 still carry that limit.
 * The graphics defaults only fill in keys the settings file does not have yet.
 */
val STEAM_Fix_2694490: KeyedGameFix = KeyedCompositeGameFix(
    gameSource = GameSource.STEAM,
    gameId = "2694490",
    fixes = listOf(
        PrefixIniKeyFix(
            driveCRelativePath = "users/${ImageFs.USER}/Documents/My Games/Path of Exile 2/poe2_production_Config.ini",
            section = "DISPLAY",
            values = mapOf("renderer_type" to "DirectX12"),
            defaults = { pathOfExile2Defaults(totalMemBytes(it)) },
        ),
        RemoveWineEnvVarFix(mapOf("VKD3D_SHADER_MODEL" to "6_0")),
    ),
)
