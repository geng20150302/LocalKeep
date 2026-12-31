package app.localkeep

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Runs APK export independently of MainActivity's lifecycle.
 * The selected SAF destination is persisted before this worker is enqueued.
 */
class AppBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val destination = inputData.getString(KEY_DESTINATION)?.let(Uri::parse)
            ?: return Result.failure(workDataOf(KEY_ERROR to "缺少备份目标位置"))
        val packages = inputData.getStringArray(KEY_PACKAGES)?.toSet().orEmpty()
        val jobId = inputData.getString(KEY_JOB_ID)
        if (packages.isEmpty()) return Result.failure(workDataOf(KEY_ERROR to "没有选择应用"))

        createNotificationChannel()
        setForeground(createForegroundInfo(0, packages.size, "准备读取 APK"))

        return withContext(Dispatchers.IO) {
            try {
                LocalLogStore.record(applicationContext, "apk_export_worker_started",
                    "selected_apps=${packages.size}")
                var failedApps = 0
                var lastReportedBytes = 0L
                var lastReportedCompleted = -1
                val result = if (!jobId.isNullOrBlank()) {
                    ResumableAppBackupEngine.export(applicationContext, destination, jobId, packages) { progress ->
                        if (isStopped) throw CancellationException("WorkManager stopped the APK backup")
                        val appBoundaryReached = progress.completedApps != lastReportedCompleted
                        val byteThresholdReached = progress.bytesProcessed - lastReportedBytes >= PROGRESS_UPDATE_BYTES
                        if (appBoundaryReached || byteThresholdReached) {
                            setProgressAsync(workDataOf(
                                KEY_DONE to progress.completedApps,
                                KEY_TOTAL to progress.totalApps,
                                KEY_BYTES to progress.bytesProcessed,
                                KEY_PACKAGE to progress.packageName
                            ))
                            notificationManager().notify(NOTIFICATION_ID,
                                buildNotification(progress.completedApps, progress.totalApps, progress.bytesProcessed,
                                    "正在备份 ${progress.packageName}"))
                            lastReportedBytes = progress.bytesProcessed
                            lastReportedCompleted = progress.completedApps
                        }
                    }.let { resumable ->
                        failedApps = resumable.failedApps
                        AppBackupEngine.Result(resumable.completedApps, resumable.apkFiles, resumable.bytes)
                    }
                } else AppBackupEngine.exportApks(
                    applicationContext, destination, packages
                ) { done, total, packageName, bytes ->
                    setProgressAsync(
                        workDataOf(
                            KEY_DONE to done,
                            KEY_TOTAL to total,
                            KEY_BYTES to bytes,
                            KEY_PACKAGE to packageName
                        )
                    )
                    notificationManager().notify(
                        NOTIFICATION_ID,
                        buildNotification(done, total, bytes, "正在备份 $packageName")
                    )
                    LocalLogStore.record(
                        applicationContext,
                        "apk_export_progress",
                        "apps_completed=$done/$total;current_package=$packageName;source_bytes_processed=$bytes"
                    )
                }
                LocalLogStore.record(
                    applicationContext,
                    "apk_export_succeeded",
                    "apps=${result.appCount};apk_files=${result.apkCount};bytes=${result.totalBytes}"
                )
                notificationManager().notify(
                    NOTIFICATION_ID,
                    buildNotification(result.appCount, result.appCount, result.totalBytes, "APK 备份完成")
                        .apply { flags = flags or Notification.FLAG_AUTO_CANCEL }
                )
                Result.success(
                    workDataOf(
                        KEY_RESULT_APPS to result.appCount,
                        KEY_RESULT_APKS to result.apkCount,
                        KEY_RESULT_BYTES to result.totalBytes,
                        KEY_RESULT_FAILED to failedApps
                    )
                )
            } catch (cancelled: CancellationException) {
                LocalLogStore.record(applicationContext, "apk_export_cancelled", "job_id=${jobId ?: "legacy"}")
                throw cancelled
            } catch (error: Exception) {
                LocalLogStore.record(
                    applicationContext, "apk_export_failed",
                    error.message ?: error.javaClass.simpleName
                )
                notificationManager().notify(
                    NOTIFICATION_ID,
                    buildNotification(0, packages.size, 0L, "APK 备份失败：${error.message ?: "未知错误"}")
                        .apply { flags = flags or Notification.FLAG_AUTO_CANCEL }
                )
                Result.failure(workDataOf(KEY_ERROR to (error.message ?: error.javaClass.simpleName)))
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        createNotificationChannel()
        return createForegroundInfo(0, 0, "准备备份 APK")
    }

    private fun createForegroundInfo(done: Int, total: Int, text: String): ForegroundInfo {
        val notification = buildNotification(done, total, 0L, text)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(done: Int, total: Int, bytes: Long, text: String): Notification {
        val openApp = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("本存 · App 备份")
            .setContentText("$text · 已处理 ${bytes / (1024L * 1024L)} MB")
            .setContentIntent(openApp)
            .setOngoing(done < total || total == 0)
            .setOnlyAlertOnce(true)
        if (total > 0) builder.setProgress(100, (done * 100 / total).coerceIn(0, 100), false)
        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "APK 备份进度", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "显示本存 App 安装包备份任务进度" }
            notificationManager().createNotificationChannel(channel)
        }
    }

    private fun notificationManager(): NotificationManager =
        applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        const val UNIQUE_WORK_NAME = "localkeep-apk-backup"
        const val WORK_TAG = "localkeep-apk-backup"
        const val KEY_DESTINATION = "destination_uri"
        const val KEY_PACKAGES = "selected_packages"
        const val KEY_JOB_ID = "job_id"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_BYTES = "source_bytes_processed"
        const val KEY_PACKAGE = "current_package"
        const val KEY_RESULT_APPS = "result_apps"
        const val KEY_RESULT_APKS = "result_apks"
        const val KEY_RESULT_BYTES = "result_bytes"
        const val KEY_RESULT_FAILED = "result_failed_apps"
        private const val PROGRESS_UPDATE_BYTES = 64L * 1024L * 1024L
        const val KEY_ERROR = "error"
        private const val CHANNEL_ID = "localkeep_apk_backup"
        private const val NOTIFICATION_ID = 4201
    }
}
