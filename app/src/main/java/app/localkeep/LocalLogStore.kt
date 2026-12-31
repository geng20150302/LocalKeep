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
                file.writeBytes(String(keep, Charsets.UTF_8))
            }
            val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
            val safeEvent = event.replace(Regex("[\\r\\n\\t]"), " ").take(80)
            val safeDetail = detail
                .replace(Regex("content://[^\\s]+"), "[content-uri]")
                .replace(Regex("[\\r\\n\\t]"), " ")
                .take(600)
            file.appendText("$timestamp\t$safeEvent\t$safeDetail\n", Charsets.UTF_8)
        }
    }

    fun export(context: Context, destination: Uri) {
        val resolver = context.contentResolver
        val output = resolver.openOutputStream(destination, "w") ?: error("无法创建日志文件")
        output.buffered().use { target ->
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val version = if (Build.VERSION.SDK_INT >= 28) {
                "${packageInfo.versionName} (${packageInfo.longVersionCode})"
            } else {
                "${packageInfo.versionName} (${packageInfo.versionCode})"
            }
            val header = buildString {
                appendLine("LocalKeep diagnostic log")
                appendLine("App: $version")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("Generated: ${SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())}")
                appendLine("Scope: LocalKeep app events only; no system logcat, contacts, file contents, or network upload.")
                appendLine("--- events ---")
            }
            target.write(header.toByteArray(Charsets.UTF_8))
            val file = logFile(context)
            if (file.exists()) file.inputStream().buffered().use { it.copyTo(target) }
        }
    }

    @Synchronized
    fun clear(context: Context) {
        runCatching { logFile(context).delete() }
    }

    private fun logFile(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)
}
