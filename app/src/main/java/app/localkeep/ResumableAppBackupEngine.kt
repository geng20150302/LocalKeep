package app.localkeep

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Build
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Directory-based APK export. Each APK is independently committed and verified, so a
 * stopped WorkManager run can safely re-check completed packages and continue.
 *
 * Checkpoints are immutable generations: the newest valid generation is selected on
 * restart. This avoids relying on provider rename/replace semantics for job.json.
 */
object ResumableAppBackupEngine {
    private const val FORMAT_VERSION = 1
    private const val ROOT_PREFIX = "LocalKeep-APK-"
    private const val CHECKPOINT_PREFIX = "checkpoint-"
    private const val BUFFER_SIZE = 128 * 1024

    data class Progress(
        val completedApps: Int,
        val totalApps: Int,
        val packageName: String,
        val bytesProcessed: Long
    )

    data class Result(
        val jobId: String,
        val completedApps: Int,
        val failedApps: Int,
        val apkFiles: Int,
        val bytes: Long
    )

    private data class Artifact(
        val name: String,
        val size: Long,
        val sha256: String
    )

    private data class AppRecord(
        val packageName: String,
        val versionCode: Long,
        val versionName: String,
        val artifacts: List<Artifact>,
        val error: String? = null
    )

    private data class JobState(
        val jobId: String,
        val treeUri: String,
        val selectedPackages: List<String>,
        val apps: Map<String, AppRecord>,
        val generation: Long
    )

