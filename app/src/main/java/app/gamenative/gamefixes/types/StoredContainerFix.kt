package app.gamenative.gamefixes

import android.content.Context
import app.gamenative.utils.IntentLaunchManager
import com.winlator.container.Container
import com.winlator.container.ContainerManager
import com.winlator.core.envvars.EnvVars
import timber.log.Timber

/**
 * Changes container settings and keeps the change. With a temporary override the launch container holds
 * the override in memory only, so the change is saved to a fresh copy of the stored container instead.
 */
abstract class StoredContainerFix : GameFix {
    /** Changes [container] in memory. Returns whether anything changed. */
    protected abstract fun change(container: Container): Boolean

    final override fun apply(
        context: Context,
        gameId: String,
        installPath: String,
        installPathWindows: String,
        container: Container,
    ): Boolean = try {
        val changed = change(container)
        if (IntentLaunchManager.hasTemporaryOverride(container.id)) {
            ContainerManager(context).getContainerById(container.id)?.let { if (change(it)) it.saveData() }
        } else if (changed) {
            container.saveData()
        }
        if (changed) Timber.tag("GameFixes").i("${javaClass.simpleName} changed the container for game $gameId")
        true
    } catch (e: Exception) {
        Timber.tag("GameFixes").e(e, "${javaClass.simpleName} failed for game $gameId")
        false
    }
}

/** Sets the DirectX wrapper, for a game that needs one to start. */
class DxWrapperFix(private val dxWrapper: String) : StoredContainerFix() {
    override fun change(container: Container): Boolean {
        if (container.dxWrapper == dxWrapper) return false
        container.dxWrapper = dxWrapper
        return true
    }
}

/**
 * Lowers the resolution and frame rate for slow devices. Runs once per container, remembered in the extra
 * [doneExtra], and only replaces the app's default resolution and an unset frame limit.
 */
class LightContainerDefaultsOnceFix(private val doneExtra: String, private val fpsLimit: Int) : StoredContainerFix() {
    override fun change(container: Container): Boolean {
        if (container.getExtra(doneExtra) == "1") return false
        lowerScreenSizes[container.screenSize]?.let { container.screenSize = it }
        if (container.getExtra("fpsLimiterTarget").isEmpty()) container.putExtra("fpsLimiterTarget", fpsLimit)
        container.putExtra(doneExtra, "1")
        return true
    }

    private companion object {
        val lowerScreenSizes = mapOf(
            Container.DEFAULT_SCREEN_SIZE_16_9 to "960x540",
            Container.DEFAULT_SCREEN_SIZE_16_10 to "960x600",
            Container.DEFAULT_SCREEN_SIZE_4_3 to "960x720",
        )
    }
}

/**
 * Removes env vars that still hold the given value, such as an app default that older containers saved.
 * Runs once per container, remembered in the extra [doneExtra], so a value the user sets later stays.
 */
class RemoveWineEnvVarOnceFix(
    private val doneExtra: String,
    private val envVarsToRemove: Map<String, String>,
) : StoredContainerFix() {
    override fun change(container: Container): Boolean {
        if (container.getExtra(doneExtra) == "1") return false
        val envVars = EnvVars(container.envVars)
        for ((name, value) in envVarsToRemove) {
            if (envVars.get(name) == value) envVars.remove(name)
        }
        container.envVars = envVars.toString()
        container.putExtra(doneExtra, "1")
        return true
    }
}
