package app.gamenative.service.ondemand

import android.content.Context
import app.gamenative.gamefixes.GameFix
import app.gamenative.gamefixes.PrefixIniKeyFix
import app.gamenative.gamefixes.StoredContainerFix
import com.winlator.container.Container
import com.winlator.core.envvars.EnvVars
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Settings from the repository, so that a problem on a device can be fixed without a new app. Data only: known
 * container fields, game settings and a fixed set of driver switches. Nothing in it can load code or name a file.
 */
data class RemoteSettings(
    val version: Int,
    val ini: Map<String, String>,
    val env: Map<String, String>,
    val screenSize: String?,
    val fpsLimit: Int?,
    val dxWrapperConfig: String?,
    val keepGb: Int?,
) {
    companion object {
        private val URL =
            "https://raw.githubusercontent.com/goof787lord/GameNative/poe2-on-demand/poe2/settings.json".toHttpUrl()
        private val envName = Regex("(DXVK|VKD3D|TU|MESA|FEX)_[A-Z0-9_]+|WINEDEBUG|WINEESYNC|WINEFSYNC|WINENTSYNC")
        private val value = Regex("[^\\s\"'\\\\/;]{0,200}")
        private val iniName = Regex("[a-z0-9_]{1,64}")
        private val iniValue = Regex("[A-Za-z0-9_.\\-]{0,64}")
        private val size = Regex("\\d{3,4}x\\d{3,4}")

        fun parse(text: String): RemoteSettings {
            val json = JSONObject(text)
            fun map(name: String, key: Regex, value: Regex): Map<String, String> {
                val section = json.optJSONObject(name) ?: return emptyMap()
                return section.keys().asSequence().associateWith { section.getString(it) }
                    .filter { (k, v) -> key.matches(k) && value.matches(v) }
            }
            return RemoteSettings(
                version = json.getInt("version"),
                ini = map("ini", iniName, iniValue),
                env = map("env", envName, value),
                screenSize = json.optString("screenSize").takeIf { size.matches(it) },
                fpsLimit = json.optInt("fpsLimit").takeIf { it in 10..120 },
                dxWrapperConfig = json.optString("dxWrapperConfig").takeIf { it.isNotEmpty() && value.matches(it) },
                keepGb = json.optInt("keepGb").takeIf { it in 15..500 },
            )
        }

        private fun cacheFile(context: Context) = File(context.filesDir, "poe2_settings.json")

        fun cached(context: Context): RemoteSettings? =
            runCatching { parse(cacheFile(context).readText()) }.getOrNull()

        /** The current settings, or the last ones that could be read. */
        fun load(context: Context, url: HttpUrl = URL): RemoteSettings? {
            runCatching {
                val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
                val text = http.newCall(Request.Builder().url(url).build()).execute().use {
                    if (!it.isSuccessful) error("HTTP ${it.code}")
                    it.body.string()
                }
                parse(text)
                cacheFile(context).writeText(text)
            }.onFailure { SteamOnDemand.log("Einstellungen aus Git nicht geladen: $it") }
            return cached(context)
        }
    }
}

/** Applies [RemoteSettings] once per version, so that what the player changes afterwards stays. */
class RemoteSettingsFix(
    private val iniPath: String,
    private val load: (Context) -> RemoteSettings? = { RemoteSettings.load(it) },
) : GameFix {
    override fun apply(
        context: Context,
        gameId: String,
        installPath: String,
        installPathWindows: String,
        container: Container,
    ): Boolean {
        val settings = load(context) ?: return false
        if (container.getExtra(EXTRA) == settings.version.toString()) return false
        if (settings.ini.isNotEmpty()) {
            PrefixIniKeyFix(iniPath, "DISPLAY", settings.ini).apply(context, gameId, installPath, installPathWindows, container)
        }
        SteamOnDemand.log("Einstellungen Version ${settings.version} aus Git übernommen")
        return ContainerPart(settings).apply(context, gameId, installPath, installPathWindows, container)
    }

    private class ContainerPart(private val settings: RemoteSettings) : StoredContainerFix() {
        override fun change(container: Container): Boolean {
            val env = EnvVars(container.envVars)
            // An empty value takes the variable out.
            settings.env.forEach { (name, value) -> if (value.isEmpty()) env.remove(name) else env.put(name, value) }
            container.envVars = env.toString()
            settings.screenSize?.let { container.screenSize = it }
            settings.fpsLimit?.let { container.putExtra("fpsLimiterTarget", it) }
            settings.dxWrapperConfig?.let { container.dxWrapperConfig = it }
            container.putExtra(EXTRA, settings.version.toString())
            return true
        }
    }

    private companion object {
        const val EXTRA = "poe2RemoteSettings"
    }
}
