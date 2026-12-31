package app.localkeep

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.os.Bundle
import android.os.Build
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var destination by mutableStateOf<Uri?>(null)
    private var restoreDestination by mutableStateOf<Uri?>(null)
    private var archiveToRestore by mutableStateOf<Uri?>(null)
    private var archivePreview by mutableStateOf<List<BackupEngine.ArchiveItem>>(emptyList())
    private var apkArchive by mutableStateOf<Uri?>(null)
    private var apkRestoreFolder by mutableStateOf<Uri?>(null)
    private var apkPreview by mutableStateOf<AppArchiveEngine.Preview?>(null)
    private var resumableApkDirectory by mutableStateOf<Uri?>(null)
    private var resumableApkPreview by mutableStateOf<ResumableAppArchiveEngine.Preview?>(null)
    private var selectedDirectoryRestorePackages by mutableStateOf<Set<String>>(emptySet())
    private var availableApps by mutableStateOf<List<AppBackupEngine.AppCandidate>>(emptyList())
    private var selectedAppPackages by mutableStateOf<Set<String>>(emptySet())
    private var apkSearch by mutableStateOf("")
    private var pendingApkPackages: Set<String> = emptySet()
    private var sources by mutableStateOf<List<Uri>>(emptyList())
    private var status by mutableStateOf("请选择备份目录和文件。")
    private var busy by mutableStateOf(false)
    private var progress by mutableStateOf(0 to 0)
    private var pendingContactsAction: String? = null

    private val contactsPermissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val action = pendingContactsAction
        pendingContactsAction = null
        val requiredPermissions = when (action) {
            "export" -> arrayOf(Manifest.permission.READ_CONTACTS)
            "import" -> arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
            else -> emptyArray()
        }
        if (action != null && requiredPermissions.isNotEmpty() &&
            requiredPermissions.all { grants[it] == true }
        ) {
            if (action == "export") contactsExportPicker.launch("LocalKeep-Contacts.vcf")
            else contactsImportPicker.launch(arrayOf("text/vcard", "text/x-vcard", "*/*"))
        } else {
            status = "联系人权限未完整授予，未读取或修改联系人。"
        }
    }

    private val contactsExportPicker = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/vcard")
    ) { uri -> if (uri != null) exportContacts(uri) }

    private val contactsImportPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) importContacts(uri) }

    private val appBackupPicker = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri -> if (uri != null) enqueueAppBackup(uri, pendingApkPackages) }

    private val resumableApkBackupFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) enqueueResumableAppBackup(uri, pendingApkPackages)
    }

    private val diagnosticLogPicker = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri -> if (uri != null) exportDiagnosticLogs(uri) }

    private val apkArchivePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) previewApkArchive(uri)
    }

    private val apkRestoreFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            apkRestoreFolder = uri
            status = "APK 恢复目录已选择。"
        }
    }

    private val resumableApkDirectoryPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val granted = runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }.isSuccess
            if (granted) previewResumableApkDirectory(uri)
            else status = "无法持久读取所选目录，请重新选择备份任务目录。"
        }
    }

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val granted = runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }.isSuccess
            destination = uri
            status = if (granted) "备份目录已授权。" else "已选择备份目录；系统未允许持久化授权，本次会话可能需要重新选择。"
        }
    }

    private val sourcePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        sources = uris
        val persisted = uris.count { uri ->
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }.isSuccess
        }
        status = if (uris.isEmpty()) {
            "未选择文件。"
        } else {
            "已选择 ${uris.size} 个文件；已保存 ${persisted} 项长期读取授权。"
        }
    }

    private val verifyPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            verifyBackup(uri)
        }
    }

    private val archivePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            previewForRestore(uri)
        }
    }

    private val restoreFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            restoreDestination = uri
            status = "恢复目录已选择。"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(AppBackupWorker.UNIQUE_WORK_NAME)
            .observe(this) { workInfos ->
                val work = workInfos.firstOrNull() ?: return@observe
                when (work.state) {
                    WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED -> {
                        busy = true
                        val done = work.progress.getInt(AppBackupWorker.KEY_DONE, 0)
                        val total = work.progress.getInt(AppBackupWorker.KEY_TOTAL, pendingApkPackages.size)
                        val bytes = work.progress.getLong(AppBackupWorker.KEY_BYTES, 0L)
                        progress = done to total
                        status = if (bytes > 0L) {
                            "后台 APK 备份进行中：$done/$total 个应用，已处理 ${bytes / (1024L * 1024L)} MB。"
                        } else "后台 APK 备份正在排队或启动……"
                    }
                    WorkInfo.State.SUCCEEDED -> {
                        busy = false
                        val apps = work.outputData.getInt(AppBackupWorker.KEY_RESULT_APPS, 0)
                        val apks = work.outputData.getInt(AppBackupWorker.KEY_RESULT_APKS, 0)
                        val bytes = work.outputData.getLong(AppBackupWorker.KEY_RESULT_BYTES, 0L)
                        val failed = work.outputData.getInt(AppBackupWorker.KEY_RESULT_FAILED, 0)
                        if (apps > 0 || failed > 0) {
                            status = if (failed > 0) {
                                "APK 备份部分完成：成功 $apps 个应用，失败 $failed 个，已保存 $apks 个 APK（处理 $bytes 字节）。可查看诊断日志定位失败项。"
                            } else {
                                "APK 备份完成：$apps 个应用，$apks 个 APK，$bytes 字节。"
                            }
                        }
                    }
                    WorkInfo.State.FAILED -> {
                        busy = false
                        status = "后台 APK 备份失败：${work.outputData.getString(AppBackupWorker.KEY_ERROR) ?: "请导出诊断日志查看原因"}"
                    }
                    WorkInfo.State.CANCELLED -> {
                        busy = false
                        status = "后台 APK 备份已取消。"
                    }
                }
            }
        setContent {
            val useDarkColors = isSystemInDarkTheme()
            val colors = if (Build.VERSION.SDK_INT >= 31) {
                if (useDarkColors) dynamicDarkColorScheme(this@MainActivity)
                else dynamicLightColorScheme(this@MainActivity)
            } else {
                if (useDarkColors) androidx.compose.material3.darkColorScheme()
                else androidx.compose.material3.lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    HomeScreen(
                        destination = destination,
                        sourceCount = sources.size,
                        status = status,
                        busy = busy,
                        progress = progress,
                        onChooseFolder = { folderPicker.launch(null) },
                        onChooseFiles = { mimeTypes -> sourcePicker.launch(mimeTypes) },
                        onBackup = { startBackup() },
                        onVerify = { verifyPicker.launch(arrayOf("*/*")) },
                        onPreviewRestore = { archivePicker.launch(arrayOf("*/*")) },
                        onChooseRestoreFolder = { restoreFolderPicker.launch(null) },
                        restoreDestination = restoreDestination,
                        archivePreview = archivePreview,
                        canRestore = archiveToRestore != null && restoreDestination != null,
                        onRestore = { startRestore() },
                        onExportContacts = { requestContactsAccess("export") },
                        onImportContacts = { requestContactsAccess("import") },
                        onLoadApps = { loadApps() },
                        availableApps = availableApps,
                        selectedAppPackages = selectedAppPackages,
                        apkSearch = apkSearch,
                        onApkSearchChange = { apkSearch = it },
                        onToggleApp = { packageName, checked ->
                            selectedAppPackages = if (checked) selectedAppPackages + packageName
                                else selectedAppPackages - packageName
                        },
                        onSelectFilteredApps = { packages ->
                            selectedAppPackages = selectedAppPackages + packages
                        },
                        onClearSelectedApps = { selectedAppPackages = emptySet() },
                        onBackupApps = { chooseApkBackupDestination() },
                        apkPreview = apkPreview,
                        apkRestoreFolder = apkRestoreFolder,
                        onChooseApkArchive = { if (!busy) apkArchivePicker.launch(arrayOf("application/zip", "*/*")) },
                        onChooseApkRestoreFolder = { if (!busy) apkRestoreFolderPicker.launch(null) },
                        onRestoreApks = { restoreApks() },
                        onInstallApkApp = { packageName -> installApkApp(packageName) },
                        resumableApkPreview = resumableApkPreview,
                        selectedDirectoryRestorePackages = selectedDirectoryRestorePackages,
                        onChooseResumableApkDirectory = { if (!busy) resumableApkDirectoryPicker.launch(null) },
                        onToggleDirectoryRestorePackage = { packageName, checked ->
                            selectedDirectoryRestorePackages = if (checked) selectedDirectoryRestorePackages + packageName
                                else selectedDirectoryRestorePackages - packageName
                        },
                        onRestoreDirectoryApks = { restoreDirectoryApks() },
                        onInstallDirectoryApkApp = { packageName -> installDirectoryApkApp(packageName) },
                        onExportDiagnosticLogs = { if (!busy) diagnosticLogPicker.launch("LocalKeep-Diagnostics.txt") },
                        onUploadDiagnosticLogs = { token -> uploadDiagnosticLogs(token) }
                    )
                }
            }
        }
    }

    private fun requestContactsAccess(action: String) {
        if (busy) return
        pendingContactsAction = action
        val permissions = if (action == "export") {
            arrayOf(Manifest.permission.READ_CONTACTS)
        } else {
            arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
        }
        contactsPermissionRequest.launch(permissions)
    }

    private fun exportContacts(uri: Uri) {
        if (busy) return
        busy = true
        status = "正在导出联系人 vCard……"
        LocalLogStore.record(this, "contacts_export_started")
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    ContactsBackupEngine.exportVCard(this@MainActivity, uri)
                }
                LocalLogStore.record(this@MainActivity, "contacts_export_succeeded", "contacts=${result.contacts};bytes=${result.bytes}")
                status = "联系人导出完成：${result.contacts} 个联系人，${result.bytes} 字节。"
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "contacts_export_failed", error.message.orEmpty())
                status = "联系人导出失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun importContacts(uri: Uri) {
        if (busy) return
        busy = true
        status = "正在读取并导入联系人 vCard……"
        LocalLogStore.record(this, "contacts_import_started")
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    ContactsBackupEngine.importVCard(this@MainActivity, uri)
                }
                LocalLogStore.record(this@MainActivity, "contacts_import_finished", "imported=${result.imported};duplicates=${result.skippedDuplicates};failed=${result.failed}")
                status = "联系人导入处理完成：新增 ${result.imported} 个，跳过重复项 ${result.skippedDuplicates} 个，失败 ${result.failed} 个。"
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "contacts_import_failed", error.message.orEmpty())
                status = "联系人导入失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun loadApps() {
        if (busy) return
        busy = true
        status = "正在读取可备份的第三方应用列表……"
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    AppBackupEngine.listApps(this@MainActivity)
                }
                availableApps = result
                selectedAppPackages = emptySet()
                LocalLogStore.record(this@MainActivity, "apk_app_list_loaded", "count=${result.size}")
                status = "已发现 ${result.size} 个可备份应用；请勾选需要导出的项目。"
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "apk_app_list_failed", error.message.orEmpty())
                status = "读取应用列表失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun chooseApkBackupDestination() {
        if (busy) return
        if (selectedAppPackages.isEmpty()) {
            status = "请先加载应用列表并至少勾选一个应用。"
            return
        }
        pendingApkPackages = selectedAppPackages.toSet()
        resumableApkBackupFolderPicker.launch(null)
    }

    private fun enqueueResumableAppBackup(treeUri: Uri, selectedPackages: Set<String>) {
        if (selectedPackages.isEmpty()) {
            status = "没有选择要备份的应用。"
            return
        }
        val jobId = java.util.UUID.randomUUID().toString()
        val granted = runCatching {
            contentResolver.takePersistableUriPermission(
                treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.isSuccess
        if (!granted) {
            status = "系统未授予目录长期读写权限，请重新选择可授权的备份目录。"
            return
        }
        val request = OneTimeWorkRequestBuilder<AppBackupWorker>()
            .setInputData(workDataOf(
                AppBackupWorker.KEY_DESTINATION to treeUri.toString(),
                AppBackupWorker.KEY_PACKAGES to selectedPackages.toTypedArray(),
                AppBackupWorker.KEY_JOB_ID to jobId
            ))
            .addTag(AppBackupWorker.WORK_TAG)
            .build()
        WorkManager.getInstance(this).enqueueUniqueWork(
            AppBackupWorker.UNIQUE_WORK_NAME, ExistingWorkPolicy.KEEP, request
        )
        busy = true
        progress = 0 to selectedPackages.size
        status = "已创建可续传 APK 备份任务；目标目录：${treeUri.lastPathSegment ?: "已选择目录"}。"
        LocalLogStore.record(this, "apk_resumable_export_enqueued",
            "job_id=$jobId;selected_apps=${selectedPackages.size}")
    }

    private fun enqueueAppBackup(uri: Uri, selectedPackages: Set<String>) {
        if (selectedPackages.isEmpty()) {
            status = "没有选择要备份的应用。"
            return
        }
        if (selectedPackages.size > 1_000) {
            status = "所选应用数量超过安全上限。"
            return
        }
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val request = OneTimeWorkRequestBuilder<AppBackupWorker>()
            .setInputData(
                workDataOf(
                    AppBackupWorker.KEY_DESTINATION to uri.toString(),
                    AppBackupWorker.KEY_PACKAGES to selectedPackages.toTypedArray()
                )
            )
            .addTag(AppBackupWorker.WORK_TAG)
            .build()
        WorkManager.getInstance(this).enqueueUniqueWork(
            AppBackupWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
        busy = true
        progress = 0 to selectedPackages.size
        status = "APK 备份任务已交给后台任务管理器；可离开此页面，通知栏会显示进度。"
        LocalLogStore.record(this, "apk_export_enqueued", "selected_apps=${selectedPackages.size}")
    }

    private fun exportDiagnosticLogs(uri: Uri) {
        if (busy) return
        busy = true
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    LocalLogStore.record(this@MainActivity, "diagnostic_log_export_requested")
                    LocalLogStore.export(this@MainActivity, uri)
                }
                status = "诊断日志已导出到你选择的位置；文件只包含本存自身的操作事件，不含系统 logcat。"
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "diagnostic_log_export_failed", error.message.orEmpty())
                status = "诊断日志导出失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun uploadDiagnosticLogs(token: String) {
        if (busy) return
        if (token.isBlank()) { status = "请填写 GitHub Fine-grained token。"; return }
        busy = true
        status = "正在上传诊断日志……"
        lifecycleScope.launch {
            try {
                val issueUrl = withContext(Dispatchers.IO) {
                    val fullLog = LocalLogStore.snapshot(this@MainActivity)
                    val maxChars = 45_000
                    val logText = if (fullLog.length > maxChars) "[日志过长，仅保留末尾 " + maxChars + " 个字符]\n" + fullLog.takeLast(maxChars) else fullLog
                    val body = "由本存应用主动提交的诊断日志。\n\n> 用户已在应用内确认上传。日志不含备份归档或联系人/短信内容；设备型号、应用包名和错误摘要可能包含在日志中。\n\n```text\n" + logText + "\n```"
                    val payload = JSONObject().put("title", "[LocalKeep] 诊断日志").put("body", body)
                    val connection = URL("https://api.github.com/repos/geng20150302/LocalKeep/issues").openConnection() as HttpURLConnection
                    try {
                        connection.requestMethod = "POST"
                        connection.connectTimeout = 15000
                        connection.readTimeout = 30000
                        connection.doOutput = true
                        connection.setRequestProperty("Accept", "application/vnd.github+json")
                        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                        connection.setRequestProperty("Authorization", "Bearer " + token)
                        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                        val code = connection.responseCode
                        val response = (if (code in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        if (code != 201) {
                            val detail = runCatching { JSONObject(response).optString("message") }.getOrDefault("")
                            error("GitHub 返回 HTTP " + code + if (detail.isNotBlank()) "：" + detail else "")
                        }
                        JSONObject(response).optString("html_url").takeIf { it.startsWith("https://github.com/") } ?: error("GitHub 未返回有效的问题链接")
                    } finally { connection.disconnect() }
                }
                LocalLogStore.record(this@MainActivity, "diagnostic_log_upload_succeeded")
                status = "日志已上传到仓库 Issues：" + issueUrl
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "diagnostic_log_upload_failed", error.message.orEmpty())
                status = "日志上传失败：" + (error.message ?: error.javaClass.simpleName) + "。本地日志仍保留。"
            } finally { busy = false }
        }
    }
    private fun previewApkArchive(uri: Uri) {
        if (busy) return
        busy = true
        LocalLogStore.record(this, "apk_archive_validation_started")
        status = "正在校验 APK 备份包……"
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    AppArchiveEngine.preview(this@MainActivity, uri)
                }
                apkArchive = uri
                apkPreview = result
                LocalLogStore.record(this@MainActivity, "apk_archive_validation_succeeded",
                    "apps=${result.apps};apk_files=${result.apkFiles};bytes=${result.totalBytes}")
                status = "APK 备份校验通过：${result.apps} 个应用、${result.apkFiles} 个 APK、${result.totalBytes} 字节。"
            } catch (error: Exception) {
                apkArchive = null
                apkPreview = null
                LocalLogStore.record(this@MainActivity, "apk_archive_validation_failed", error.message.orEmpty())
                status = "APK 备份无效：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun previewResumableApkDirectory(uri: Uri) {
        if (busy) return
        busy = true
        status = "正在校验新版 APK 目录备份和全部文件哈希……"
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    ResumableAppArchiveEngine.preview(this@MainActivity, uri)
                }
                resumableApkDirectory = uri
                resumableApkPreview = result
                selectedDirectoryRestorePackages = result.apps.map { it.packageName }.toSet()
                LocalLogStore.record(this@MainActivity, "apk_directory_validation_succeeded",
                    "job_id=${result.jobId};apps=${result.apps.size};apk_files=${result.apkFiles};bytes=${result.totalBytes};failed=${result.failedPackages.size}")
                status = "新版目录备份校验通过：${result.apps.size} 个可恢复应用、${result.apkFiles} 个 APK、${result.failedPackages.size} 个原备份失败应用。"
            } catch (error: Exception) {
                resumableApkDirectory = null
                resumableApkPreview = null
                selectedDirectoryRestorePackages = emptySet()
                LocalLogStore.record(this@MainActivity, "apk_directory_validation_failed", error.message.orEmpty())
                status = "新版目录备份无效：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun restoreDirectoryApks() {
        val source = resumableApkDirectory ?: run { status = "请先选择并校验新版 APK 备份目录。"; return }
        val target = apkRestoreFolder ?: run { status = "请先选择 APK 恢复目标目录。"; return }
        val preview = resumableApkPreview ?: run { status = "请先校验新版 APK 备份目录。"; return }
        val selected = selectedDirectoryRestorePackages
        if (selected.isEmpty()) { status = "请至少勾选一个应用恢复。"; return }
        if (busy) return
        busy = true
        progress = 0 to selected.size
        status = "正在恢复所选应用，并逐个复核 APK 哈希……"
        LocalLogStore.record(this, "apk_directory_restore_started", "job_id=${preview.jobId};selected_apps=${selected.size}")
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    ResumableAppArchiveEngine.restore(this@MainActivity, source, target, selected) { done, total ->
                        runOnUiThread { progress = done to total }
                    }
                }
                LocalLogStore.record(this@MainActivity, "apk_directory_restore_succeeded",
                    "apps=${result.apps};apk_files=${result.apkFiles};bytes=${result.totalBytes}")
                status = "新版 APK 恢复完成：${result.apps} 个应用、${result.apkFiles} 个 APK、${result.totalBytes} 字节。文件已恢复到所选目录；安装仍需系统确认。"
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "apk_directory_restore_failed", error.message.orEmpty())
                status = "新版 APK 恢复失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun restoreApks() {
        val archive = apkArchive ?: return
        val target = apkRestoreFolder ?: run {
            status = "请先选择 APK 恢复目录。"
            return
        }
        val preview = apkPreview ?: run {
            status = "请先选择并校验有效的 APK 备份 ZIP。"
            return
        }
        if (busy) return
        busy = true
        progress = 0 to preview.apkFiles
        status = "正在恢复并重新校验 APK 文件……"
        LocalLogStore.record(this, "apk_restore_started", "apk_files=${preview.apkFiles}")
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    AppArchiveEngine.restore(this@MainActivity, archive, target) { done, total ->
                        runOnUiThread { progress = done to total }
                    }
                }
                LocalLogStore.record(this@MainActivity, "apk_restore_succeeded", "apps=${result.apps};apk_files=${result.apkFiles};bytes=${result.totalBytes}")
                status = "APK 文件恢复完成：${result.apps} 个应用、${result.apkFiles} 个 APK、${result.totalBytes} 字节。请逐个核对后通过系统安装器安装；拆分 APK 必须作为同一应用的一组安装。"
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "apk_restore_failed", error.message.orEmpty())
                status = "APK 恢复失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun installDirectoryApkApp(packageName: String) {
        val source = resumableApkDirectory ?: run {
            status = "请先选择并校验新版 APK 备份目录。"
            return
        }
        if (busy) return
        if (!packageManager.canRequestPackageInstalls()) {
            status = "需要允许本存安装未知应用；请在系统设置中授权后，再点一次安装。"
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${this@MainActivity.packageName}")))
            }.onFailure { status = "无法打开未知应用安装权限设置，请手动为本存开启允许安装未知应用。" }
            return
        }
        busy = true
        status = "正在校验并提交 $packageName 的新版 APK 安装会话……"
        LocalLogStore.record(this, "apk_directory_install_started", "package=$packageName")
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    AppInstallEngine.installDirectoryApp(this@MainActivity, source, packageName)
                }
                LocalLogStore.record(this@MainActivity, "apk_directory_install_submitted", "package=$packageName")
                status = "已将 $packageName 的 base/split APK 作为同一安装会话提交给 Android；请按系统提示确认。"
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "apk_directory_install_failed", error.message.orEmpty())
                status = "新版 APK 安装提交失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun installApkApp(packageName: String) {
        val archive = apkArchive ?: run {
            status = "请先选择并校验 APK 备份 ZIP。"
            return
        }
        if (busy) return
        if (!packageManager.canRequestPackageInstalls()) {
            status = "需要允许本存安装未知应用；请在系统设置中授权后，再点一次安装。"
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${this@MainActivity.packageName}"))
                )
            }.onFailure {
                status = "无法打开未知应用安装权限设置，请在系统设置中为本存开启允许安装未知应用。"
            }
            return
        }
        busy = true
        status = "正在校验并提交 $packageName 的整组 APK……"
        LocalLogStore.record(this, "apk_install_started", "package=$packageName")
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    AppInstallEngine.installApp(this@MainActivity, archive, packageName)
                }
                LocalLogStore.record(this@MainActivity, "apk_install_session_submitted", "package=$packageName")
                status = "已将 $packageName 的 base APK 与 split APK 作为同一安装会话提交给 Android；请按系统提示确认。"
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "apk_install_submit_failed", error.message.orEmpty())
                status = "提交安装失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun startRestore() {
        val archive = archiveToRestore ?: return
        val target = restoreDestination ?: run {
            status = "请先选择恢复目录。"
            return
        }
        if (busy) return
        busy = true
        progress = 0 to archivePreview.size
        status = "正在安全恢复；同名文件会自动改名……"
        LocalLogStore.record(this, "file_restore_started", "files=${archivePreview.size}")
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    BackupEngine.restoreArchive(this@MainActivity, archive, target) { done, total ->
                        runOnUiThread { progress = done to total }
                    }
                }
                LocalLogStore.record(this@MainActivity, "file_restore_succeeded", "files=${result.restoredFiles};bytes=${result.totalBytes};renamed=${result.renamedFiles}")
                status = "恢复完成：${result.restoredFiles} 个文件，${result.totalBytes} 字节；自动改名 ${result.renamedFiles} 个。"
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "file_restore_failed", error.message.orEmpty())
                status = "恢复失败：${error.message ?: error.javaClass.simpleName}。已尝试清理本次已创建的文件。"
            } finally {
                busy = false
            }
        }
    }

    private fun previewForRestore(uri: Uri) {
        if (busy) return
        busy = true
        status = "正在校验并读取备份目录……"
        lifecycleScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    BackupEngine.previewArchive(this@MainActivity, uri)
                }
                archiveToRestore = uri
                archivePreview = items
                status = "备份校验通过：发现 ${items.size} 个文件。选择恢复目录后即可恢复。"
            } catch (error: Exception) {
                archiveToRestore = null
                archivePreview = emptyList()
                status = "无法使用此备份：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun verifyBackup(uri: Uri) {
        if (busy) return
        busy = true
        status = "正在校验备份文件……"
        LocalLogStore.record(this, "file_archive_validation_started")
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    BackupEngine.verifyArchive(this@MainActivity, uri)
                }
                LocalLogStore.record(this@MainActivity, "file_archive_validation_finished", "valid=${result.valid};files=${result.checkedFiles};bytes=${result.totalBytes}")
                status = if (result.valid) {
                    "校验通过：${result.checkedFiles} 个文件，${result.totalBytes} 字节，SHA-256 全部匹配。"
                } else {
                    "校验未通过：${result.errors.take(3).joinToString("；")}"
                }
            } catch (error: Exception) {
                status = "校验失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun startBackup() {
        val target = destination
        val selectedSources = sources.toList()
        if (target == null) {
            status = "请先选择备份目录。"
            return
        }
        if (selectedSources.isEmpty()) {
            status = "请先选择要备份的文件。"
            return
        }
        if (busy) return

        busy = true
        progress = 0 to selectedSources.size
        status = "正在创建本地备份……"
        LocalLogStore.record(this, "file_backup_started", "selected_files=${selectedSources.size}")
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    BackupEngine.createArchive(this@MainActivity, target, selectedSources) { done, total ->
                        runOnUiThread { progress = done to total }
                    }
                }
                LocalLogStore.record(this@MainActivity, "file_backup_succeeded", "files=${result.fileCount};bytes=${result.totalBytes}")
                status = "备份完成：${result.archiveName}；${result.fileCount} 个文件，${result.totalBytes} 字节。"
            } catch (error: Exception) {
                LocalLogStore.record(this@MainActivity, "file_backup_failed", error.message.orEmpty())
                status = "备份失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }
}

