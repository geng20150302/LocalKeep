package app.localkeep

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipInputStream
import java.util.concurrent.CancellationException

/**
 * Validates LocalKeep APK archives and restores their APK files to a user-selected folder.
 * APK installation remains an explicit Android system action; this never installs silently.
 */
object AppArchiveEngine {
    private const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
    private const val MAX_APPS = 1_000
    private const val MAX_APK_FILES = 4_000

    data class ApkItem(
        val packageName: String,
        val appLabel: String,
        val versionName: String,
        val versionCode: Long,
        val entryName: String,
        val fileName: String,
        val size: Long,
        val sha256: String
    )

    data class Preview(val apps: Int, val apkFiles: Int, val totalBytes: Long, val items: List<ApkItem>)
    data class RestoreResult(val apps: Int, val apkFiles: Int, val totalBytes: Long)

    fun preview(context: Context, archive: Uri, checkCancelled: () -> Unit = {}): Preview {
        val resolver = context.contentResolver
        val payloads = linkedMapOf<String, Pair<Long, String>>()
        var manifest: ByteArray? = null
        var totalBytes = 0L
        resolver.openInputStream(archive)?.use { raw ->
            ZipInputStream(BufferedInputStream(raw)).use { zip ->
                while (true) {
                    checkCancelled()
                    val entry = zip.nextEntry ?: break
                    require(!entry.isDirectory) { "APK 备份不应包含目录条目" }
                    when (entry.name) {
                        "manifest.tsv" -> {
                            require(manifest == null) { "APK 备份中存在重复清单" }
                            manifest = readBounded(zip, MAX_MANIFEST_BYTES)
                        }
                        else -> {
                            require(isSafeApkEntry(entry.name)) { "APK 备份包含非法路径：${entry.name}" }
                            require(!payloads.containsKey(entry.name)) { "APK 备份包含重复条目：${entry.name}" }
                            require(payloads.size < MAX_APK_FILES) { "APK 文件数量超过安全上限" }
                            val digest = MessageDigest.getInstance("SHA-256")
                            var size = 0L
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                checkCancelled()
                                val count = zip.read(buffer)
                                if (count < 0) break
                                size = Math.addExact(size, count.toLong())
                                totalBytes = Math.addExact(totalBytes, count.toLong())
                                digest.update(buffer, 0, count)
                            }
                            payloads[entry.name] = size to digest.digest().toHex()
                        }
                    }
                    zip.closeEntry()
                }
            }
        } ?: error("无法读取 APK 备份")
        val manifestBytes = manifest ?: error("APK 备份缺少 manifest.tsv")
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(manifestBytes))
                .toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            error("APK 清单不是有效 UTF-8")
        }
        val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
        require(lines.firstOrNull() == "LocalKeep-App-Manifest\t1") { "APK 清单格式或版本不受支持" }
        require(lines.size - 1 in 1..MAX_APK_FILES) { "APK 清单条目数量无效" }
        val items = lines.drop(1).mapIndexed { index, line ->
            val fields = line.split('\t')
            require(fields.size == 7) { "APK 清单第 ${index + 2} 行格式错误" }
            val packageName = fields[0]
            require(packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) { "APK 包名无效" }
            val label = decodeUtf8(fields[1], "应用名称")
            val version = decodeUtf8(fields[2], "版本名称")
            val versionCode = fields[3].toLongOrNull() ?: error("APK 版本号无效")
            require(versionCode >= 0) { "APK 版本号无效" }
            val entryName = decodeUtf8(fields[4], "APK 路径")
            require(isSafeApkEntry(entryName) && entryName.startsWith("apps/$packageName/")) {
                "APK 清单路径与包名不匹配"
            }
            val size = fields[5].toLongOrNull() ?: error("APK 文件大小无效")
            require(size > 0 && fields[6].matches(Regex("[0-9a-fA-F]{64}"))) {
                "APK 文件大小或 SHA-256 无效"
            }
            ApkItem(packageName, label, version, versionCode, entryName,
                entryName.substringAfterLast('/'), size, fields[6].lowercase())
        }
        require(items.map { it.entryName }.toSet().size == items.size) { "APK 清单存在重复路径" }
        require(items.map { it.packageName }.distinct().size <= MAX_APPS) { "应用数量超过安全上限" }
        require(items.size == payloads.size) { "APK 清单与压缩包条目数量不一致" }
        items.forEach { item ->
            val actual = payloads[item.entryName] ?: error("APK 文件缺失：${item.entryName}")
            require(actual.first == item.size && actual.second == item.sha256) {
                "APK 校验失败：${item.packageName}/${item.fileName}"
            }
        }
        val groups = items.groupBy { it.packageName }
        groups.forEach { (packageName, group) ->
            require(group.any { it.fileName == "base.apk" }) { "应用 $packageName 缺少 base.apk" }
            require(group.map { it.fileName }.toSet().size == group.size) { "应用 $packageName 存在重复 APK 文件名" }
            require(group.all { it.versionCode == group.first().versionCode }) {
                "应用 $packageName 的版本清单不一致"
            }
        }
        return Preview(groups.size, items.size, totalBytes, items)
    }

    fun restore(
        context: Context,
        archive: Uri,
        destination: Uri,
        onProgress: (Int, Int) -> Unit,
        onDetailedProgress: (Int, Int, Long, Long, String, String) -> Unit = { done, total, _, _, _, _ -> onProgress(done, total) },
        checkCancelled: () -> Unit = {}
    ): RestoreResult {
        val checked = preview(context, archive, checkCancelled)
        val root = DocumentFile.fromTreeUri(context, destination) ?: error("无法访问恢复目录")
        require(root.canWrite()) { "恢复目录不可写" }
        val created = mutableListOf<DocumentFile>()
        val packageFolders = linkedMapOf<String, DocumentFile>()
        val itemsByEntry = checked.items.associateBy { it.entryName }
        try {
            checked.items.groupBy { it.packageName }.forEach { (packageName, group) ->
                val displayName = group.firstOrNull()?.appLabel?.takeIf { it.isNotBlank() } ?: "应用"
                val folderName = uniqueName(root, displayName)
                val folder = root.createDirectory(folderName) ?: error("无法创建应用目录：$folderName")
                created += folder
                packageFolders[packageName] = folder
            }
            var restored = 0
            var bytesTotal = 0L
            context.contentResolver.openInputStream(archive)?.use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zip ->
                    while (true) {
                        checkCancelled()
                        val entry = zip.nextEntry ?: break
                        val item = itemsByEntry[entry.name]
                        if (item != null) {
                            val folder = packageFolders[item.packageName] ?: error("应用目录丢失")
                            val output = folder.createFile("application/vnd.android.package-archive", item.fileName)
                                ?: error("无法创建 APK 文件：${item.fileName}")
                            created += output
                            val digest = MessageDigest.getInstance("SHA-256")
                            var size = 0L
                            var lastProgressBytes = 0L
                            var lastProgressNanos = System.nanoTime()
                            val expectedTotal = checked.totalBytes
                            context.contentResolver.openOutputStream(output.uri, "w")?.use { target ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    checkCancelled()
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    target.write(buffer, 0, count)
                                    digest.update(buffer, 0, count)
                                    size = Math.addExact(size, count.toLong())
                                    val now = System.nanoTime()
                                    if (size - lastProgressBytes >= 4L * 1024L * 1024L ||
                                        now - lastProgressNanos >= 250_000_000L) {
                                        onDetailedProgress(restored, checked.apkFiles, bytesTotal + size,
                                            expectedTotal, item.packageName, item.fileName)
                                        lastProgressBytes = size
                                        lastProgressNanos = now
                                    }
                                }
                            } ?: error("无法写入 APK 文件：${item.fileName}")
                            require(size == item.size && digest.digest().toHex() == item.sha256) {
                                "恢复时 APK 校验失败：${item.packageName}/${item.fileName}"
                            }
                            bytesTotal = Math.addExact(bytesTotal, size)
                            restored++
                            onProgress(restored, checked.apkFiles)
                            onDetailedProgress(restored, checked.apkFiles, bytesTotal,
                                expectedTotal, item.packageName, item.fileName)
                        }
                        zip.closeEntry()
                    }
                }
            } ?: error("无法重新读取 APK 备份")
            require(restored == checked.apkFiles) { "恢复的 APK 数量与清单不一致" }
            return RestoreResult(checked.apps, restored, bytesTotal)
        } catch (failure: Exception) {
            created.asReversed().forEach { runCatching { it.delete() } }
            if (failure is CancellationException) throw failure
            throw IllegalStateException("APK 恢复失败，已尝试清理本次创建的文件：${failure.message}", failure)
        }
    }

    private fun isSafeApkEntry(value: String): Boolean {
        if (value.contains("..") || value.contains('\\') || value.startsWith('/')) return false
        val match = Regex("^apps/([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+)/(base\\.apk|split-[0-9]{3}\\.apk)$")
            .matchEntire(value) ?: return false
        return match.groupValues[1].isNotBlank()
    }

    private fun decodeUtf8(value: String, field: String): String {
        val bytes = try { Base64.getDecoder().decode(value) } catch (_: IllegalArgumentException) {
            error("APK 清单${field}编码错误")
        }
        val decoder = Charsets.UTF_8.newDecoder()
        return try { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
        catch (_: Exception) { error("APK 清单${field}不是有效 UTF-8") }
    }

    private fun readBounded(zip: ZipInputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = zip.read(buffer)
            if (count < 0) break
            require(output.size() + count <= limit) { "APK 清单超过安全大小限制" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun uniqueName(folder: DocumentFile, original: String): String {
        if (folder.findFile(original) == null) return original
        for (index in 1..9999) {
            val candidate = "$original ($index)"
            if (folder.findFile(candidate) == null) return candidate
        }
        error("恢复目录中同名应用过多")
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