    suspend fun export(
        context: Context,
        treeUri: Uri,
        selectedPackageNames: Set<String>,
        onProgress: (Progress) -> Unit
    ): Result {
        require(selectedPackageNames.isNotEmpty()) { "请至少选择一个应用" }
        require(selectedPackageNames.size <= 1_000) { "所选应用数量超过安全上限" }
        val selected = selectedPackageNames.toSortedSet().toList()
        selected.forEach { require(validPackageName(it)) { "无效应用包名：$it" } }

        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: error("无法访问所选目录，请重新选择备份目录")
        require(root.isDirectory && root.canWrite()) { "所选目录不可写，请检查目录权限" }

        val jobId = findOrCreateJobId(root, treeUri, selected)
        val jobDir = root.findFile(ROOT_PREFIX + jobId)
            ?: error("备份任务目录丢失")
        val staging = jobDir.findFile("staging") ?: jobDir.createDirectory("staging")
            ?: error("无法创建临时备份目录")
        val appsDir = jobDir.findFile("apps") ?: jobDir.createDirectory("apps")
            ?: error("无法创建应用备份目录")

        var state = readLatestCheckpoint(context, jobDir)
            ?: JobState(jobId, treeUri.toString(), selected, emptyMap(), 0L)
        require(state.jobId == jobId && state.treeUri == treeUri.toString()) {
            "备份任务记录与目标目录不匹配"
        }
        require(state.selectedPackages == selected) { "该任务的应用选择清单已改变，请新建备份任务" }

        var bytesProcessed = 0L
        var apkFiles = 0
        var failedApps = 0

        for ((index, packageName) in selected.withIndex()) {
            currentCoroutineContext().ensureActive()
            val existing = state.apps[packageName]
            if (existing != null && existing.error == null &&
                verifyAppRecord(context, appsDir, packageName, existing)
            ) {
                apkFiles += existing.artifacts.size
                bytesProcessed += existing.artifacts.sumOf { it.size }
                onProgress(Progress(index + 1, selected.size, packageName, bytesProcessed))
                continue
            }

            try {
                val appInfo = getApplicationInfo(context, packageName)
                val packageInfo = getPackageInfo(context, packageName)
                val versionCode = packageVersionCode(packageInfo)
                val paths = listOfNotNull(appInfo.sourceDir) + appInfo.splitSourceDirs.orEmpty()
                require(paths.isNotEmpty()) { "应用没有可读取的 APK 文件" }

                val appFolder = appsDir.findFile(packageName)
                    ?: appsDir.createDirectory(packageName)
                    ?: error("无法创建应用目录：$packageName")
                val verifiedArtifacts = mutableListOf<Artifact>()

                paths.forEachIndexed { apkIndex, path ->
                    currentCoroutineContext().ensureActive()
                    val source = File(path)
                    require(source.isFile && source.canRead()) { "无法读取 APK：$path" }
                    val name = if (apkIndex == 0) "base.apk" else "split-%03d.apk".format(apkIndex)
                    val partName = "$name.part"
                    staging.findFile("$packageName.$partName")?.delete()
                    val staged = staging.createFile("application/vnd.android.package-archive", "$packageName.$partName")
                        ?: error("无法创建临时 APK 文件：$name")
                    val stagedDigest = MessageDigest.getInstance("SHA-256")
                    var stagedBytes = 0L
                    try {
                        source.inputStream().buffered().use { input ->
                            context.contentResolver.openOutputStream(staged.uri, "w")?.buffered()?.use { output ->
                                stagedBytes = copyAndHash(input, output, stagedDigest) {
                                    currentCoroutineContext().ensureActive()
                                    bytesProcessed += it
                                    onProgress(Progress(index, selected.size, packageName, bytesProcessed))
                                }
                            } ?: error("无法写入临时 APK 文件：$name")
                        }
                        val expectedHash = stagedDigest.digest().toHex()
                        val finalFile = appFolder.findFile(name)
                        if (finalFile != null && !finalFile.delete()) {
                            error("无法替换旧 APK 文件：$name")
                        }
                        val committed = appFolder.createFile("application/vnd.android.package-archive", name)
                            ?: error("无法创建最终 APK 文件：$name")
                        val commitDigest = MessageDigest.getInstance("SHA-256")
                        val committedBytes = context.contentResolver.openInputStream(staged.uri)?.buffered()?.use { input ->
                            context.contentResolver.openOutputStream(committed.uri, "w")?.buffered()?.use { output ->
                                copyAndHash(input, output, commitDigest) {
                                    currentCoroutineContext().ensureActive()
                                }
                            } ?: error("无法提交 APK 文件：$name")
                        } ?: error("无法重新读取临时 APK 文件：$name")
                        val finalHash = commitDigest.digest().toHex()
                        require(committedBytes == stagedBytes && finalHash == expectedHash) {
                            "APK 提交后校验失败：$name"
                        }
                        val recheck = hashDocument(context, committed)
                        require(recheck.first == stagedBytes && recheck.second == expectedHash) {
                            "APK 最终文件复核失败：$name"
                        }
                        verifiedArtifacts += Artifact(name, stagedBytes, expectedHash)
                    } finally {
                        // A leftover .part is never considered a committed artifact.
                        runCatching { staged.delete() }
                    }
                }

                val record = AppRecord(packageName, versionCode, packageInfo.versionName.orEmpty(), verifiedArtifacts)
                state = state.copy(apps = state.apps + (packageName to record), generation = state.generation + 1)
                writeCheckpoint(context, jobDir, state)
                apkFiles += verifiedArtifacts.size
                onProgress(Progress(index + 1, selected.size, packageName, bytesProcessed))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failedApps++
                val failed = AppRecord(packageName, -1L, "", emptyList(),
                    failure.message ?: failure.javaClass.simpleName)
                state = state.copy(apps = state.apps + (packageName to failed), generation = state.generation + 1)
                writeCheckpoint(context, jobDir, state)
            }
        }

        val finalState = readLatestCheckpoint(context, jobDir) ?: state
        val manifest = JSONObject()
            .put("formatVersion", FORMAT_VERSION)
            .put("jobId", jobId)
            .put("createdAt", System.currentTimeMillis())
            .put("selectedPackages", JSONArray(selected))
            .put("completedPackages", JSONArray(finalState.apps.values.filter { it.error == null }.map { it.packageName }))
            .put("failedPackages", JSONArray(finalState.apps.values.filter { it.error != null }.map {
                JSONObject().put("packageName", it.packageName).put("error", it.error)
            }))
            .put("apps", JSONArray(finalState.apps.values.sortedBy { it.packageName }.map { app ->
                JSONObject()
                    .put("packageName", app.packageName)
                    .put("versionCode", app.versionCode)
                    .put("versionName", app.versionName)
                    .put("error", app.error)
                    .put("artifacts", JSONArray(app.artifacts.map { artifact ->
                        JSONObject().put("name", artifact.name)
                            .put("size", artifact.size).put("sha256", artifact.sha256)
                    }))
            }))
        writeDocument(context, jobDir, "manifest.json", manifest.toString(2))
        return Result(jobId, finalState.apps.values.count { it.error == null },
            finalState.apps.values.count { it.error != null }, apkFiles, bytesProcessed)
    }

    private fun findOrCreateJobId(root: DocumentFile, treeUri: Uri, selected: List<String>): String {
        // A new task always gets a new ID. A restart is identified by the stable work input job ID
        // in the worker integration; this fallback creates a collision-resistant directory.
        val id = java.util.UUID.randomUUID().toString()
        val dir = root.createDirectory(ROOT_PREFIX + id) ?: error("无法创建备份任务目录")
        dir.createDirectory("staging") ?: error("无法创建临时目录")
        dir.createDirectory("apps") ?: error("无法创建应用目录")
        return id
    }

