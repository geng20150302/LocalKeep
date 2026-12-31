package app.localkeep

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import java.io.BufferedInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Stages one application's base and split APKs in a single Android install session.
 * Android remains responsible for signature checks and any required user confirmation.
 */
object AppInstallEngine {
    fun installApp(context: Context, archive: Uri, packageName: String) {
        val preview = AppArchiveEngine.preview(context, archive)
        val items = preview.items.filter { it.packageName == packageName }
        require(items.isNotEmpty()) { "备份中没有这个应用" }
        require(items.any { it.fileName == "base.apk" }) { "应用缺少 base.apk" }
        require(items.map { it.fileName }.toSet().size == items.size) { "应用包含重复 APK 文件名" }

        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        params.setSize(items.sumOf { it.size })
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                val expected = items.associateBy { it.entryName }
                val restored = mutableSetOf<String>()
                context.contentResolver.openInputStream(archive)?.use { raw ->
                    ZipInputStream(BufferedInputStream(raw)).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            val item = expected[entry.name]
                            if (item != null) {
                                val digest = MessageDigest.getInstance("SHA-256")
                                var size = 0L
                                session.openWrite(item.fileName, 0, item.size).use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        val count = zip.read(buffer)
                                        if (count < 0) break
                                        size = Math.addExact(size, count.toLong())
                                        require(size <= item.size) { "APK 数据超过清单大小：${item.fileName}" }
                                        output.write(buffer, 0, count)
                                        digest.update(buffer, 0, count)
                                    }
                                    require(size == item.size && digest.digest().toHex() == item.sha256) {
                                        "APK 安装前校验失败：${item.fileName}"
                                    }
                                    session.fsync(output)
                                }
                                restored += item.entryName
                            }
                            zip.closeEntry()
                        }
                    }
                } ?: error("无法读取 APK 备份")
                require(restored.size == items.size) { "APK 备份不完整，未提交安装" }

                val callbackIntent = Intent(context, PackageInstallStatusActivity::class.java)
                    .setAction(PackageInstallStatusActivity.ACTION_INSTALL_STATUS)
                    .putExtra(PackageInstallStatusActivity.EXTRA_PACKAGE_NAME, packageName)
                val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val callback = PendingIntent.getActivity(
                    context,
                    sessionId,
                    callbackIntent,
                    pendingFlags
                )
                session.commit(callback.intentSender)
                committed = true
            }
        } finally {
            if (!committed) runCatching { installer.abandonSession(sessionId) }
        }
    }

    fun installDirectoryApp(context: Context, jobTreeUri: Uri, packageName: String) {
        val preview = ResumableAppArchiveEngine.preview(context, jobTreeUri)
        val app = preview.apps.firstOrNull { it.packageName == packageName }
            ?: error("新版备份目录中没有这个应用")
        require(app.artifacts.any { it.name == "base.apk" }) { "应用缺少 base.apk" }
        val root = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, jobTreeUri)
            ?: error("无法访问新版 APK 备份目录")
        val appFolder = root.findFile("apps")?.findFile(packageName)
            ?: error("应用 APK 目录不存在")
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        params.setSize(app.artifacts.sumOf { it.size })
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                app.artifacts.forEach { artifact ->
                    val source = appFolder.findFile(artifact.name) ?: error("APK 文件缺失：${artifact.name}")
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    context.contentResolver.openInputStream(source.uri)?.buffered()?.use { input ->
                        session.openWrite(artifact.name, 0, artifact.size).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                size = Math.addExact(size, count.toLong())
                                require(size <= artifact.size) { "APK 数据超过清单大小：${artifact.name}" }
                                output.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                            }
                            require(size == artifact.size && digest.digest().toHex() == artifact.sha256) {
                                "安装前 APK 校验失败：${artifact.name}"
                            }
                            session.fsync(output)
                        }
                    } ?: error("无法读取 APK：${artifact.name}")
                }
                val callbackIntent = Intent(context, PackageInstallStatusActivity::class.java)
                    .setAction(PackageInstallStatusActivity.ACTION_INSTALL_STATUS)
                    .putExtra(PackageInstallStatusActivity.EXTRA_PACKAGE_NAME, packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val callback = PendingIntent.getActivity(context, sessionId, callbackIntent, flags)
                session.commit(callback.intentSender)
                committed = true
            }
        } finally {
            if (!committed) runCatching { installer.abandonSession(sessionId) }
        }
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
