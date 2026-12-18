package moe.shizuku.manager.notifications

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * WorkManager worker that posts a user-crafted or rewritten notification after a scheduled delay.
 */
class ScheduledNotificationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val title = inputData.getString(KEY_TITLE).orEmpty().ifBlank { "ShizukuXtra Notification" }
        val text = inputData.getString(KEY_TEXT).orEmpty()
        val bigText = inputData.getString(KEY_BIG_TEXT).orEmpty()
        val subText = inputData.getString(KEY_SUB_TEXT).orEmpty()
        val tag = inputData.getString(KEY_TAG).orEmpty().ifBlank { "shizuku_custom" }
        val mode = inputData.getString(KEY_MODE).orEmpty().ifBlank { "native" }
        val importance = inputData.getString(KEY_IMPORTANCE).orEmpty().ifBlank { "high" }
        val ongoing = inputData.getBoolean(KEY_ONGOING, false)
        val silent = inputData.getBoolean(KEY_SILENT, false)
        val progress = inputData.getInt(KEY_PROGRESS, -1)

        val spec = CustomNotificationSpec(
            title = title,
            text = text,
            bigText = bigText,
            subText = subText,
            tag = tag,
            deliveryMode = if (mode == "shell") NotificationDeliveryMode.SHELL_CMD else NotificationDeliveryMode.NATIVE_SHIZUKU,
            importance = importance,
            ongoing = ongoing,
            silent = silent,
            progressPercent = progress
        )
        return runCatching {
            NotificationControlEngine.postCustomNotification(applicationContext, spec)
            Result.success()
        }.getOrElse { t ->
            moe.shizuku.manager.health.CrashWatchdog.recordHandledFault(
                applicationContext,
                "ScheduledNotificationWorker",
                t
            )
            Result.failure()
        }
    }

    companion object {
        private const val KEY_TITLE = "title"
        private const val KEY_TEXT = "text"
        private const val KEY_BIG_TEXT = "big_text"
        private const val KEY_SUB_TEXT = "sub_text"
        private const val KEY_TAG = "tag"
        private const val KEY_MODE = "mode"
        private const val KEY_IMPORTANCE = "importance"
        private const val KEY_ONGOING = "ongoing"
        private const val KEY_SILENT = "silent"
        private const val KEY_PROGRESS = "progress"

        fun schedule(context: Context, spec: CustomNotificationSpec, delaySeconds: Long) {
            val data = Data.Builder()
                .putString(KEY_TITLE, spec.title)
                .putString(KEY_TEXT, spec.text)
                .putString(KEY_BIG_TEXT, spec.bigText)
                .putString(KEY_SUB_TEXT, spec.subText)
                .putString(KEY_TAG, spec.tag)
                .putString(KEY_MODE, if (spec.deliveryMode == NotificationDeliveryMode.SHELL_CMD) "shell" else "native")
                .putString(KEY_IMPORTANCE, spec.importance)
                .putBoolean(KEY_ONGOING, spec.ongoing)
                .putBoolean(KEY_SILENT, spec.silent)
                .putInt(KEY_PROGRESS, spec.progressPercent)
                .build()

            val req = OneTimeWorkRequestBuilder<ScheduledNotificationWorker>()
                .setInitialDelay(delaySeconds.coerceAtLeast(1L), TimeUnit.SECONDS)
                .setInputData(data)
                .addTag("shizuku_scheduled_notif")
                .build()
            WorkManager.getInstance(context.applicationContext).enqueue(req)
        }
    }
}
