package app.gamenative.gamefixes

import android.content.Context
import app.gamenative.data.GameSource
import com.winlator.container.Container
import com.winlator.container.ContainerFiles
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import timber.log.Timber

private fun iniKeyLine(key: String) =
    Regex("^\\s*${Regex.escape(key)}\\s*=.*$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

private fun isIniSection(line: String, section: String) = line.trim().equals("[$section]", ignoreCase = true)

/**
 * Sets [key] to [value] under `[section]` and keeps every other line. A missing section is added at the end.
 * Lines are split at `\n` only, so each one keeps its own `\r` in a file with mixed line endings.
 */
internal fun setIniKeyInSection(content: String, section: String, key: String, value: String): String {
    val cr = if (content.contains("\r\n")) "\r" else ""
    val lines = if (content.isEmpty()) mutableListOf() else content.split("\n").toMutableList()
    val endsWithNewline = content.isEmpty() || content.endsWith("\n")
    if (lines.isNotEmpty()) {
        if (endsWithNewline) lines.removeAt(lines.lastIndex) else lines[lines.lastIndex] += cr
    }

    val header = lines.indexOfFirst { isIniSection(it, section) }
    if (header < 0) {
        if (lines.isNotEmpty() && lines.last().isNotBlank()) lines.add(cr)
        lines.add("[$section]$cr")
        lines.add("$key=$value$cr")
        return lines.joinToString("\n") + "\n"
    }

    var end = header + 1
    while (end < lines.size && !lines[end].trimStart().startsWith("[")) end++
    val keyLine = iniKeyLine(key)
    val existing = (header + 1 until end).firstOrNull { keyLine.matches(lines[it]) }
    if (existing != null) {
        lines[existing] = "$key=$value" + if (lines[existing].endsWith("\r")) "\r" else ""
    } else {
        lines.add(header + 1, "$key=$value$cr")
    }
    val updated = lines.joinToString("\n")
    return if (endsWithNewline) updated + "\n" else updated.removeSuffix(cr)
}

/** Whether [key] has a line under `[section]`. */
internal fun hasIniKeyInSection(content: String, section: String, key: String): Boolean {
    val keyLine = iniKeyLine(key)
    return content.split("\n")
        .dropWhile { !isIniSection(it, section) }
        .drop(1)
        .takeWhile { !it.trimStart().startsWith("[") }
        .any { keyLine.matches(it) }
}

private enum class IniEncoding(val charset: Charset, val bom: ByteArray) {
    UTF_16LE(StandardCharsets.UTF_16LE, byteArrayOf(0xFF.toByte(), 0xFE.toByte())),
    UTF_8_BOM(StandardCharsets.UTF_8, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())),
    UTF_8(StandardCharsets.UTF_8, byteArrayOf()),
    ;

    companion object {
        fun of(bytes: ByteArray): IniEncoding =
            entries.first { bytes.size >= it.bom.size && bytes.copyOf(it.bom.size).contentEquals(it.bom) }
    }
}

/**
 * Sets keys of one section in an ini file at a path relative to the container's
 * `drive_c/`, on every launch. The file is created when it is missing, and all
 * other lines stay as the game wrote them.
 *
 * [values] are enforced. [defaults] are written only while the key is missing, so
 * a setting the game or the player saved is never replaced.
 */
class PrefixIniKeyFix(
    private val driveCRelativePath: String,
    private val section: String,
    private val values: Map<String, String>,
    private val defaults: (Context) -> Map<String, String> = { emptyMap() },
) : GameFix {
    override fun apply(
        context: Context,
        gameId: String,
        installPath: String,
        installPathWindows: String,
        container: Container,
    ): Boolean {
        val target = File(container.rootDir, ".wine/drive_c/$driveCRelativePath")
        return runCatching {
            val current = ContainerFiles.resolve(container, "drive_c/$driveCRelativePath")
            val bytes = if (current?.isFile == true) current.readBytes() else ByteArray(0)
            val encoding = IniEncoding.of(bytes)
            val bomSize = encoding.bom.size
            val original = String(bytes, bomSize, bytes.size - bomSize, encoding.charset)

            var updated = original
            for ((key, value) in values) {
                updated = setIniKeyInSection(updated, section, key, value)
            }
            for ((key, value) in defaults(context)) {
                if (!hasIniKeyInSection(updated, section, key)) {
                    updated = setIniKeyInSection(updated, section, key, value)
                }
            }
            if (updated == original) {
                return false
            }

            target.parentFile?.mkdirs()
            target.writeBytes(encoding.bom + updated.toByteArray(encoding.charset))
            Timber.tag("GameFixes").i("Updated '${target.absolutePath}' for game $gameId")
            true
        }.getOrElse { error ->
            Timber.tag("GameFixes").w(error, "Failed to update '${target.absolutePath}' for game $gameId")
            false
        }
    }
}

class KeyedPrefixIniKeyFix(
    override val gameSource: GameSource,
    override val gameId: String,
    driveCRelativePath: String,
    section: String,
    values: Map<String, String>,
) : KeyedGameFix, GameFix by PrefixIniKeyFix(driveCRelativePath, section, values)