@Composable
private fun HomeScreen(
    destination: Uri?,
    sourceCount: Int,
    status: String,
    busy: Boolean,
    progress: Pair<Int, Int>,
    onChooseFolder: () -> Unit,
    onChooseFiles: (Array<String>) -> Unit,
    onBackup: () -> Unit,
    onVerify: () -> Unit,
    onPreviewRestore: () -> Unit,
    onChooseRestoreFolder: () -> Unit,
    restoreDestination: Uri?,
    archivePreview: List<BackupEngine.ArchiveItem>,
    canRestore: Boolean,
    onRestore: () -> Unit,
    onExportContacts: () -> Unit,
    onImportContacts: () -> Unit,
    onLoadApps: () -> Unit,
    availableApps: List<AppBackupEngine.AppCandidate>,
    selectedAppPackages: Set<String>,
    apkSearch: String,
    onApkSearchChange: (String) -> Unit,
    onToggleApp: (String, Boolean) -> Unit,
    onSelectFilteredApps: (Set<String>) -> Unit,
    onClearSelectedApps: () -> Unit,
    onBackupApps: () -> Unit,
    apkPreview: AppArchiveEngine.Preview?,
    apkRestoreFolder: Uri?,
    onChooseApkArchive: () -> Unit,
    onChooseApkRestoreFolder: () -> Unit,
    onRestoreApks: () -> Unit,
    onInstallApkApp: (String) -> Unit,
    resumableApkPreview: ResumableAppArchiveEngine.Preview?,
    selectedDirectoryRestorePackages: Set<String>,
    onChooseResumableApkDirectory: () -> Unit,
    onToggleDirectoryRestorePackage: (String, Boolean) -> Unit,
    onRestoreDirectoryApks: () -> Unit,
    onInstallDirectoryApkApp: (String) -> Unit,
    onExportDiagnosticLogs: () -> Unit,
    onUploadDiagnosticLogs: (String) -> Unit
) {
    var githubToken by remember { mutableStateOf("") }
    var showUploadConfirm by remember { mutableStateOf(false) }
    var activeMenu by remember { mutableStateOf<String?>(null) }
    var showAllApkInstallGroups by remember(apkPreview) { mutableStateOf(false) }
    val apkGroups = remember(apkPreview) {
        apkPreview?.items?.groupBy { it.packageName }?.entries?.toList().orEmpty()
    }
    val filteredApps = remember(availableApps, apkSearch) {
        val query = apkSearch.trim().lowercase()
        if (query.isEmpty()) availableApps
        else availableApps.filter {
            it.label.lowercase().contains(query) || it.packageName.lowercase().contains(query)
        }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("本存", style = MaterialTheme.typography.headlineLarge, color = MaterialTheme.colorScheme.primary)
            Text("让重要数据，始终有备份。", style = MaterialTheme.typography.titleMedium)
            Text("LocalKeep · 本地备份与恢复", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("备份分类", style = MaterialTheme.typography.titleLarge)
                Text("选择需要管理的数据类型", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                androidx.compose.material3.FilledTonalButton(onClick = { activeMenu = "personal" }, modifier = Modifier.fillMaxWidth()) { Text("联系人 · 通话记录 · 短信     ›") }
                androidx.compose.material3.FilledTonalButton(onClick = { activeMenu = "apps" }, modifier = Modifier.fillMaxWidth()) { Text("应用安装包备份     ›") }
                androidx.compose.material3.FilledTonalButton(onClick = { activeMenu = "media" }, modifier = Modifier.fillMaxWidth()) { Text("照片 · 音频 · 视频     ›") }
            }
        }
        if (activeMenu != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { activeMenu = null }, enabled = !busy) { Text("‹ 返回") }
                Text(when (activeMenu) {
                    "personal" -> "个人数据备份"
                    "apps" -> "App 备份"
                    else -> "照片、音频、视频"
                }, style = MaterialTheme.typography.titleLarge)
            }
        }
        if (activeMenu == "personal") {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("联系人", style = MaterialTheme.typography.titleLarge)
                    Text("导出 vCard（姓名、电话、邮箱、组织和备注）；导入时按电话号码或邮箱做基础去重。联系人照片、群组、账户信息及厂商专有字段不在当前支持范围。导入功能尚待真机恢复测试。", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = onExportContacts, enabled = !busy) { Text("导出联系人 .vcf") }
                    Button(onClick = onImportContacts, enabled = !busy) { Text("导入联系人 .vcf") }
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("通话记录", style = MaterialTheme.typography.titleLarge)
                    Text("功能开发中；后续将评估权限与系统角色限制。", style = MaterialTheme.typography.bodySmall)
                    Text("尚未实现", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("短信", style = MaterialTheme.typography.titleLarge)
                    Text("功能开发中；后续将评估默认短信应用角色及 Android 系统限制。", style = MaterialTheme.typography.bodySmall)
                    Text("尚未实现", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        if (activeMenu == "apps") {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("App 安装包备份", style = MaterialTheme.typography.titleLarge)
                Text("先加载应用列表，再手动勾选需要备份的应用；只导出所选应用的 base / split APK。不会备份应用私有数据或登录状态。", style = MaterialTheme.typography.bodySmall)
                Button(onClick = onLoadApps, enabled = !busy) { Text("加载 / 刷新可备份应用") }
                if (availableApps.isNotEmpty()) {
                    Text("已发现 ${availableApps.size} 个应用，已选择 ${selectedAppPackages.size} 个。")
                    OutlinedTextField(
                        value = apkSearch,
                        onValueChange = onApkSearchChange,
                        enabled = !busy,
                        label = { Text("搜索应用名称或包名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { onSelectFilteredApps(filteredApps.map { it.packageName }.toSet()) },
                            enabled = !busy && filteredApps.isNotEmpty()
                        ) { Text("选择当前筛选全部（${filteredApps.size}）") }
                        Button(onClick = onClearSelectedApps, enabled = !busy && selectedAppPackages.isNotEmpty()) {
                            Text("清空选择")
                        }
                    }
                    filteredApps.take(100).forEach { app ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = app.packageName in selectedAppPackages,
                                onCheckedChange = { checked -> onToggleApp(app.packageName, checked) },
                                enabled = !busy
                            )
                            Column(Modifier.weight(1f)) {
                                Text(app.label, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    "${app.packageName} · ${app.versionName} · ${app.apkCount} 个 APK",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                    if (filteredApps.size > 100) {
                        Text("当前筛选结果共 ${filteredApps.size} 个，仅显示前 100 个；可继续输入名称或包名缩小范围。", style = MaterialTheme.typography.bodySmall)
                    }
                    Button(
                        onClick = onBackupApps,
                        enabled = !busy && selectedAppPackages.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("备份所选应用到目录（${selectedAppPackages.size}）") }
                } else {
                    Text("尚未加载应用列表；不会默认选择或备份全部应用。", style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = onChooseApkArchive, enabled = !busy) { Text("选择旧版 APK ZIP 并校验") }
                Button(onClick = onChooseResumableApkDirectory, enabled = !busy) {
                    Text("选择新版可续传 APK 目录备份")
                }
                Text("选择时请进入 LocalKeep-APK-任务编号 文件夹并确认使用该文件夹（不是它的上一级目录）。", style = MaterialTheme.typography.bodySmall)
                if (resumableApkPreview != null) {
                    Text("新版目录校验通过：任务 ${resumableApkPreview.jobId}；${resumableApkPreview.apps.size} 个可恢复应用、${resumableApkPreview.apkFiles} 个 APK、${resumableApkPreview.totalBytes} 字节。")
                    if (resumableApkPreview.failedPackages.isNotEmpty()) {
                        Text("原备份失败的应用：${resumableApkPreview.failedPackages.joinToString()}", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("选择要恢复的应用（默认全选可恢复项）", style = MaterialTheme.typography.titleSmall)
                    resumableApkPreview.apps.forEach { app ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Checkbox(
                                checked = app.packageName in selectedDirectoryRestorePackages,
                                onCheckedChange = { onToggleDirectoryRestorePackage(app.packageName, it) },
                                enabled = !busy
                            )
                            Column(Modifier.weight(1f)) {
                                Text(app.packageName)
                                Text("版本 ${app.versionName} · ${app.artifacts.size} 个 APK", style = MaterialTheme.typography.bodySmall)
                            }
                            Button(onClick = { onInstallDirectoryApkApp(app.packageName) }, enabled = !busy) {
                                Text("安装")
                            }
                        }
                    }
                    Text("已选 ${selectedDirectoryRestorePackages.size} / ${resumableApkPreview.apps.size} 个应用")
                    Button(onClick = onRestoreDirectoryApks, enabled = !busy && selectedDirectoryRestorePackages.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                        Text("恢复所选新版 APK（不自动安装）")
                    }
                }
                if (apkPreview != null) {
                    Text("校验通过：${apkPreview.apps} 个应用，${apkPreview.apkFiles} 个 APK，${apkPreview.totalBytes} 字节。")
                    apkPreview.items.take(6).forEach { item ->
                        Text("${item.appLabel} · ${item.packageName} · ${item.fileName}", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("按应用整组安装（需要系统确认）", style = MaterialTheme.typography.titleSmall)
                    apkGroups.take(if (showAllApkInstallGroups) apkGroups.size else 20).forEach { (packageName, appItems) ->
                        val label = appItems.firstOrNull()?.appLabel ?: packageName
                        Button(
                            onClick = { onInstallApkApp(packageName) },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("安装 $label（${appItems.size} 个 APK）")
                        }
                    }
                    if (apkGroups.size > 20) {
                        Button(
                            onClick = { showAllApkInstallGroups = !showAllApkInstallGroups },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (showAllApkInstallGroups) "收起应用列表" else "展开全部应用（共 ${apkGroups.size} 个）")
                        }
                    }
                    if (apkPreview.items.size > 6) Text("还有 ${apkPreview.items.size - 6} 个 APK 文件……", style = MaterialTheme.typography.bodySmall)
                    Text(apkRestoreFolder?.lastPathSegment ?: "尚未选择 APK 恢复目录")
                    Button(onClick = onChooseApkRestoreFolder, enabled = !busy) { Text("选择 APK 恢复目录") }
                    Button(onClick = onRestoreApks, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("恢复 APK 文件（不自动安装）")
                    }
                }
                Text("APK 总大小不再设置 8 GB 固定上限；仍受手机剩余空间、文件系统和系统可用资源限制。", style = MaterialTheme.typography.bodySmall)
            }
        }

        }

        if (activeMenu == "media") {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("媒体与文件选择", style = MaterialTheme.typography.titleLarge)
                    Text("分别选择照片、音频、视频或其他文件。", style = MaterialTheme.typography.bodySmall)
                    Text("已选择 ${sourceCount} 个项目")
                    Button(onClick = { onChooseFiles(arrayOf("image/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("选择照片") }
                    Button(onClick = { onChooseFiles(arrayOf("audio/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("选择音频") }
                    Button(onClick = { onChooseFiles(arrayOf("video/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("选择视频") }
                    Button(onClick = { onChooseFiles(arrayOf("*/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("选择其他文件") }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("备份位置", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(8.dp))
                Text(destination?.lastPathSegment ?: "尚未选择备份目录")
                Button(onClick = onChooseFolder, enabled = !busy) {
                    Text("选择本地目录 / SD 卡 / USB OTG")
                }
            }
        }

        if (activeMenu == "media") {
        Button(
            onClick = onBackup,
            enabled = !busy && destination != null && sourceCount > 0,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (busy) "正在备份……" else "开始本地备份")
        }
        Button(onClick = onVerify, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("选择备份 ZIP 并校验完整性") }

        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("备份恢复", style = MaterialTheme.typography.titleLarge)
                Button(onClick = onPreviewRestore, enabled = !busy) {
                    Text("选择 ZIP 并预览恢复内容")
                }
                Text("已预览 ${archivePreview.size} 个文件")
                archivePreview.take(8).forEach { item ->
                    Text("• ${item.fileName}（${item.size} 字节）", style = MaterialTheme.typography.bodySmall)
                }
                if (archivePreview.size > 8) {
                    Text("还有 ${archivePreview.size - 8} 个文件……", style = MaterialTheme.typography.bodySmall)
                }
                Text(restoreDestination?.lastPathSegment ?: "尚未选择恢复目录")
                Button(onClick = onChooseRestoreFolder, enabled = !busy) { Text("选择恢复目录") }
                Button(onClick = onRestore, enabled = !busy && canRestore, modifier = Modifier.fillMaxWidth()) {
                    Text("开始安全恢复（不覆盖已有文件）")
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("诊断与反馈", style = MaterialTheme.typography.titleLarge)
                Text("日志仅记录本存自身的操作事件，不读取系统 logcat，也不会上传备份文件或个人数据。设备型号、应用包名和错误摘要可能出现在日志中。", style = MaterialTheme.typography.bodySmall)
                Button(onClick = onExportDiagnosticLogs, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("导出日志到本机") }
                androidx.compose.material3.OutlinedTextField(
                    value = githubToken,
                    onValueChange = { githubToken = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                    singleLine = true,
                    label = { Text("GitHub Fine-grained token") },
                    supportingText = { Text("仅需对 LocalKeep 仓库授予 Issues: Read and write；令牌不会保存到本机。") },
                    visualTransformation = PasswordVisualTransformation()
                )
                androidx.compose.material3.FilledTonalButton(
                    onClick = { showUploadConfirm = true },
                    enabled = !busy && githubToken.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("上传诊断日志到 GitHub") }
            }
        }
        if (showUploadConfirm) {
            AlertDialog(
                onDismissRequest = { showUploadConfirm = false },
                title = { Text("确认上传诊断日志？") },
                text = { Text("日志将作为公开 Issue 上传到 geng20150302/LocalKeep。不会上传备份文件、联系人或短信内容，但日志可能包含设备型号、应用包名和错误摘要。") },
                confirmButton = {
                    TextButton(onClick = {
                        showUploadConfirm = false
                        val token = githubToken
                        githubToken = ""
                        onUploadDiagnosticLogs(token)
                    }) { Text("确认上传") }
                },
                dismissButton = { TextButton(onClick = { showUploadConfirm = false }) { Text("取消") } }
            )
        }
        if (busy) Text("处理进度：${progress.first} / ${progress.second}")
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Text(
            "当前已提供联系人 vCard、所选应用 APK、媒体及普通文件备份入口；通话记录和短信仍在开发中。所有恢复功能均需逐项真机验证。",
            style = MaterialTheme.typography.bodySmall
        )
    }
}
