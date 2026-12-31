package app.localkeep

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Reader/restorer for the directory-based APK format written by ResumableAppBackupEngine.
 * The user must select the exact LocalKeep-APK-<jobId> folder (the folder containing manifest.json).
 */
object ResumableAppArchiveEngine {
    private const val FORMAT_VERSION = 1
    private const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
    private const val MAX_APPS = 1_000
    private const val MAX_ARTIFACTS = 4_000

    data class Artifact(
        val name: String,
        val size: Long,
        val sha256: String
    )

    data class AppEntry(
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
        val artifacts: List<Artifact>
    )

    data class Preview(
        val jobId: String,
        val apps: List<AppEntry>,
        val failedPackages: List<String>,
        val totalBytes: Long
    ) {
        val apkFiles: Int get() = apps.sumOf { it.artifacts.size }
    }

    data class RestoreResult(val apps: Int, val apkFiles: Int, val totalBytes: Long)

    fun preview(context: Context, jobTreeUri: Uri): Preview {
        val jobDir = DocumentFile.fromTreeUri(context, jobTreeUri)
            ?: error("无法访问所选 APK 备份目录")
        require(jobDir.isDirectory && jobDir.canRead()) { "所选 APK 备份目录不可读" }
        val manifestFile = jobDir.findFile("manifest.json") ?: error(
            "所选目录不是本存 APK 备份任务目录；请进入 LocalKeep-APK-任务编号 文件夹后再选择"
        )
        require(manifestFile.isFile) { "APK 清单不是普通文件" }
        val manifestBytes = context.contentResolver.openInputStream(manifestFile.uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MAX_MANIFEST_BYTES) {
                    "APK 清单超过安全大小限制"
                }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: error("无法读取 APK 清单")
        require(manifestBytes.isNotEmpty()) { "APK 清单为空" }
        val raw = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(manifestBytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            error("APK 清单不是有效 UTF-8")
        }
        val json = JSONObject(raw)
        require(json.getInt("formatVersion") == FORMAT_VERSION) { "不支持的 APK 目录备份版本" }
        val jobId = json.getString("jobId")
        require(jobId.matches(Regex("[A-Za-z0-9-]{8,64}"))) { "APK 备份任务编号无效" }

        val appsArray = json.getJSONArray("apps")
        require(appsArray.length() in 1..MAX_APPS) { "APK 清单中的应用数量无效" }
        val apps = mutableListOf<AppEntry>()
        val failed = mutableListOf<String>()
        var artifactCount = 0
        var totalBytes = 0L
        val seenPackages = mutableSetOf<String>()

        for (i in 0 until appsArray.length()) {
            val app = appsArray.getJSONObject(i)
            val packageName = app.getString("packageName")
            require(validPackageName(packageName) && seenPackages.add(packageName)) {
                "APK 清单包含无效或重复包名"
            }
            val error = app.optString("error").takeIf { it.isNotBlank() && it != "null" }
            if (error != null) {
                failed += packageName
                continue
            }
            val artifactsJson = app.getJSONArray("artifacts")
            require(artifactsJson.length() in 1..128) { "应用 $packageName 的 APK 文件数量无效" }
            val artifacts = mutableListOf<Artifact>()
            val seenNames = mutableSetOf<String>()
            for (j in 0 until artifactsJson.length()) {
                artifactCount++
                require(artifactCount <= MAX_ARTIFACTS) { "APK 文件数量超过安全上限" }
                val item = artifactsJson.getJSONObject(j)
                val name = item.getString("name")
                require(isSafeArtifactName(name) && seenNames.add(name)) { "APK 文件名无效或重复：$name" }
                val size = item.getLong("size")
                val hash = item.getString("sha256").lowercase()
                require(size > 0 && hash.matches(Regex("[0-9a-f]{64}"))) {
                    "APK 文件大小或 SHA-256 无效：$name"
                }
                val artifact = Artifact(name, size, hash)
                val file = jobDir.findFile("apps")?.findFile(packageName)?.findFile(name)
                    ?: error("备份文件缺失：$packageName/$name")
                require(file.isFile) { "APK 备份条目不是普通文件：$packageName/$name" }
                val actual = hashDocument(context, file)
                require(actual.first == size && actual.second == hash) {
                    "APK 文件校验失败：$packageName/$name"
                }
                totalBytes = Math.addExact(totalBytes, size)
                artifacts += artifact
            }
            require(artifacts.any { it.name == "base.apk" }) { "应用 $packageName 缺少 base.apk" }
            apps += AppEntry(packageName, app.optString("versionName"), app.getLong("versionCode"), artifacts)
        }
        require(apps.isNotEmpty()) { "备份清单中没有可恢复的成功应用" }
        return Preview(jobId, apps, failed, totalBytes)
    }

