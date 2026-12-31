package app.localkeep

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object BackupEngine {
    data class Result(val archiveName: String, val fileCount: Int, val totalBytes: Long)
    data class VerificationResult(val valid: Boolean, val checkedFiles: Int, val totalBytes: Long, val errors: List<String>)

    fun createArchive(
        context: Context,
        destination: Uri,
        sources: List<Uri>,
        onProgress: (Int, Int) -> Unit
    ): Result {
        require(sources.isNotEmpty()) { "请先选择要备份的文件" }
        val resolver = context.contentResolver
        val folder = DocumentFile.fromTreeUri(context, destination)
            ?: error("无法访问备份目录")
        require(folder.canWrite()) { "备份目录不可写" }

        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val archiveName = "LocalKeep-$stamp.zip"
        val output = folder.createFile("application/zip", archiveName)
            ?: error("无法在目标目录创建备份文件")

        try {
            var totalBytes = 0L
            resolver.openOutputStream(output.uri, "w")?.use { raw ->
                ZipOutputStream(raw.buffered()).use { zip ->
                    val records = StringBuilder("LocalKeep-Manifest\t1\n")
                    sources.forEachIndexed { index, uri ->
                        val name = displayName(resolver, uri) ?: "file-$index"
                        val entryName = "files/%04d-%s".format(index + 1, safeName(name))
                        val digest = MessageDigest.getInstance("SHA-256")
                        var size = 0L
                        zip.putNextEntry(ZipEntry(entryName))
                        val input = resolver.openInputStream(uri)
                            ?: error("无法读取文件：$name")
                        BufferedInputStream(input).use { stream ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = stream.read(buffer)
                                if (count < 0) break
                                zip.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                size += count
                            }
                        }
                        zip.closeEntry()
                        totalBytes += size
                        val encodedName = Base64.getEncoder().encodeToString(name.toByteArray(Charsets.UTF_8))
                        val mime = resolver.getType(uri) ?: "application/octet-stream"
                        val encodedMime = Base64.getEncoder().encodeToString(mime.toByteArray(Charsets.UTF_8))
                        records.append(listOf(entryName, encodedName, encodedMime, size.toString(),
                            digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }).joinToString("\t"))
                            .append('\n')
                        onProgress(index + 1, sources.size)
                    }
                    zip.putNextEntry(ZipEntry("manifest.tsv"))
                    zip.write(records.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            } ?: error("无法写入备份文件")
            return Result(archiveName, sources.size, totalBytes)
        } catch (failure: Exception) {
            output.delete()
            throw failure
        }
    }


    fun verifyArchive(context: Context, archive: Uri): VerificationResult {
        val resolver = context.contentResolver
        val payloads = linkedMapOf<String, Pair<Long, String>>()
        var manifestText: String? = null
        val input = resolver.openInputStream(archive) ?: error("无法读取备份文件")
        ZipInputStream(BufferedInputStream(input)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) {
                    zip.closeEntry()
                    continue
                }
                if (entry.name == "manifest.tsv") {
                    if (manifestText != null) error("备份中存在重复清单")
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        if (bytes.size() + count > 2 * 1024 * 1024) error("备份清单超过安全大小限制")
                        bytes.write(buffer, 0, count)
                    }
                    manifestText = bytes.toString("UTF-8")
                } else {
                    if (!entry.name.startsWith("files/") || entry.name.contains("..") || payloads.containsKey(entry.name)) {
                        error("备份包含非法或重复条目：${entry.name}")
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                        size += count
                    }
                    val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    payloads[entry.name] = size to hash
                }
                zip.closeEntry()
            }
        }

        val manifest = manifestText ?: return VerificationResult(false, 0, 0, listOf("缺少 manifest.tsv"))
        val lines = manifest.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.firstOrNull() != "LocalKeep-Manifest\t1") {
            return VerificationResult(false, 0, 0, listOf("清单格式或版本不受支持"))
        }

        val errors = mutableListOf<String>()
        val declared = mutableSetOf<String>()
        var checked = 0
        var total = 0L
        lines.drop(1).forEachIndexed { index, line ->
            val fields = line.split('\t')
            if (fields.size != 5) {
                errors += "清单第 ${index + 2} 行格式错误"
                return@forEachIndexed
            }
            val name = fields[0]
            if (!name.startsWith("files/") || name.contains("..") || !declared.add(name)) {
                errors += "清单存在非法或重复条目：$name"
                return@forEachIndexed
            }
            val expectedSize = fields[3].toLongOrNull()
            val actual = payloads[name]
            if (expectedSize == null || actual == null) {
                errors += "文件缺失或大小无效：$name"
                return@forEachIndexed
            }
            if (expectedSize != actual.first || !fields[4].equals(actual.second, ignoreCase = true)) {
                errors += "文件校验失败：$name"
                return@forEachIndexed
            }
            try {
                Base64.getDecoder().decode(fields[1])
                Base64.getDecoder().decode(fields[2])
            } catch (_: IllegalArgumentException) {
                errors += "文件元数据编码错误：$name"
                return@forEachIndexed
            }
            checked++
            total += actual.first
        }
        if (declared.size != payloads.size) errors += "清单与压缩包中的文件数量不一致"
        return VerificationResult(errors.isEmpty(), checked, total, errors)
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    private fun safeName(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100).ifBlank { "file" }
}
