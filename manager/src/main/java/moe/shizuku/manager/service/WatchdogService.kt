package moe.shizuku.manager.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import moe.shizuku.manager.MainActivity
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.health.HealthMonitorActivity
import moe.shizuku.manager.receiver.ManualStartReceiver
import moe.shizuku.manager.receiver.ShizukuReceiverStarter
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.SettingsPage
import moe.shizuku.manager.utils.ShizukuStateMachine
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

class WatchdogService : Service() {

    private val restartTimestamps = ArrayDeque<Long>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingNotifyCheck: Runnable? = null

    @Volatile
    private var lastCrashNotifMs = 0L

    private val stateListener: (ShizukuStateMachine.State) -> Unit = { state ->
        when (state) {
            ShizukuStateMachine.State.CRASHED -> handleUnexpectedStop()
            ShizukuStateMachine.State.RUNNING -> {
                pendingNotifyCheck?.let { mainHandler.removeCallbacks(it) }
                pendingNotifyCheck = null
                runCatching {
                    (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                        ?.cancel(NOTIFICATION_ID_CRASH)
                }
            }
            else -> Unit
        }
    }

    private fun handleUnexpectedStop() {
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            DiagnosticsLogStore.record("Watchdog", "Ignored stop while Kill Switch is active")
            stopSelf()
            return
        }
        val now = System.currentTimeMillis()
        val windowMs = 5 * 60 * 1000L
        while (true) {
            val oldest = restartTimestamps.peekFirst() ?: break
            if (now - oldest > windowMs) {
                restartTimestamps.removeFirst()
            } else {
                break
            }
        }
        val maxRestarts = ShizukuSettings.getWatchdogMaxRestarts()
        if (maxRestarts > 0 && restartTimestamps.size >= maxRestarts) {
            DiagnosticsLogStore.record("Watchdog", "Restart limit reached ($maxRestarts in 5 min); pausing auto-restart")
            Log.w(TAG, "Watchdog restart limit reached ($maxRestarts in 5 min)")
            if (ShizukuSettings.getWatchdogCrashNotifications()) {
                showCrashNotification(force = true)
            }
            return
        }
        restartTimestamps.addLast(now)
        DiagnosticsLogStore.record("Watchdog", "Service stopped unexpectedly; restarting (${restartTimestamps.size})")
        ShizukuReceiverStarter.start(applicationContext)

        // Wait briefly for auto-recovery before alerting the user so transient Wireless ADB drops heal silently
        pendingNotifyCheck?.let { mainHandler.removeCallbacks(it) }
        val check = Runnable {
            pendingNotifyCheck = null
            if (!ShizukuStateMachine.isRunning() &&
                !ShizukuSettings.isEmergencyKillSwitchActive() &&
                ShizukuSettings.getWatchdogCrashNotifications()
            ) {
                showCrashNotification(force = false)
            }
        }
        pendingNotifyCheck = check
        mainHandler.postDelayed(check, 2_800L)
    }

    override fun onCreate() {
        super.onCreate()
        isRunning.set(true)
        ShizukuStateMachine.addListener(stateListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "ACTION_STOP_SERVICE") {
            ShizukuSettings.setWatchdog(applicationContext, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (ShizukuSettings.isEmergencyKillSwitchActive()) {
            DiagnosticsLogStore.record("Watchdog", "Blocked Watchdog start while Kill Switch is active")
            stopSelf()
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID_WATCHDOG,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(
                NOTIFICATION_ID_WATCHDOG,
                buildNotification()
            )
        }
        return START_STICKY
    }

    override fun onDestroy() {
        pendingNotifyCheck?.let { mainHandler.removeCallbacks(it) }
        pendingNotifyCheck = null
        ShizukuStateMachine.removeListener(stateListener)
        isRunning.set(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val channelId = "shizuku_watchdog"
        val channelName = "Watchdog"

        val channel = NotificationChannel(
            channelId,
            channelName,
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        val launchPendingIntent = PendingIntent.getActivity(
            this, 10, launchIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, WatchdogService::class.java).apply {
            action = "ACTION_STOP_SERVICE"
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 11, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.watchdog_running))
            .setSmallIcon(R.drawable.ic_system_icon)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(launchPendingIntent)
            .addAction(
                R.drawable.ic_close_24,
                getString(R.string.watchdog_turn_off),
                stopPendingIntent
            )
            .setOngoing(true)
            .build()
    }

    private fun showCrashNotification(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastCrashNotifMs < CRASH_NOTIF_COOLDOWN_MS) {
            return
        }
        lastCrashNotifMs = now

        val channelId = CRASH_CHANNEL_ID
        val channelName = "Crash Reports"

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            channelId,
            channelName,
            NotificationManager.IMPORTANCE_DEFAULT
        )
        nm.createNotificationChannel(channel)

        val inspectIntent = Intent(this, HealthMonitorActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val inspectPendingIntent = PendingIntent.getActivity(
            this, 100, inspectIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val disableIntent = SettingsPage.Notifications.NotificationChannel.buildIntent(applicationContext)
        val disablePendingIntent = PendingIntent.getActivity(
            this, 101, disableIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val restartIntent = Intent(this, ManualStartReceiver::class.java).apply {
            action = "${packageName}.START"
        }
        val restartPendingIntent = PendingIntent.getBroadcast(
            this, 102, restartIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.watchdog_shizuku_crashed_title))
            .setContentText(getString(R.string.watchdog_shizuku_crashed_text))
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentIntent(inspectPendingIntent)
            .setAutoCancel(true)
            .addAction(0, "Restart", restartPendingIntent)
            .addAction(0, getString(R.string.watchdog_shizuku_crashed_action_turn_off_alerts), disablePendingIntent)
            .build()

        nm.notify(NOTIFICATION_ID_CRASH, notification)
    }

    companion object {
        private const val TAG = "ShizukuWatchdog"
        private const val NOTIFICATION_ID_WATCHDOG = 1001
        private const val NOTIFICATION_ID_CRASH = 1002
        private const val CRASH_NOTIF_COOLDOWN_MS = 3 * 60 * 1000L
        const val CRASH_CHANNEL_ID = "crash_reports"

        private val isRunning = AtomicBoolean(false)

        @JvmStatic
        fun start(context: Context) {
            if (ShizukuSettings.isEmergencyKillSwitchActive()) {
                Log.i(TAG, "Watchdog start skipped: Emergency Kill Switch is active")
                return
            }
            try {
                context.startForegroundService(Intent(context, WatchdogService::class.java))
            } catch (e: Exception) {
                Log.e("ShizukuApplication", "Failed to start WatchdogService: ${e.message}")
            }
        }

        @JvmStatic
        fun stop(context: Context) {
            context.stopService(Intent(context, WatchdogService::class.java))
        }

        @JvmStatic
        fun isRunning(): Boolean = isRunning.get()
    }
}