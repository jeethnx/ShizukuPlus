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
 * Background periodic Autonomous Self-Healing & Maintenance worker.
 * Audits all 12 ShizukuXtra module domains + own-app logs & crash stability,
 * and deterministically repairs drifted rules, terminal shims, stale feeds, or runtime faults.
 */
class HealthCheckWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            if (ShizukuSettings.isEmergencyKillSwitchActive() || !ShizukuSettings.getAutoHealEnabled()) {
                return Result.success()
            }

            if (ShizukuShell.isAvailable() && ShizukuSettings.getAutoMaxPrivilegesOnConnect()) {
                val priv = PrivilegeEscalator.inspectPrivilegeLevel(applicationContext)
                if (!priv.isMaxedOut) {
                    PrivilegeEscalator.maxOutPrivileges(applicationContext)
                }
            }

            val (audit, report) = AppGuardianEngine.runSmartAutoFix(applicationContext)
            val fixed = audit.appliedOutcomes.count { it.success }
            Log.i(TAG, "Background self-healing done: score=${report.overallScore}%, grade=${audit.grade}, fixed=$fixed")
            DiagnosticsLogStore.record(
                TAG,
                "Periodic self-heal (${audit.grade.label}): ${report.overallScore}% (${report.healthyCount}/${report.totalChecks} OK, $fixed fixed)"
            )
            Result.success()
        } catch (t: Throwable) {
            CrashWatchdog.recordHandledFault(applicationContext, "HealthCheckWorker", t)
            Log.w(TAG, "Background health check failed", t)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "HealthCheckWorker"
        const val UNIQUE_PERIODIC_NAME = "shizuku_xtra_self_heal_periodic"
        private const val LEGACY_PERIODIC_NAME = "shizuku_plus_self_heal_periodic"
        private const val UNIQUE_ONETIME_NAME = "shizuku_xtra_self_heal_now"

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
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(LEGACY_PERIODIC_NAME)
            val intervalMin = ShizukuSettings.getAutoHealIntervalMin().toLong().coerceAtLeast(15L)
            val request = PeriodicWorkRequestBuilder<HealthCheckWorker>(intervalMin, TimeUnit.MINUTES)
                .build()
            wm.enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
            Log.i(TAG, "Scheduled periodic self-healing every ${intervalMin}m")
        }

        @JvmStatic
        fun cancel(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(LEGACY_PERIODIC_NAME)
            wm.cancelUniqueWork(UNIQUE_PERIODIC_NAME)
            Log.i(TAG, "Cancelled periodic self-healing")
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
