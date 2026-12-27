package app.gamenative.utils

import app.gamenative.BuildConfig
import app.gamenative.Constants
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber

private const val MAX_BYTES = 1_000_000_000L

/** A release in the repository. [parts] are pieces of one APK, because GitHub takes no file above 100 MB. */
@Serializable
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val parts: List<String>,
    val size: Long,
    val sha256: String,
    val releaseNotes: String? = null,
) {
    /** The app only installs what the repository itself holds. */
    val isValid: Boolean
        get() = parts.isNotEmpty() && parts.all { it.startsWith(Constants.Misc.UPDATE_ROOT_URL) && ".." !in it } &&
            size in 1..MAX_BYTES && versionName.all { it.isLetterOrDigit() || it in ".-" }
}

object UpdateChecker {
    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    internal fun parse(text: String): UpdateInfo? = json.decodeFromString<UpdateInfo>(text).takeIf { it.isValid }

    /** The release that is newer than this app, or null. */
    suspend fun checkForUpdate(url: String = Constants.Misc.UPDATE_CHECK_URL): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            httpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                parse(response.body.string())?.takeIf { it.versionCode > BuildConfig.VERSION_CODE }
            }
        } catch (e: Exception) {
            Timber.w(e, "Update check failed")
            null
        }
    }
}