    private suspend fun copyAndHash(
        input: InputStream,
        output: OutputStream,
        digest: MessageDigest,
        onBytes: suspend (Long) -> Unit
    ): Long {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            total = Math.addExact(total, count.toLong())
            onBytes(count.toLong())
        }
        output.flush()
        return total
    }

    private fun readLatestCheckpoint(context: Context, jobDir: DocumentFile): JobState? {
        return jobDir.listFiles()
            .filter { it.name?.startsWith(CHECKPOINT_PREFIX) == true && it.name.endsWith(".json") }
            .sortedByDescending { it.name }
            .firstNotNullOfOrNull { file ->
                runCatching { parseState(context.contentResolver.openInputStream(file.uri)!!.bufferedReader().use { it.readText() }) }.getOrNull()
            }
    }

    private fun writeCheckpoint(context: Context, jobDir: DocumentFile, state: JobState) {
        val json = JSONObject()
            .put("formatVersion", FORMAT_VERSION)
            .put("jobId", state.jobId)
            .put("treeUri", state.treeUri)
            .put("selectedPackages", JSONArray(state.selectedPackages))
            .put("generation", state.generation)
            .put("apps", JSONArray(state.apps.values.sortedBy { it.packageName }.map { app ->
                JSONObject().put("packageName", app.packageName)
                    .put("versionCode", app.versionCode).put("versionName", app.versionName)
                    .put("error", app.error)
                    .put("artifacts", JSONArray(app.artifacts.map { a ->
                        JSONObject().put("name", a.name).put("size", a.size).put("sha256", a.sha256)
                    }))
            }))
        writeDocument(context, jobDir, "$CHECKPOINT_PREFIX%020d.json".format(state.generation), json.toString())
    }

    private fun writeDocument(context: Context, parent: DocumentFile, name: String, content: String) {
        val existing = parent.findFile(name)
        val target = existing ?: parent.createFile("application/json", name)
            ?: error("无法创建任务记录：$name")
        context.contentResolver.openOutputStream(target.uri, "w")?.bufferedWriter()?.use { it.write(content) }
            ?: error("无法写入任务记录：$name")
        val readBack = context.contentResolver.openInputStream(target.uri)?.bufferedReader()?.use { it.readText() }
            ?: error("无法复核任务记录：$name")
        require(readBack == content) { "任务记录写入后复核失败：$name" }
    }

    private fun parseState(raw: String): JobState {
        val json = JSONObject(raw)
        require(json.getInt("formatVersion") == FORMAT_VERSION) { "不支持的备份任务格式" }
        val apps = linkedMapOf<String, AppRecord>()
        val array = json.getJSONArray("apps")
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            val artifacts = item.getJSONArray("artifacts")
            apps[item.getString("packageName")] = AppRecord(
                item.getString("packageName"), item.getLong("versionCode"), item.optString("versionName"),
                (0 until artifacts.length()).map { n ->
                    val a = artifacts.getJSONObject(n)
                    Artifact(a.getString("name"), a.getLong("size"), a.getString("sha256"))
                }, item.optString("error").takeIf { it.isNotBlank() && it != "null" }
            )
        }
        val selected = json.getJSONArray("selectedPackages")
        return JobState(json.getString("jobId"), json.getString("treeUri"),
            (0 until selected.length()).map { selected.getString(it) }, apps, json.getLong("generation"))
    }

    private fun verifyAppRecord(context: Context, appsDir: DocumentFile, packageName: String, record: AppRecord): Boolean {
        return runCatching {
            val info = getPackageInfo(context, packageName)
            require(packageVersionCode(info) == record.versionCode)
            val folder = appsDir.findFile(packageName) ?: error("missing package folder")
            record.artifacts.isNotEmpty() && record.artifacts.all { artifact ->
                val file = folder.findFile(artifact.name) ?: error("missing artifact")
                val (size, hash) = hashDocument(context, file)
                size == artifact.size && hash == artifact.sha256
            }
        }.getOrDefault(false)
    }

    private fun hashDocument(context: Context, file: DocumentFile): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        context.contentResolver.openInputStream(file.uri)?.buffered()?.use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                size = Math.addExact(size, count.toLong())
            }
        } ?: error("无法读取已提交文件")
        return size to digest.digest().toHex()
    }

    private fun getApplicationInfo(context: Context, packageName: String): ApplicationInfo {
        @Suppress("DEPRECATION")
        return context.packageManager.getApplicationInfo(packageName, 0)
    }

    private fun getPackageInfo(context: Context, packageName: String): PackageInfo {
        @Suppress("DEPRECATION")
        return context.packageManager.getPackageInfo(packageName, 0)
    }

    private fun packageVersionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()

    private fun validPackageName(value: String): Boolean =
        value.length <= 255 && value.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