    suspend fun restore(
        context: Context,
        jobTreeUri: Uri,
        destinationTreeUri: Uri,
        selectedPackages: Set<String>,
        onProgress: (Int, Int) -> Unit
    ): RestoreResult {
        require(selectedPackages.isNotEmpty()) { "请至少选择一个应用恢复" }
        val checked = preview(context, jobTreeUri)
        val selected = checked.apps.filter { it.packageName in selectedPackages }
        require(selected.size == selectedPackages.size) { "选择中包含清单不存在或备份失败的应用" }
        val sourceRoot = DocumentFile.fromTreeUri(context, jobTreeUri) ?: error("无法访问 APK 备份目录")
        val targetRoot = DocumentFile.fromTreeUri(context, destinationTreeUri) ?: error("无法访问恢复目标目录")
        require(targetRoot.isDirectory && targetRoot.canWrite()) { "恢复目标目录不可写" }

        val created = mutableListOf<DocumentFile>()
        var completed = 0
        var bytes = 0L
        var files = 0
        try {
            selected.forEach { app ->
                currentCoroutineContext().ensureActive()
                val folderName = uniqueName(targetRoot, app.packageName)
                val targetFolder = targetRoot.createDirectory(folderName)
                    ?: error("无法创建恢复目录：$folderName")
                created += targetFolder
                val sourceFolder = sourceRoot.findFile("apps")?.findFile(app.packageName)
                    ?: error("备份应用目录不存在：${app.packageName}")
                app.artifacts.forEach { artifact ->
                    currentCoroutineContext().ensureActive()
                    val source = sourceFolder.findFile(artifact.name)
                        ?: error("备份 APK 不存在：${app.packageName}/${artifact.name}")
                    val target = targetFolder.createFile("application/vnd.android.package-archive", artifact.name)
                        ?: error("无法创建恢复 APK：${artifact.name}")
                    created += target
                    val digest = MessageDigest.getInstance("SHA-256")
                    var copied = 0L
                    context.contentResolver.openInputStream(source.uri)?.buffered()?.use { input ->
                        context.contentResolver.openOutputStream(target.uri, "w")?.buffered()?.use { output ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                copied = Math.addExact(copied, count.toLong())
                            }
                            output.flush()
                        } ?: error("无法写入恢复 APK：${artifact.name}")
                    } ?: error("无法读取备份 APK：${artifact.name}")
                    require(copied == artifact.size && digest.digest().toHex() == artifact.sha256) {
                        "恢复后的 APK 校验失败：${app.packageName}/${artifact.name}"
                    }
                    bytes = Math.addExact(bytes, copied)
                    files++
                }
                completed++
                onProgress(completed, selected.size)
            }
            return RestoreResult(completed, files, bytes)
        } catch (cancelled: CancellationException) {
            created.asReversed().forEach { runCatching { it.delete() } }
            throw cancelled
        } catch (failure: Exception) {
            created.asReversed().forEach { runCatching { it.delete() } }
            throw IllegalStateException("目录 APK 恢复失败，已尝试清理本次创建的文件：${failure.message}", failure)
        }
    }

    private fun hashDocument(context: Context, file: DocumentFile): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        context.contentResolver.openInputStream(file.uri)?.buffered()?.use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                size = Math.addExact(size, count.toLong())
            }
        } ?: error("无法读取 APK 文件")
        return size to digest.digest().toHex()
    }

    private fun isSafeArtifactName(name: String): Boolean =
        name == "base.apk" || name.matches(Regex("split-[0-9]{3}\\.apk"))

    private fun validPackageName(name: String): Boolean =
        name.length <= 255 && name.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))

    private fun uniqueName(parent: DocumentFile, base: String): String {
        if (parent.findFile(base) == null) return base
        for (index in 1..9999) {
            val candidate = "$base ($index)"
            if (parent.findFile(candidate) == null) return candidate
        }
        error("恢复目录中同名应用过多")
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
