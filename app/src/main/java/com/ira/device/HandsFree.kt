package com.ira.device

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Hands-free state shared by the listening service and the IRA screen.
 *
 * The "IRA" listener lives in [HandsFreeService] so it keeps going when IRA leaves the screen (if
 * the owner allowed that). While the screen is showing it registers [screen] and handles what was
 * heard itself (transcript, dialogs); otherwise the service answers out loud on its own.
 */
object HandsFree {
    /** What the screen does with what hands-free heard; null while IRA isn't on screen. */
    interface Screen {
        fun onAwake()
        fun onCommand(text: String)
        fun onWakeOnly()
    }

    @Volatile var screen: Screen? = null
    /** The screen is using the microphone or waiting for the owner (Hold to talk, a dialog, settings). */
    @Volatile var screenBlocks: Boolean = false
    /** A request is being answered: don't listen until IRA has replied. */
    @Volatile var busy: Boolean = false
    /** A risky action waiting for the owner's spoken "yes" while IRA isn't on screen. */
    @Volatile var pendingConfirm: DeviceAction? = null
    /** Until when (wall clock) speech needs no "IRA". */
    val followUpEnds = AtomicLong(0L)
    val awake = MutableStateFlow(false)
    val level = MutableStateFlow(0f)
    val status = MutableStateFlow("")

    /**
     * Android lets IRA open other apps while it is on screen, and from the background when it has
     * "display over other apps" or its accessibility helper turned on (Android exempts both).
     */
    fun canOpenApps(context: Context): Boolean =
        IraLink.appVisible || Settings.canDrawOverlays(context) || WhatsAppSender.enabled(context)
}

/**
 * Listens for "IRA" with Vosk as a microphone foreground service (Android shows its notification
 * and the green microphone dot). Runs while IRA is on screen and, if "Keep listening in the
 * background" is on, after it leaves the screen too. Pauses while IRA speaks or is busy.
 */
class HandsFreeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var listener: WakeListener
    private var listening = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        listener = WakeListener(this)
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Listening for \"IRA\"", NotificationManager.IMPORTANCE_LOW))
        val notification = notification()
        if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTIFICATION_ID, notification)
        scope.launch { control() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            DeviceSettings(this).handsFree = false
            stopSelf()
        }
        return START_NOT_STICKY  // a microphone service can't be restarted from the background
    }

    override fun onDestroy() {
        listener.stop()
        HandsFree.awake.value = false
        scope.cancel()
        super.onDestroy()
    }

    /** Start and stop the listener as IRA speaks, thinks and the screen comes and goes. */
    private suspend fun control() {
        var wasSpeaking = false
        while (scope.isActive) {
            val settings = DeviceSettings(this)
            val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val onScreen = HandsFree.screen != null
            if (!settings.handsFree || !mic || (!onScreen && !settings.listenInBackground)) { stopSelf(); return }
            val speaking = Speaker.speaking
            // when IRA finishes speaking, the owner can answer without the wake word
            if (wasSpeaking && !speaking) HandsFree.followUpEnds.set(System.currentTimeMillis() + WakeWord.FOLLOW_UP_MS)
            wasSpeaking = speaking
            val should = !speaking && !HandsFree.busy && !(onScreen && HandsFree.screenBlocks)
            if (should && !listening) { listener.start(events) { System.currentTimeMillis() < HandsFree.followUpEnds.get() }; listening = true }
            if (!should && listening) { withContext(Dispatchers.IO) { listener.stop() }; listening = false; HandsFree.awake.value = false }
            delay(150)
        }
    }

    private val events = object : WakeListener.Events {
        override fun onAwake() { HandsFree.awake.value = true; HandsFree.screen?.onAwake() }
        override fun onCommand(text: String) {
            HandsFree.awake.value = false
            HandsFree.followUpEnds.set(0)
            val screen = HandsFree.screen
            val waiting = HandsFree.pendingConfirm
            when {
                screen != null -> screen.onCommand(text)
                waiting != null -> {
                    HandsFree.pendingConfirm = null
                    when {
                        WakeWord.isYes(text) -> {
                            val settings = DeviceSettings(this@HandsFreeService)
                            run(waiting, CapabilityRegistry(this@HandsFreeService, settings.allowedPackages), settings, confirmed = true)
                        }
                        WakeWord.isNo(text) -> Speaker.say(this@HandsFreeService, "Okay, I won't do that.")
                        else -> answer(text)
                    }
                }
                else -> answer(text)
            }
        }
        override fun onWakeOnly() {
            HandsFree.awake.value = false
            val screen = HandsFree.screen
            if (screen != null) screen.onWakeOnly() else Speaker.say(this@HandsFreeService, "Yes?")
        }
        override fun onAsleep() { HandsFree.awake.value = false }
        override fun onLevel(level: Float) { HandsFree.level.value = level }
        override fun onStatus(message: String) { HandsFree.status.value = message }
    }

    /** IRA isn't on screen: answer out loud here, as the screen would. */
    private fun answer(text: String) {
        if (WakeWord.isStop(text)) { Speaker.stop(); return }
        HandsFree.busy = true
        scope.launch {
            try {
                val settings = DeviceSettings(this@HandsFreeService)
                val registry = CapabilityRegistry(this@HandsFreeService, settings.allowedPackages)
                val instant = Instant.match(text, settings.deviceId, registry.capabilities)
                if (instant != null) {
                    if (instant.reply.isNotEmpty()) Speaker.say(this@HandsFreeService, instant.reply)
                    instant.action?.let { run(it, registry, settings) }
                    return@launch
                }
                val here = withContext(Dispatchers.IO) { PhoneLocation.current(this@HandsFreeService) }
                val link = IraLink.link
                val response = if (link != null && link.connected) link.request(text, here)
                    else BrainClient().request(settings.urls.first(), settings.token, text, settings.deviceId, registry.capabilities, here)
                val quietAction = response.actions.isNotEmpty() || response.confirmations.isNotEmpty()
                response.reply?.takeIf { it.isNotBlank() }?.let { Speaker.say(this@HandsFreeService, it) }
                    ?: run { if (!quietAction) Speaker.say(this@HandsFreeService, "I didn't get an answer.") }
                Protocol.actionsForDevice(response.actions, settings.deviceId).forEach { run(it, registry, settings) }
                if (response.confirmations.isNotEmpty()) Speaker.say(this@HandsFreeService, "Open IRA to confirm that.")
            } catch (e: Exception) {
                Log.e("IRA-wake", "background request failed", e)
                Speaker.say(this@HandsFreeService, "I couldn't reach my brain just now.")
            } finally {
                HandsFree.busy = false
            }
        }
    }

    private fun run(action: DeviceAction, registry: CapabilityRegistry, settings: DeviceSettings, confirmed: Boolean = false) {
        val camera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val message = when {
            action.capability !in registry.capabilities -> "I can't do that on this phone."
            CapabilityPolicy.requiresConfirmation(action) && !confirmed -> {
                // ask out loud; the answer comes as a follow-up ("yes" / "no")
                HandsFree.pendingConfirm = action
                CapabilityPolicy.confirmationPhrase(action)
            }
            action.capability in CapabilityPolicy.opensScreen && !HandsFree.canOpenApps(this) ->
                "To open apps while I'm in the background, allow IRA to display over other apps in its settings."
            action.capability == "flashlight" && !camera -> "Open IRA once to allow flashlight control."
            else -> runCatching { registry.execute(action, settings.deviceId) }.getOrElse { (it as? IllegalStateException)?.message ?: "I couldn't complete that action." }
        }
        if (action.capability != "announce") Speaker.say(this, message)
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, HandsFreeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("IRA is listening for \"IRA\"")
            .setContentText("Only the word \"IRA\" wakes it; nothing leaves the phone until then.")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop listening", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "ira-hands-free"
        private const val NOTIFICATION_ID = 2
        private const val ACTION_STOP = "com.ira.device.STOP_HANDS_FREE"

        /** Start listening. Android allows a microphone service to start only while IRA is on screen. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, HandsFreeService::class.java)) }
                .onFailure { Log.e("IRA-wake", "could not start hands-free", it) }
        }

        fun stop(context: Context) { context.stopService(Intent(context, HandsFreeService::class.java)) }
    }
}
