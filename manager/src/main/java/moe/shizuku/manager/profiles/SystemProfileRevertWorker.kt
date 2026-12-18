package moe.shizuku.manager.profiles

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import java.util.concurrent.TimeUnit

/**
 * WorkManager job that automatically reverts a timed System Profile back to Stock Default
 * when the user's chosen duration expires.
 */
class SystemProfileRevertWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            return Result.success()
        }
        val deadline = SystemProfilesEngine.getAutoRevertDeadlineMs()
        if (deadline <= 0L) return Result.success()
        if (System.currentTimeMillis() + 5_000L < deadline) {
            return Result.success()
        }
        if (ShizukuShell.isAvailable() && SystemProfilesEngine.getActiveProfile() != SystemProfilesEngine.ProfileId.STOCK) {
            SystemProfilesEngine.revertToBaseline(applicationContext)
            DiagnosticsLogStore.record("SystemProfiles", "Auto-reverted timed profile back to Stock Default")
        }
        SystemProfilesEngine.clearAutoRevertDeadlineOnly()
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "shizuku_system_profile_auto_revert"

        fun schedule(context: Context, delayMinutes: Long) {
            val req = OneTimeWorkRequestBuilder<SystemProfileRevertWorker>()
                .setInitialDelay(delayMinutes.coerceAtLeast(1L), TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        }

        fun cancel(context: Context) {
            runCatching {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
            }
        }
    }
}
