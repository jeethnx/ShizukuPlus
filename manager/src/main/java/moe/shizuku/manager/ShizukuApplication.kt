package moe.shizuku.manager

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import moe.shizuku.manager.automation.AutomationEngine
import moe.shizuku.manager.automation.AutomationWorker
import moe.shizuku.manager.firewall.FirewallManager
import moe.shizuku.manager.freezer.AppFreezerManager
import moe.shizuku.manager.health.HealthCheckWorker
import moe.shizuku.manager.ktx.logd
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.tools.PrivilegeEscalator
import moe.shizuku.manager.utils.ShizukuStateMachine
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.core.util.BuildUtils.atLeast30
import rikka.material.app.LocaleDelegate
import java.util.concurrent.atomic.AtomicBoolean

class ShizukuApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val postConnectRunning = AtomicBoolean(false)

    companion object {

        init {
            logd("ShizukuApplication", "init")

            Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_REDIRECT_STDERR))
            if (Build.VERSION.SDK_INT >= 28) {
                HiddenApiBypass.setHiddenApiExemptions("")
            }
            if (atLeast30) {
                System.loadLibrary("adb")
            }
        }

        lateinit var application: ShizukuApplication
            private set

        lateinit var appContext: Context
            private set

    }

    private fun init(context: Context) {
        ShizukuSettings.initialize(context)
        LocaleDelegate.defaultLocale = ShizukuSettings.getLocale()
        AppCompatDelegate.setDefaultNightMode(ShizukuSettings.getNightMode())

        if (ShizukuSettings.getWatchdog()) WatchdogService.start(context)
        runCatching { HealthCheckWorker.syncSchedule(context) }
        runCatching { AutomationWorker.syncSchedule(context) }
        moe.shizuku.manager.authority.AuthorityEngine.markBootScanPending()
        appScope.launch {
            runCatching { moe.shizuku.manager.authority.AuthorityEngine.runBootPreScanIfEnabled(appContext) }
        }

        val pkgFilter = IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") }
        val pkgReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val pkg = intent?.data?.schemeSpecificPart ?: return
                val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                if (!replacing && ShizukuSettings.getFirewallAutoBlockNewApps()) {
                    appScope.launch {
                        try {
                            FirewallManager.onPackageInstalled(appContext, pkg)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(pkgReceiver, pkgFilter, RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(pkgReceiver, pkgFilter)
            }
        }

        ShizukuStateMachine.addListener { state ->
            if (state == ShizukuStateMachine.State.RUNNING && postConnectRunning.compareAndSet(false, true)) {
                appScope.launch {
                    try {
                        if (ShizukuSettings.getAutoMaxPrivilegesOnConnect()) {
                            val current = PrivilegeEscalator.inspectPrivilegeLevel(appContext)
                            if (!current.isMaxedOut) {
                                PrivilegeEscalator.maxOutPrivileges(appContext)
                            }
                        }
                        if (ShizukuSettings.getShizukuPriorityBoost()) {
                            PrivilegeEscalator.optimizeShizukuSystemPriority(appContext)
                        }
                        if (FirewallManager.isMasterEnabled()) {
                            FirewallManager.reapplySavedRules(appContext)
                        }
                        if (ShizukuSettings.getAutoHibernateOnConnect()) {
                            AppFreezerManager.hibernateManagedApps(appContext)
                        }
                        if (ShizukuSettings.getAutoHardenPrivacyOnConnect()) {
                            moe.shizuku.manager.antifeatures.AntiFeaturesEngine.hardenAllPrivacy(appContext)
                        }
                        if (ShizukuSettings.getAutoTrimRamOnConnect()) {
                            moe.shizuku.manager.utils.ShizukuShell.exec("pm trim-caches 4G 2>/dev/null; am send-trim-memory --user 0 RUNNING_LOW 2>/dev/null", timeoutMs = 15_000L)
                        }
                        if (ShizukuSettings.getRunConnectAutomations()) {
                            AutomationEngine.runOnConnectAutomations(appContext)
                        }
                        runCatching { moe.shizuku.manager.authority.AuthorityEngine.assessAuthority(appContext) }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.w("ShizukuApplication", "Post-connect self-heal skipped: ${t.message}")
                    } finally {
                        postConnectRunning.set(false)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        application = this
        appContext = applicationContext
        init(this)
    }

}
