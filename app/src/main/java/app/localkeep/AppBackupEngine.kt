package app.localkeep

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.os.Build
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.CancellationException

/**
 * Exports user-selected launcher apps' installable APK files only.
 * It never reads another app's private data or claims to create a full device migration.
 */
object AppBackupEngine {
    data class AppCandidate(
        val packageName: String,
        val label: String,
        val versionName: String,
        val versionCode: Long,
        val apkCount: Int,
        val apkSizeBytes: Long
    )

    data class Result(val appCount: Int, val apkCount: Int, val totalBytes: Long)

    private const val MAX_APPS = 1_000
    private const val MAX_APK_FILES = 4_000

    fun listApps(context: Context): List<AppCandidate> {
        return launcherApplications(context)
            .filter { it.packageName != context.packageName }
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .distinctBy { it.packageName }
            .mapNotNull { app ->
                runCatching {
                    val info = context.packageManager.getPackageInfo(app.packageName, 0)
                    val apkPaths = listOfNotNull(app.sourceDir?.takeIf { it.isNotBlank() }) +
                        app.splitSourceDirs.orEmpty().filter { it.isNotBlank() }
                    val apkCount = apkPaths.size
                    if (apkCount == 0) return@runCatching null
                    val apkSizeBytes = apkPaths.sumOf { path ->
                        val apkFile = File(path)
                        if (apkFile.isFile) apkFile.length().coerceAtLeast(0L) else 0L
                    }
                    AppCandidate(
                        packageName = app.packageName,
                        label = context.packageManager.getApplicationLabel(app).toString(),
                        versionName = info.versionName.orEmpty(),
                        versionCode = packageVersionCode(info),
                        apkCount = apkCount,
                        apkSizeBytes = apkSizeBytes
                    )
                }.getOrNull()
            }
            .sortedBy { it.label.lowercase() }
    }

    fun exportApks(
        context: Context,
        destination: Uri,
        selectedPackageNames: Set<String>,
        onProgress: (Int, Int, String, Long) -> Unit,
        checkCancelled: () -> Unit = {}
    ): Result {
        require(selectedPackageNames.isNotEmpty()) { "请至少选择一个应用" }
        require(selectedPackageNames.size <= MAX_APPS) { "所选应用数量超过安全上限" }

        val apps = launcherApplications(context)
            .filter { it.packageName in selectedPackageNames }
            .filter { it.packageName != context.packageName }
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .distinctBy { it.packageName }
            .sortedBy { it.packageName }
        require(apps.size == selectedPackageNames.size) { "部分所选应用已不可见或已卸载，请刷新应用列表后重试" }

        val resolver = context.contentResolver
        val requestedName = resolver.query(
            destination, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }?.takeIf { it.isNotBlank() } ?: error("无法读取目标 APK 文件名")

        // Rename the selected, final-looking document before writing. A process death
        // must not leave a truncated ZIP that looks like a completed backup.
        // Providers without rename support are rejected rather than using an unsafe fallback.
        val temporaryName = ".$requestedName.localkeep-${java.util.UUID.randomUUID()}.partial"
        var temporaryUri: Uri? = null
        var apkCount = 0
        var totalBytes = 0L
        val manifest = StringBuilder("LocalKeep-App-Manifest\t1\n")
        try {
            val partialUri = DocumentsContract.renameDocument(resolver, destination, temporaryName)
                ?: error("当前文件提供方不支持安全的临时文件改名；请更换支持重命名的保存位置")
            temporaryUri = partialUri
            val raw = resolver.openOutputStream(partialUri, "w")
                ?: error("无法创建 APK 临时备份文件")
            ZipOutputStream(raw.buffered()).use { zip ->
                // APK payloads are already compressed ZIP data; favor throughput over recompression CPU.
                zip.setLevel(Deflater.BEST_SPEED)
                apps.forEachIndexed { index, app ->
                    checkCancelled()
                    val packageName = app.packageName
                    require(packageName.matches(Regex("[A-Za-z0-9_.]+"))) { "应用包名格式无效" }
                    val packageInfo = context.packageManager.getPackageInfo(packageName, 0)
                    val label = context.packageManager.getApplicationLabel(app).toString()
                    val versionName = packageInfo.versionName.orEmpty()
                    val versionCode = packageVersionCode(packageInfo)
                    val apkPaths = listOfNotNull(app.sourceDir) + app.splitSourceDirs.orEmpty()
                    require(apkPaths.isNotEmpty()) { "应用 $packageName 没有可访问的 APK 路径" }
                    apkPaths.forEachIndexed { apkIndex, path ->
                        require(apkCount < MAX_APK_FILES) { "APK 文件数量超过安全上限" }
                        val file = File(path)
                        require(file.isFile && file.canRead()) { "无法读取应用 $packageName 的安装包" }
                        val suffix = if (apkIndex == 0) "base.apk" else
                            "split-%03d.apk".format(apkIndex)
                        val entryName = "apps/$packageName/$suffix"
                        val digest = MessageDigest.getInstance("SHA-256")
                        var entryBytes = 0L
                        var lastProgressBytes = totalBytes
                        zip.putNextEntry(ZipEntry(entryName))
                        FileInputStream(file).buffered().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                checkCancelled()
                                val read = input.read(buffer)
                                if (read < 0) break
                                totalBytes = Math.addExact(totalBytes, read.toLong())
                                entryBytes = Math.addExact(entryBytes, read.toLong())
                                zip.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                if (totalBytes - lastProgressBytes >= 16L * 1024L * 1024L) {
                                    zip.flush()
                                    onProgress(index, apps.size, packageName, totalBytes)
                                    lastProgressBytes = totalBytes
                                }
                            }
                        }
                        zip.closeEntry()
                        val encodedLabel = Base64.getEncoder().encodeToString(label.toByteArray(Charsets.UTF_8))
                        val encodedVersion = Base64.getEncoder().encodeToString(versionName.toByteArray(Charsets.UTF_8))
                        val encodedEntry = Base64.getEncoder().encodeToString(entryName.toByteArray(Charsets.UTF_8))
                        manifest.append(listOf(packageName, encodedLabel, encodedVersion, versionCode.toString(),
                            encodedEntry, entryBytes.toString(), digest.digest().toHex()).joinToString("\t")).append('\n')
                        apkCount++
                    }
                    zip.flush()
                    onProgress(index + 1, apps.size, packageName, totalBytes)
                }
                checkCancelled()
                zip.putNextEntry(ZipEntry("manifest.tsv"))
                zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                checkCancelled()
            }
            checkCancelled()
            val completedUri = temporaryUri ?: error("APK 临时备份文件丢失")
            DocumentsContract.renameDocument(resolver, completedUri, requestedName)
                ?: error("APK 数据已写入，但文件提供方无法发布正式备份文件；临时文件将被清理")
            temporaryUri = null
            return Result(apps.size, apkCount, totalBytes)
        } catch (failure: Exception) {
            temporaryUri?.let { partial ->
                runCatching { DocumentsContract.deleteDocument(resolver, partial) }
                runCatching { resolver.delete(partial, null, null) }
            }
            if (failure is CancellationException) throw failure
            throw IllegalStateException("APK 备份失败；已尝试清理不完整临时文件：${failure.message ?: failure.javaClass.simpleName}", failure)
        }
    }

    @Suppress("DEPRECATION")
    private fun packageVersionCode(info: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun launcherApplications(context: Context): List<ApplicationInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val matches = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            context.packageManager.queryIntentActivities(intent, 0)
        }
        return matches.mapNotNull { it.activityInfo?.applicationInfo }
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
