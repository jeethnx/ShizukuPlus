package moe.shizuku.manager.automation

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import java.util.concurrent.TimeUnit

/**
 * Periodic WorkManager scheduler that runs any enabled Shizuku Xtra Script Automations
 * configured with Periodic (1h / 6h / 24h) triggers when Shizuku is active.
 */
class AutomationWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            if (ShizukuSettings.isEmergencyKillSwitchActive()) {
                return Result.success()
            }
            val count = AutomationEngine.runDuePeriodicAutomations(applicationContext)
            Log.i(TAG, "Periodic automation tick complete ($count scripts executed)")
            if (count > 0 && ShizukuSettings.getAutomationNotifications()) {
                postAutomationNotification(applicationContext, count)
            }
            Result.success()
        } catch (t: Throwable) {
            Log.w(TAG, "Periodic automation worker error", t)
            Result.retry()
        }
    }

    private fun postAutomationNotification(context: Context, count: Int) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Script Automation",
                    NotificationManager.IMPORTANCE_LOW
                )
                nm.createNotificationChannel(channel)
            }
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_automation_24)
                .setContentTitle("Script Automation Completed")
                .setContentText("Executed $count scheduled Shizuku Xtra automation rule(s)")
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, notif)
        }
    }

    companion object {
        private const val TAG = "AutomationWorker"
        private const val UNIQUE_NAME = "shizuku_xtra_script_automation_periodic"
        private const val LEGACY_UNIQUE_NAME = "shizuku_plus_script_automation_periodic"
        private const val CHANNEL_ID = "shizuku_xtra_automation"
        private const val NOTIF_ID = 4208

        @JvmStatic
        fun syncSchedule(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(LEGACY_UNIQUE_NAME)
            val hasPeriodic = AutomationEngine.getRules(context).any {
                it.enabled && it.trigger.intervalMs > 0L
            }
            if (hasPeriodic) {
                val req = PeriodicWorkRequestBuilder<AutomationWorker>(1, TimeUnit.HOURS).build()
                wm.enqueueUniquePeriodicWork(
                    UNIQUE_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    req
                )
            } else {
                wm.cancelUniqueWork(UNIQUE_NAME)
            }
        }
    }
}
