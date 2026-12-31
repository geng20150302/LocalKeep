package app.localkeep

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import java.io.BufferedInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object BackupEngine {
    data class Result(val archiveName: String, val fileCount: Int, val totalBytes: Long)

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
                            digest.digest().joinToString("") { "%02x".format(it) }).joinToString("\t"))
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

    private fun displayName(resolver: ContentResolver, uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    private fun safeName(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100).ifBlank { "file" }
}
