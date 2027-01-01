package app.localkeep

import android.content.Context
import android.net.Uri
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Stores a small, app-private diagnostic event log.
 * It deliberately does not read privileged system logcat or collect personal backup contents.
 */
object LocalLogStore {
    private const val MAX_BYTES = 512 * 1024L
    private const val KEEP_BYTES_AFTER_TRIM = 256 * 1024L
    private const val FILE_NAME = "localkeep-diagnostics.log"

    @Synchronized
    fun record(context: Context, event: String, detail: String = "") {
        runCatching {
            val file = logFile(context)
            if (file.length() > MAX_BYTES) {
                val bytes = file.readBytes()
                val keep = bytes.takeLast(KEEP_BYTES_AFTER_TRIM.toInt()).toByteArray()
                file.writeBytes(keep)
            }
            val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
            val safeEvent = sanitizeField(event).take(80)
            val safeDetail = sanitizeField(detail).take(600)
            file.appendText("$timestamp\t$safeEvent\t$safeDetail\n", Charsets.UTF_8)
        }
    }

    fun snapshot(context: Context): String {
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        val version = if (Build.VERSION.SDK_INT >= 28) {
            "${packageInfo.versionName} (${packageInfo.longVersionCode})"
        } else {
            "${packageInfo.versionName} (${packageInfo.versionCode})"
        }
        return buildString {
            appendLine("LocalKeep diagnostic log")
            appendLine("App: $version")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Generated: ${SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())}")
            appendLine("Scope: LocalKeep app events only; no system logcat, contacts, file contents, or backup archives.")
            appendLine("--- events ---")
            val file = logFile(context)
            if (file.exists()) {
                // Sanitize older entries too: logs created before this update may contain raw errors.
                file.readLines(Charsets.UTF_8).forEach { line ->
                    val fields = line.split('\t', limit = 3)
                    if (fields.size == 3) {
                        append(fields[0]).append('\t')
                            .append(sanitizeField(fields[1])).append('\t')
                            .append(sanitizeField(fields[2])).appendLine()
                    } else {
                        appendLine(sanitizeField(line))
                    }
                }
            }
        }
    }

    fun export(context: Context, destination: Uri) {
        val output = context.contentResolver.openOutputStream(destination, "w") ?: error("无法创建日志文件")
        output.buffered().use { it.write(snapshot(context).toByteArray(Charsets.UTF_8)) }
    }

    @Synchronized
    fun clear(context: Context) {
        runCatching { logFile(context).delete() }
    }

    /**
     * Error messages can contain user identifiers, filesystem paths, or request credentials.
     * Keep diagnostic structure while removing common secrets before local storage and upload.
     */
    private fun sanitizeField(value: String): String = value
        .replace(Regex("(?i)(authorization\\s*[:=]\\s*(?:bearer\\s+)?)[^\\s,;]+"), "$1[redacted]")
        .replace(Regex("(?i)((?:bearer|access[_-]?token|refresh[_-]?token|api[_-]?key|password|passwd|secret)\\s*[:=]\\s*)[^\\s,;]+"), "$1[redacted]")
        .replace(Regex("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b"), "[email]")
        .replace(Regex("(?<!\\w)(?:\\+\\d[\\d\\s().-]{6,}\\d|\\d{3}[ -]\\d{3}[ -]\\d{4})(?!\\w)"), "[number]")
        .replace(Regex("(?i)(?:/data/(?:user|data|app)/|/storage/emulated/|/sdcard/|/mnt/|/home/)[^\\s,;]+"), "[path]")
        .replace(Regex("content://[^\\s]+"), "[content-uri]")
        .replace(Regex("[\\r\\n\\t]"), " ")

    private fun logFile(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)
}
