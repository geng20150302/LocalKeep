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
import java.util.UUID

object BackupEngine {
    private const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
    private const val MAX_FILES = 10_000

    data class Result(val archiveName: String, val fileCount: Int, val totalBytes: Long)
    data class VerificationResult(val valid: Boolean, val checkedFiles: Int, val totalBytes: Long, val errors: List<String>)

    fun createArchive(
        context: Context,
        destination: Uri,
        sources: List<Uri>,
        onProgress: (Int, Int) -> Unit,
        onDetailedProgress: (Int, Int, Long, Long, String) -> Unit = { done, total, _, _, _ -> onProgress(done, total) }
    ): Result {
        require(sources.isNotEmpty()) { "请先选择要备份的文件" }
        require(sources.size <= MAX_FILES) { "单次备份文件数量超过安全上限" }
        val resolver = context.contentResolver
        val folder = DocumentFile.fromTreeUri(context, destination)
            ?: error("无法访问备份目录")
        require(folder.canWrite()) { "备份目录不可写" }

        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val uniqueSuffix = UUID.randomUUID().toString().take(8)
        val archiveName = "LocalKeep-$stamp-$uniqueSuffix.zip"
        // Write under a temporary name first. A process death must not leave a
        // partial archive that looks like a completed backup to the user.
        val temporaryName = ".LocalKeep-$stamp-$uniqueSuffix.partial"
        val output = folder.createFile("application/zip", temporaryName)
            ?: error("无法在目标目录创建临时备份文件")

        try {
            val expectedSizes = sources.map { uri ->
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).takeIf { it >= 0 } else null
                }
            }
            val expectedTotal = if (expectedSizes.all { it != null }) expectedSizes.filterNotNull().sum() else -1L
            var completedBytes = 0L
            var totalBytes = 0L
            resolver.openOutputStream(output.uri, "w")?.use { raw ->
                ZipOutputStream(raw.buffered()).use { zip ->
                    val records = StringBuilder("LocalKeep-Manifest\t1\n")
                    sources.forEachIndexed { index, uri ->
                        val name = displayName(resolver, uri) ?: "file-$index"
                        val entryName = "files/%04d-%s".format(index + 1, safeName(name))
                        val digest = MessageDigest.getInstance("SHA-256")
                        var size = 0L
                        var lastProgressBytes = 0L
                        var lastProgressNanos = System.nanoTime()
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
                                val now = System.nanoTime()
                                if (size - lastProgressBytes >= 4L * 1024L * 1024L ||
                                    now - lastProgressNanos >= 250_000_000L) {
                                    onDetailedProgress(index, sources.size, completedBytes + size, expectedTotal, name)
                                    lastProgressBytes = size
                                    lastProgressNanos = now
                                }
                            }
                        }
                        zip.closeEntry()
                        totalBytes += size
                        val encodedName = Base64.getEncoder().encodeToString(name.toByteArray(Charsets.UTF_8))
                        val mime = resolver.getType(uri) ?: "application/octet-stream"
                        val encodedMime = Base64.getEncoder().encodeToString(mime.toByteArray(Charsets.UTF_8))
                        records.append(listOf(entryName, encodedName, encodedMime, size.toString(),
                            digest.digest().toHex()).joinToString("\t")).append('\n')
                        completedBytes += size
                        onProgress(index + 1, sources.size)
                        onDetailedProgress(index + 1, sources.size, completedBytes, expectedTotal, name)
                    }
                    zip.putNextEntry(ZipEntry("manifest.tsv"))
                    zip.write(records.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            } ?: error("无法写入备份文件")
            require(output.renameTo(archiveName)) {
                "备份数据已写入，但无法将临时文件改名为正式 ZIP；临时文件名：$temporaryName"
            }
            return Result(archiveName, sources.size, totalBytes)
        } catch (failure: Exception) {
            runCatching { output.delete() }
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
                    val bytes = readBoundedEntry(zip, MAX_MANIFEST_BYTES)
                    manifestText = bytes.toString(Charsets.UTF_8)
                } else {
                    if (!entry.name.startsWith("files/") || entry.name.contains("..") ||
                        entry.name.contains('\\') || payloads.containsKey(entry.name)) {
                        error("备份包含非法或重复条目：${entry.name}")
                    }
                    if (payloads.size >= MAX_FILES) error("备份文件数量超过安全上限")
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                        size = Math.addExact(size, count.toLong())
                    }
                    payloads[entry.name] = size to digest.digest().toHex()
                }
                zip.closeEntry()
            }
        }

        val manifest = manifestText ?: return VerificationResult(false, 0, 0, listOf("缺少 manifest.tsv"))
        val lines = manifest.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.size - 1 > MAX_FILES) {
            return VerificationResult(false, 0, 0, listOf("清单文件数量超过安全上限"))
        }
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
            if (!name.startsWith("files/") || name.contains("..") || name.contains('\\') || !declared.add(name)) {
                errors += "清单存在非法或重复条目：$name"
                return@forEachIndexed
            }
            val expectedSize = fields[3].toLongOrNull()
            val actual = payloads[name]
            if (expectedSize == null || expectedSize < 0 || actual == null) {
                errors += "文件缺失或大小无效：$name"
                return@forEachIndexed
            }
            if (!fields[4].matches(Regex("[0-9a-fA-F]{64}")) ||
                expectedSize != actual.first || !fields[4].equals(actual.second, ignoreCase = true)) {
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
            total = Math.addExact(total, actual.first)
        }
        if (declared.size != payloads.size) errors += "清单与压缩包中的文件数量不一致"
        return VerificationResult(errors.isEmpty(), checked, total, errors)
    }

    data class ArchiveItem(
        val entryName: String,
        val fileName: String,
        val mimeType: String,
        val size: Long,
        val sha256: String
    )
    data class RestoreResult(val restoredFiles: Int, val totalBytes: Long, val renamedFiles: Int)

    fun previewArchive(context: Context, archive: Uri): List<ArchiveItem> {
        val verification = verifyArchive(context, archive)
        require(verification.valid) {
            "备份校验未通过：" + verification.errors.take(3).joinToString("；")
        }
        val resolver = context.contentResolver
        val manifestText = resolver.openInputStream(archive)?.use { raw ->
            ZipInputStream(BufferedInputStream(raw)).use { zip ->
                var found: String? = null
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == "manifest.tsv") {
                        require(found == null) { "备份中存在重复清单" }
                        found = readBoundedEntry(zip, MAX_MANIFEST_BYTES).toString(Charsets.UTF_8)
                    }
                    zip.closeEntry()
                }
                found
            }
        } ?: error("无法读取备份清单")
        return parseManifest(manifestText)
    }

    fun restoreArchive(
        context: Context,
        archive: Uri,
        destination: Uri,
        onProgress: (Int, Int) -> Unit,
        onDetailedProgress: (Int, Int, Long, Long, String) -> Unit = { done, total, _, _, _ -> onProgress(done, total) },
        checkCancelled: () -> Unit = {}
    ): RestoreResult {
        val items = previewArchive(context, archive)
        require(items.isNotEmpty()) { "备份中没有可恢复的文件" }
        val resolver = context.contentResolver
        val folder = DocumentFile.fromTreeUri(context, destination) ?: error("无法访问恢复目录")
        require(folder.canWrite()) { "恢复目录不可写" }
        val itemByEntry = items.associateBy { it.entryName }
        val created = mutableListOf<DocumentFile>()
        var totalBytes = 0L
        val expectedTotal = items.sumOf { it.size }
        var renamed = 0
        try {
            resolver.openInputStream(archive)?.use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zip ->
                    while (true) {
                        checkCancelled()
                        val entry = zip.nextEntry ?: break
                        val item = itemByEntry[entry.name]
                        if (item != null && !entry.isDirectory) {
                            val safeOriginal = safeRestoreName(item.fileName)
                            val outputName = uniqueName(folder, safeOriginal)
                            if (outputName != safeOriginal) renamed++
                            val output = folder.createFile(item.mimeType, outputName)
                                ?: error("无法创建恢复文件：$outputName")
                            created += output
                            try {
                                val digest = MessageDigest.getInstance("SHA-256")
                                var written = 0L
                                var lastProgressBytes = 0L
                                var lastProgressNanos = System.nanoTime()
                                resolver.openOutputStream(output.uri, "w")?.use { target ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        checkCancelled()
                                        val count = zip.read(buffer)
                                        if (count < 0) break
                                        target.write(buffer, 0, count)
                                        digest.update(buffer, 0, count)
                                        written = Math.addExact(written, count.toLong())
                                        val now = System.nanoTime()
                                        if (written - lastProgressBytes >= 4L * 1024L * 1024L ||
                                            now - lastProgressNanos >= 250_000_000L) {
                                            onDetailedProgress(created.size - 1, items.size, totalBytes + written,
                                                expectedTotal, outputName)
                                            lastProgressBytes = written
                                            lastProgressNanos = now
                                        }
                                    }
                                } ?: error("无法写入恢复文件：$outputName")
                                require(written == item.size && digest.digest().toHex() == item.sha256) {
                                    "恢复过程中备份内容发生变化或校验失败：$outputName"
                                }
                                totalBytes = Math.addExact(totalBytes, written)
                                onProgress(created.size, items.size)
                                onDetailedProgress(created.size, items.size, totalBytes, expectedTotal, outputName)
                            } catch (failure: Exception) {
                                output.delete()
                                created.remove(output)
                                throw failure
                            }
                        }
                        zip.closeEntry()
                    }
                }
            } ?: error("无法重新打开备份文件")
            require(created.size == items.size) { "恢复文件数量与备份清单不一致" }
            return RestoreResult(created.size, totalBytes, renamed)
        } catch (failure: Exception) {
            created.asReversed().forEach { runCatching { it.delete() } }
            throw failure
        }
    }

    private fun parseManifest(text: String): List<ArchiveItem> {
        val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
        require(lines.size - 1 <= MAX_FILES) { "清单文件数量超过安全上限" }
        require(lines.firstOrNull() == "LocalKeep-Manifest\t1") { "清单格式或版本不受支持" }
        return lines.drop(1).mapIndexed { index, line ->
            val fields = line.split('\t')
            require(fields.size == 5) { "清单第 ${index + 2} 行格式错误" }
            val entry = fields[0]
            require(entry.startsWith("files/") && !entry.contains("..") && !entry.contains('\\')) {
                "清单包含非法路径"
            }
            val name = String(Base64.getDecoder().decode(fields[1]), Charsets.UTF_8)
            val mime = String(Base64.getDecoder().decode(fields[2]), Charsets.UTF_8)
            val size = fields[3].toLongOrNull() ?: error("清单文件大小无效")
            require(size >= 0 && fields[4].matches(Regex("[0-9a-fA-F]{64}"))) { "清单文件大小或 SHA-256 无效" }
            ArchiveItem(entry, name, mime.ifBlank { "application/octet-stream" }, size, fields[4].lowercase())
        }.also { items ->
            require(items.map { it.entryName }.toSet().size == items.size) { "清单存在重复条目" }
        }
    }

    private fun readBoundedEntry(zip: ZipInputStream, limit: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = zip.read(buffer)
            if (count < 0) break
            require(bytes.size() + count <= limit) { "备份清单超过安全大小限制" }
            bytes.write(buffer, 0, count)
        }
        return bytes.toByteArray()
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun safeRestoreName(value: String): String {
        val cleaned = value.substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.code < 32 || it.code == 127 }
            .trim()
            .take(180)
        return cleaned.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "restored-file"
    }

    private fun uniqueName(folder: DocumentFile, original: String): String {
        if (folder.findFile(original) == null) return original
        val dot = original.lastIndexOf('.')
        val base = if (dot > 0) original.substring(0, dot) else original
        val extension = if (dot > 0) original.substring(dot) else ""
        for (index in 1..9999) {
            val candidate = "$base ($index)$extension"
            if (folder.findFile(candidate) == null) return candidate
        }
        error("目标目录中同名文件过多，无法安全生成新文件名")
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    private fun safeName(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100).ifBlank { "file" }
}
