package moe.shizuku.manager.health

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.tools.PrivilegeEscalator
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import java.util.concurrent.TimeUnit

/**
 * Background periodic Self-Healing Health Check worker.
 * Runs silently in the background, verifies all 8 Shizuku+ modules + app stability,
 * and auto-fixes any drifted rules, stale threat feeds, missing privileges, or bloated caches.
 */
class HealthCheckWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            if (!ShizukuSettings.getAutoHealEnabled()) {
                return Result.success()
            }

            if (ShizukuShell.isAvailable() && ShizukuSettings.getAutoMaxPrivilegesOnConnect()) {
                val priv = PrivilegeEscalator.inspectPrivilegeLevel(applicationContext)
                if (!priv.isMaxedOut) {
                    PrivilegeEscalator.maxOutPrivileges(applicationContext)
                }
            }

            val (fixed, report) = HealthMonitorEngine.autoFixAllIssues(applicationContext)
            Log.i(TAG, "Background health check done: score=${report.overallScore}%, fixed=$fixed")
            DiagnosticsLogStore.record(TAG, "Periodic self-heal: ${report.overallScore}% (${report.healthyCount}/${report.totalChecks} OK, $fixed fixed)")
            Result.success()
        } catch (t: Throwable) {
            Log.w(TAG, "Background health check failed", t)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "HealthCheckWorker"
        private const val UNIQUE_PERIODIC_NAME = "shizuku_plus_self_heal_periodic"
        private const val UNIQUE_ONETIME_NAME = "shizuku_plus_self_heal_now"

        @JvmStatic
        fun syncSchedule(context: Context) {
            if (ShizukuSettings.getAutoHealEnabled()) {
                schedule(context)
            } else {
                cancel(context)
            }
        }

        @JvmStatic
        fun schedule(context: Context) {
            val intervalMin = ShizukuSettings.getAutoHealIntervalMin().toLong().coerceAtLeast(15L)
            val request = PeriodicWorkRequestBuilder<HealthCheckWorker>(intervalMin, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
            Log.i(TAG, "Scheduled periodic self-heal every ${intervalMin}m")
        }

        @JvmStatic
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_PERIODIC_NAME)
            Log.i(TAG, "Cancelled periodic self-heal")
        }

        @JvmStatic
        fun runNow(context: Context) {
            val req = OneTimeWorkRequestBuilder<HealthCheckWorker>().build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_ONETIME_NAME,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}
