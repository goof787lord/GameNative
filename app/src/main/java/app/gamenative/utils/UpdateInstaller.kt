package app.gamenative.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import app.gamenative.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

object UpdateInstaller {
    private const val FILE_PREFIX = "gamenative-poe2-"

    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    suspend fun downloadAndInstall(context: Context, update: UpdateInfo, onProgress: (Float) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            try {
                context.cacheDir.listFiles { file -> file.name.startsWith(FILE_PREFIX) }?.forEach { it.delete() }
                val apk = File(context.cacheDir, "$FILE_PREFIX${update.versionName}.apk")
                download(update, apk, onProgress)
                withContext(Dispatchers.Main) { installApk(context, apk) }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error downloading/installing update")
                false
            }
        }

    /** Joins the parts of [update] in [target]. Throws unless size and checksum are right. */
    internal fun download(update: UpdateInfo, target: File, onProgress: (Float) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        target.outputStream().use { output ->
            for (part in update.parts) {
                http.newCall(Request.Builder().url(part).build()).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $part")
                    val input = response.body.byteStream()
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        done += n
                        if (done > update.size) throw IOException("Update is larger than announced")
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        onProgress(done.toFloat() / update.size)
                    }
                }
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (done != update.size || !sha256.equals(update.sha256, ignoreCase = true)) {
            target.delete()
            throw IOException("Update is damaged: $done bytes, $sha256")
        }
    }

    private fun installApk(context: Context, apkFile: File) {
        try {
            // Verify file exists before attempting installation
            if (!apkFile.exists()) {
                Timber.e("APK file does not exist: ${apkFile.absolutePath}")
                return
            }

            Timber.i("Installing APK from: ${apkFile.absolutePath}, size: ${apkFile.length()} bytes")

            val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // Use FileProvider for Android 7.0+
                try {
                    FileProvider.getUriForFile(
                        context,
                        "${BuildConfig.APPLICATION_ID}.fileprovider",
                        apkFile
                    )
                } catch (e: Exception) {
                    Timber.e(e, "Error getting FileProvider URI")
                    return
                }
            } else {
                // Use file:// URI for older versions
                Uri.fromFile(apkFile)
            }

            Timber.i("FileProvider URI: $uri")
            Timber.i("File absolute path: ${apkFile.absolutePath}")
            Timber.i("File exists: ${apkFile.exists()}, size: ${apkFile.length()}")

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            // Grant URI permissions to the package installer
            val resInfoList = context.packageManager.queryIntentActivities(intent, 0)
            for (resolveInfo in resInfoList) {
                val packageName = resolveInfo.activityInfo.packageName
                context.grantUriPermission(
                    packageName,
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }

            context.startActivity(intent)
            Timber.i("Install intent launched successfully")
        } catch (e: Exception) {
            Timber.e(e, "Error launching install intent")
        }
    }
}

