package app.localkeep

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports user-installed launcher apps' installable APK files only.
 * It never reads another app's private data or claims to create a full device migration.
 */
object AppBackupEngine {
    data class Result(val appCount: Int, val apkCount: Int, val totalBytes: Long)

    private const val MAX_APPS = 1_000
    private const val MAX_APK_FILES = 4_000
    private const val MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024

    fun exportApks(context: Context, destination: Uri, onProgress: (Int, Int) -> Unit): Result {
        val apps = launcherApplications(context)
            .filter { it.packageName != context.packageName }
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .distinctBy { it.packageName }
            .sortedBy { it.packageName }
        require(apps.isNotEmpty()) { "没有发现可备份的第三方启动器应用" }
        require(apps.size <= MAX_APPS) { "应用数量超过安全上限" }

        val resolver = context.contentResolver
        var apkCount = 0
        var totalBytes = 0L
        val manifest = StringBuilder("LocalKeep-App-Manifest\t1\n")
        try {
            val raw = resolver.openOutputStream(destination, "w") ?: error("无法创建 APK 备份文件")
            ZipOutputStream(raw.buffered()).use { zip ->
                apps.forEachIndexed { index, app ->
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
                        zip.putNextEntry(ZipEntry(entryName))
                        FileInputStream(file).buffered().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                totalBytes = Math.addExact(totalBytes, read.toLong())
                                entryBytes = Math.addExact(entryBytes, read.toLong())
                                require(totalBytes <= MAX_TOTAL_BYTES) { "APK 备份总大小超过 8 GB 安全上限" }
                                zip.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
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
                    onProgress(index + 1, apps.size)
                }
                zip.putNextEntry(ZipEntry("manifest.tsv"))
                zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            return Result(apps.size, apkCount, totalBytes)
        } catch (failure: Exception) {
            runCatching { android.provider.DocumentsContract.deleteDocument(resolver, destination) }
            runCatching { resolver.delete(destination, null, null) }
            throw IllegalStateException("APK 备份失败；已尝试清理不完整文件：${failure.message ?: failure.javaClass.simpleName}", failure)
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
