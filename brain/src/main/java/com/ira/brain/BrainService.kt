package com.ira.brain

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.chaquo.python.PyException
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Python, started once per process. */
object BrainPython {
    fun module(context: Context) = run {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        Python.getInstance().getModule("ira_os.android")
    }
}

/**
 * Runs the IRA-OS brain in this app's process, as a foreground service with a small notification.
 * It listens only on the phone's Tailscale address, waits while Tailscale is off, and restarts
 * the brain if it stops unexpectedly.
 */
class BrainService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    @Volatile private var stopping = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "IRA brain", NotificationManager.IMPORTANCE_LOW))
        val notification = notification("Starting the brain")
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION_ID, notification)
        // Keep the CPU awake so the brain answers while the screen is off.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IRA:brain").apply { acquire() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val settings = BrainSettings(this)
        if (!settings.isConfigured) {
            BrainState.set(BrainStatus.Failed("Set the admin token first."))
            stopSelf()
            return START_NOT_STICKY
        }
        if (loop?.isActive != true) loop = scope.launch { runBrain(settings) }
        return START_STICKY
    }

    private suspend fun runBrain(settings: BrainSettings) {
        val python = BrainPython.module(this)
        while (scope.isActive && !stopping) {
            val host = Tailscale.address()
            if (host == null) {
                BrainState.set(BrainStatus.WaitingForTailscale)
                update("Waiting for Tailscale to connect")
                delay(15_000)
                continue
            }
            BrainState.set(BrainStatus.Starting)
            update("Starting the brain")
            val watcher = scope.launch {
                while (isActive) {
                    if (python.callAttr("is_running").toBoolean()) {
                        BrainState.set(BrainStatus.Running(host, settings.port))
                        update("Running at $host:${settings.port}")
                        break
                    }
                    delay(500)
                }
            }
            try {
                python.callAttr("run", settings.json(host))   // blocks until stop()
                if (stopping) break
                BrainState.set(BrainStatus.Failed("The brain stopped; restarting"))
            } catch (e: PyException) {
                BrainState.set(BrainStatus.Failed(e.message?.substringAfterLast(": ") ?: "The brain failed"))
                update("Problem: retrying soon")
            } finally {
                watcher.cancel()
            }
            if (!stopping) delay(10_000)
        }
    }

    private fun update(text: String) =
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, BrainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("IRA brain")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopping = true
        runCatching { BrainPython.module(this).callAttr("stop") }
        wakeLock?.takeIf { it.isHeld }?.release()
        scope.launch {
            delay(5_000)  // let uvicorn finish shutting down, then drop the coroutines
            scope.cancel()
        }
        BrainState.set(BrainStatus.Stopped)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "ira-brain"
        private const val NOTIFICATION_ID = 1
        fun start(context: Context) = ContextCompat.startForegroundService(context, Intent(context, BrainService::class.java))
        fun stop(context: Context) = context.stopService(Intent(context, BrainService::class.java))
    }
}

/** Starts the brain after the phone restarts, if the owner turned that on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val settings = BrainSettings(context)
        if (settings.autoStart && settings.isConfigured) BrainService.start(context)
    }
}
