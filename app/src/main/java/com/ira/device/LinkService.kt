package com.ira.device

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Process-wide access to the open connection, shared by the service and the screen. */
object IraLink {
    @Volatile var link: BrainLink? = null
    /** True while the IRA screen is showing; Android only allows opening apps then. */
    @Volatile var appVisible: Boolean = false
    private val _state = MutableStateFlow(BrainLink.State.OFFLINE)
    val state: StateFlow<BrainLink.State> = _state
    internal fun publish(state: BrainLink.State) { _state.value = state }
}

/**
 * Keeps this phone connected to IRA-OS so other devices can control it.
 * Runs as a foreground service with a small ongoing notification.
 */
class LinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var link: BrainLink

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Connection to IRA", NotificationManager.IMPORTANCE_LOW))
        startInForeground("Connecting to IRA")
        link = BrainLink(scope, ::runRemote)
        IraLink.link = link
        // IRA speaks up by itself when the phone's battery runs low (Android sends this at about 15-20%).
        registerReceiver(lowBattery, android.content.IntentFilter(Intent.ACTION_BATTERY_LOW))
        scope.launch {
            link.state.collect { state ->
                IraLink.publish(state)
                manager.notify(NOTIFICATION_ID, notification(when (state) {
                    BrainLink.State.CONNECTED -> "Connected to IRA"
                    BrainLink.State.CONNECTING -> "Connecting to IRA"
                    BrainLink.State.AUTH_FAILED -> "IRA rejected the token. Open IRA to re-pair."
                    BrainLink.State.OFFLINE -> "IRA is unreachable; retrying"
                }))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val settings = DeviceSettings(this)
        if (!settings.isPaired || !settings.stayConnected) {
            stopSelf()
            return START_NOT_STICKY
        }
        val allowed = settings.allowedPackages
        link.start(BrainLink.Config(settings.urls, settings.token, settings.deviceId, settings.deviceName) {
            val registry = CapabilityRegistry(this, allowed)
            CapabilityPolicy.specs(registry.capabilities, allowed)
        })
        return START_STICKY
    }

    private val lowBattery = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = status?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = status?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
            Speaker.say(context, lowBatteryLine(if (level >= 0 && scale > 0) level * 100 / scale else null))
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(lowBattery) }
        link.stop()
        if (IraLink.link === link) IraLink.link = null
        IraLink.publish(BrainLink.State.OFFLINE)
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runRemote(remote: RemoteAction): Pair<Boolean, String> {
        val settings = DeviceSettings(this)
        val camera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        // Opening apps and the torch are safest on the main thread.
        return withContext(Dispatchers.Main) {
            CapabilityRegistry(this@LinkService, settings.allowedPackages).executeRemote(remote, HandsFree.canOpenApps(this@LinkService), camera)
        }
    }

    private fun startInForeground(text: String) {
        val notification = notification(text)
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION_ID, notification)
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("IRA")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        fun lowBatteryLine(percent: Int?): String =
            if (percent == null) "Your phone's battery is running low. You may want to charge it."
            else "Your phone is down to $percent percent, boss. You may want to charge it."

        private const val CHANNEL = "ira-link"
        private const val NOTIFICATION_ID = 1

        /** Start, or restart with fresh settings; stops itself when not paired or turned off. */
        fun start(context: Context) {
            val settings = DeviceSettings(context)
            val intent = Intent(context, LinkService::class.java)
            if (settings.isPaired && settings.stayConnected) ContextCompat.startForegroundService(context, intent)
            else context.stopService(intent)
        }
    }
}

/** Reconnects after the phone restarts. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) LinkService.start(context)
    }
}
