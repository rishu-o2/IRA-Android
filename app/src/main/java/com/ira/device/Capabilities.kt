package com.ira.device

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.media.AudioManager
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraCharacteristics
import org.json.JSONObject
import kotlin.math.roundToInt

fun interface CapabilityExecutor { fun execute(args: JSONObject): String }

object CapabilityPolicy {
    val names = listOf("set_volume", "flashlight", "open_app", "get_battery", "status_report", "read_messages", "reply_message", "media_control", "look", "announce", "set_alarm", "set_timer",
        "open_app_named", "dial_number", "compose_sms", "compose_whatsapp", "send_whatsapp", "call_contact", "whatsapp_call", "navigate", "play_youtube", "play_spotify", "web_search")

    /** Actions that open another app's screen. Android only allows that while IRA is on screen. */
    val opensScreen = setOf("open_app", "set_alarm", "set_timer", "open_app_named", "dial_number", "compose_sms",
        "compose_whatsapp", "send_whatsapp", "call_contact", "whatsapp_call", "look", "navigate", "play_youtube", "play_spotify", "web_search")

    // Descriptions reach the brain cut to 200 characters: keep them short.
    private const val WHO = "a number, or the contact's name as said (the phone looks it up), or 'me'. Never invent a number"
    private val contactName = Regex("[\\p{L}][\\p{L}0-9 .'-]{0,39}")
    private val phoneNumber = Regex("\\+?[0-9][0-9 ()-]{2,19}")

    /** Exact argument formats sent to IRA-OS in the hello frame. */
    fun specs(available: List<String>, allowedPackages: Set<String>): List<CapabilitySpec> = available.mapNotNull { name ->
        when (name) {
            "set_volume" -> CapabilitySpec(name, mapOf("level" to ArgSpec("int", 0, 100)), "Set the phone's media volume in percent")
            "flashlight" -> CapabilitySpec(name, mapOf("on" to ArgSpec("bool")), "Turn the phone's flashlight on or off")
            "open_app" -> CapabilitySpec(name, mapOf("package_name" to ArgSpec("string")),
                "Open an app on the phone. Allowed package names: " + allowedPackages.sorted().joinToString(", "))
            "get_battery" -> CapabilitySpec(name, emptyMap(), "Read the phone's battery level")
            "look" -> CapabilitySpec(name, mapOf("question" to ArgSpec("string")),
                "Look through the phone's back camera and answer the question about what it sees (what is this, read this, translate this)")
            "media_control" -> CapabilitySpec(name, mapOf("action" to ArgSpec("string")),
                "Control the music or video playing on the phone. action: play, pause, next or previous")
            "read_messages" -> CapabilitySpec(name, emptyMap(), "Read out the phone's latest incoming WhatsApp and text messages")
            "reply_message" -> CapabilitySpec(name, mapOf("message" to ArgSpec("string")),
                "Reply to the latest incoming message with this text. The phone confirms first")
            "status_report" -> CapabilitySpec(name, emptyMap(), "Full status report of the phone: battery, storage, memory, network, problems")
            "announce" -> CapabilitySpec(name, mapOf("text" to ArgSpec("string")), "Say a short message out loud on the phone (reminders use this)")
            "set_alarm" -> CapabilitySpec(name, mapOf("hour" to ArgSpec("int", 0, 23), "minute" to ArgSpec("int", 0, 59), "label" to ArgSpec("string")),
                "Set an alarm on the phone's clock (24-hour time)")
            "set_timer" -> CapabilitySpec(name, mapOf("seconds" to ArgSpec("int", 1, 86400), "label" to ArgSpec("string")), "Start a countdown timer on the phone")
            "open_app_named" -> CapabilitySpec(name, mapOf("name" to ArgSpec("string")), "Open any installed app on the phone by its name, e.g. Instagram")
            "dial_number" -> CapabilitySpec(name, mapOf("number" to ArgSpec("string")),
                "Only open the dialer with a number (if asked just to open it). number: $WHO")
            "compose_sms" -> CapabilitySpec(name, mapOf("number" to ArgSpec("string"), "message" to ArgSpec("string")),
                "Write an SMS without sending (only if asked to write/draft). number: $WHO")
            "compose_whatsapp" -> CapabilitySpec(name, mapOf("number" to ArgSpec("string"), "message" to ArgSpec("string")),
                "Write a WhatsApp message WITHOUT sending (only if asked to write/draft). number: $WHO")
            "call_contact" -> CapabilitySpec(name, mapOf("to" to ArgSpec("string")),
                "PLACE a phone call (owner says call someone). Phone confirms, then calls. to: $WHO")
            "whatsapp_call" -> CapabilitySpec(name, mapOf("to" to ArgSpec("string")),
                "Start a WhatsApp voice call (owner says call on WhatsApp). Phone confirms, then calls. to: $WHO")
            "send_whatsapp" -> CapabilitySpec(name, mapOf("to" to ArgSpec("string"), "message" to ArgSpec("string")),
                "SEND a WhatsApp message (owner says send/message/tell). Phone confirms, then presses Send. to: $WHO")
            "navigate" -> CapabilitySpec(name, mapOf("destination" to ArgSpec("string")), "Start directions to a place in Google Maps")
            "play_youtube" -> CapabilitySpec(name, mapOf("query" to ArgSpec("string")), "Search YouTube for a video or song")
            "play_spotify" -> CapabilitySpec(name, mapOf("query" to ArgSpec("string")), "Search Spotify for a song, artist or playlist")
            "web_search" -> CapabilitySpec(name, mapOf("query" to ArgSpec("string")), "Search the web in the phone's browser")
            else -> null
        }
    }
    val MEDIA_KEYS = mapOf("play" to android.view.KeyEvent.KEYCODE_MEDIA_PLAY, "pause" to android.view.KeyEvent.KEYCODE_MEDIA_PAUSE,
        "next" to android.view.KeyEvent.KEYCODE_MEDIA_NEXT, "previous" to android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS)

    /** What IRA asks before a risky action, out loud and on screen. */
    fun confirmationPhrase(action: DeviceAction): String = when (action.capability) {
        "set_volume" -> "Do you want me to set the media volume to ${action.args.optInt("level")} percent?"
        "flashlight" -> "Do you want me to turn the flashlight ${if (action.args.optBoolean("on")) "on" else "off"}?"
        "open_app" -> "Do you want me to open ${action.args.optString("package_name")}?"
        "call_contact" -> "Call ${who(action.args.optString("to"))}?"
        "whatsapp_call" -> "WhatsApp call ${who(action.args.optString("to"))}?"
        "reply_message" -> "Reply to ${Messages.replyTarget()?.from ?: "the last message"}: \"${action.args.optString("message")}\"?"
        "send_whatsapp" -> "Send \"${action.args.optString("message")}\" to ${action.args.optString("to").let { if (Contacts.isMe(it)) "yourself" else it }} on WhatsApp?"
        else -> "Do you want me to ${action.capability.replace('_', ' ')}?"
    }

    private fun who(to: String) = if (Contacts.isMe(to)) "yourself" else to

    fun requiresConfirmation(action: DeviceAction): Boolean = action.requiresConfirmation || action.capability == "reply_message" || listOf("send", "delete", "call", "purchase", "command").any { action.capability.contains(it, true) }
    fun validate(capability: String, args: JSONObject) {
        when (capability) {
            "set_volume" -> { exactKeys(args, "level"); val value = args.get("level"); require(value is Int && value in 0..100) { "level must be an integer from 0 to 100" } }
            "flashlight" -> { exactKeys(args, "on"); require(args.get("on") is Boolean) { "on must be true or false" } }
            "open_app" -> {
                exactKeys(args, "package_name")
                val packageName = args.get("package_name")
                require(packageName is String && packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))) { "package_name must be a valid package name" }
            }
            "get_battery", "status_report", "read_messages" -> exactKeys(args)
            "reply_message" -> { exactKeys(args, "message"); text(args, "message", 1000) }
            "look" -> { exactKeys(args, "question"); text(args, "question", 500) }
            "media_control" -> { exactKeys(args, "action"); require(args.get("action") in MEDIA_KEYS.keys) { "action must be play, pause, next or previous" } }
            "announce" -> { exactKeys(args, "text"); text(args, "text") }
            "set_alarm" -> {
                exactKeys(args, "hour", "minute", "label")
                require((args.get("hour") as? Int)?.let { it in 0..23 } == true) { "hour must be 0 to 23" }
                require((args.get("minute") as? Int)?.let { it in 0..59 } == true) { "minute must be 0 to 59" }
                require(args.get("label") is String && args.getString("label").length <= 100) { "label must be short text" }
            }
            "set_timer" -> {
                exactKeys(args, "seconds", "label")
                require((args.get("seconds") as? Int)?.let { it in 1..86400 } == true) { "seconds must be 1 to 86400" }
                require(args.get("label") is String && args.getString("label").length <= 100) { "label must be short text" }
            }
            "open_app_named" -> { exactKeys(args, "name"); text(args, "name", 60) }
            "dial_number" -> { exactKeys(args, "number"); number(args) }
            "compose_sms", "compose_whatsapp" -> { exactKeys(args, "number", "message"); number(args); text(args, "message", 1000) }
            "send_whatsapp" -> { exactKeys(args, "to", "message"); number(args, "to"); text(args, "message", 1000) }
            "call_contact", "whatsapp_call" -> { exactKeys(args, "to"); number(args, "to") }
            "navigate" -> { exactKeys(args, "destination"); text(args, "destination", 200) }
            "play_youtube", "play_spotify", "web_search" -> { exactKeys(args, "query"); text(args, "query", 200) }
            else -> error("Unknown capability: $capability")
        }
    }
    private fun text(args: JSONObject, key: String, max: Int = 500) {
        val value = args.get(key)
        require(value is String && value.isNotBlank() && value.length <= max) { "$key must be text of at most $max characters" }
    }
    /** A phone number or a contact's name (the phone looks names up in its contacts). */
    private fun number(args: JSONObject, key: String = "number") {
        val value = args.get(key)
        require(value is String && (value.trim().matches(phoneNumber) || value.trim().matches(contactName))) { "$key must be a phone number or a contact's name" }
    }
    private fun exactKeys(args: JSONObject, vararg keys: String) { require(args.keys().asSequence().toSet() == keys.toSet()) { "Invalid arguments" } }
}

class CapabilityRegistry(private val context: Context, allowedPackages: Set<String>) {
    private fun launch(intent: Intent, done: String): String {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return done
    }
    private fun launchFirst(done: String, vararg intents: Intent): String {
        val usable = intents.firstOrNull { it.resolveActivity(context.packageManager) != null } ?: intents.last()
        return launch(usable, done)
    }
    private fun digits(number: String) = number.filter { it.isDigit() || it == '+' }
    /** The number for who the owner named (a number, a contact's name, or "me"). */
    private fun to(who: String): String = Contacts.resolve(context, who) ?: error(Contacts.problem(context, who))

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val camera = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val allowed = allowedPackages
    private val executors: Map<String, CapabilityExecutor> = mapOf(
        "set_volume" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("set_volume", args)
            val value = args.getInt("level")
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (max * value / 100.0).roundToInt(), 0)
            "Volume set to $value percent"
        },
        "flashlight" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("flashlight", args)
            val on = args.getBoolean("on")
            val id = torchCameraId() ?: error("No camera with a flashlight is available")
            camera.setTorchMode(id, on)
            if (on) "Flashlight on" else "Flashlight off"
        },
        "open_app" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("open_app", args)
            val pkg = args.get("package_name")
            require(pkg is String && pkg in allowed) { "That app is not in the allowlist" }
            val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: error("That app cannot be opened")
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            "Opening app"
        },
        "get_battery" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("get_battery", args)
            val battery = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = battery?.getIntExtra("level", -1) ?: -1
            val scale = battery?.getIntExtra("scale", -1) ?: -1
            require(level >= 0 && scale > 0) { "Battery status unavailable" }
            "Battery is ${level * 100 / scale} percent"
        },
        "look" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("look", args)
            Eyes.ask(context, args.getString("question"))
            "Let me take a look."
        },
        "media_control" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("media_control", args)
            val action = args.getString("action")
            val key = CapabilityPolicy.MEDIA_KEYS.getValue(action)
            val audio = context.getSystemService(AudioManager::class.java)
            audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, key))
            audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, key))
            when (action) { "play" -> "Playing."; "pause" -> "Paused."; "next" -> "Next one."; else -> "Going back one." }
        },
        "read_messages" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("read_messages", args)
            if (!Messages.allowed(context)) "Allow IRA to see notifications in its settings, and I'll read your messages."
            else Messages.summary()
        },
        "reply_message" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("reply_message", args)
            Messages.reply(context, args.getString("message"))
        },
        "status_report" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("status_report", args)
            val battery = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = battery?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = battery?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
            val plugged = (battery?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
            val temperature = (battery?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10
            val disk = android.os.StatFs(android.os.Environment.getDataDirectory().path)
            val memory = android.app.ActivityManager.MemoryInfo().also {
                context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it)
            }
            val net = context.getSystemService(android.net.ConnectivityManager::class.java)
            val caps = net.getNetworkCapabilities(net.activeNetwork)
            val network = when {
                caps == null -> null
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
                else -> "a network"
            }
            PhoneStatus.report(PhoneStatus.Stats(
                battery = if (level >= 0 && scale > 0) level * 100 / scale else null, plugged = plugged, temperatureC = temperature,
                freeGb = disk.availableBytes / 1e9, totalGb = disk.totalBytes / 1e9,
                memoryUsedPercent = if (memory.totalMem > 0) (100 - memory.availMem * 100 / memory.totalMem).toInt() else null,
                network = network, brainConnected = IraLink.link?.connected == true))
        },
        "announce" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("announce", args)
            Speaker.say(context, args.getString("text"))
            "Said it out loud on the phone."
        },
        "set_alarm" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("set_alarm", args)
            val hour = args.getInt("hour"); val minute = args.getInt("minute")
            launch(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hour).putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_MESSAGE, args.getString("label").ifBlank { "IRA" }).putExtra(AlarmClock.EXTRA_SKIP_UI, true),
                "Alarm set for ${"%02d:%02d".format(hour, minute)}.")
        },
        "set_timer" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("set_timer", args)
            val seconds = args.getInt("seconds")
            launch(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_MESSAGE, args.getString("label").ifBlank { "IRA" }).putExtra(AlarmClock.EXTRA_SKIP_UI, true),
                "Timer started for ${Instant.spokenDuration(seconds)}.")
        },
        "open_app_named" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("open_app_named", args)
            val wanted = args.getString("name").trim()
            val apps = context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.loadLabel(context.packageManager).toString() to it.activityInfo.packageName }
            val match = AppNames.best(wanted, apps) ?: error("I couldn't find an app called $wanted")
            val intent = context.packageManager.getLaunchIntentForPackage(match.second) ?: error("That app cannot be opened")
            launch(intent, "Opening ${match.first}.")
        },
        "dial_number" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("dial_number", args)
            launch(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(to(args.getString("number"))))), "The dialer is ready. Tap call when you want.")
        },
        "compose_sms" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("compose_sms", args)
            launch(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(to(args.getString("number"))))).putExtra("sms_body", args.getString("message")),
                "Your message is ready. Tap send when you want.")
        },
        "compose_whatsapp" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("compose_whatsapp", args)
            val number = to(args.getString("number"))
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$number?text=" + Uri.encode(args.getString("message")))),
                "Your WhatsApp message is ready. Tap send when you want.")
        },
        "call_contact" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("call_contact", args)
            val number = to(args.getString("to"))
            val who = args.getString("to").let { if (Contacts.isMe(it)) "you" else it }
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED)
                launch(Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode("+$number"))), "Calling $who.")
            else launch(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode("+$number"))),
                "The dialer is ready for $who. Allow IRA to make calls in its settings, and next time I'll call by myself.")
        },
        "whatsapp_call" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("whatsapp_call", args)
            val number = to(args.getString("to"))
            val who = args.getString("to").let { if (Contacts.isMe(it)) "you" else it }
            val helper = WhatsAppSender.enabled(context)
            if (helper) WhatsAppSender.armCall { ok -> if (!ok) Speaker.say(context, "I couldn't start the WhatsApp call. The chat is open; tap the call button.") }
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$number")),
                if (helper) "WhatsApp calling $who." else "Their chat is open. Turn on IRA in Accessibility and I'll press call myself next time.")
        },
        "send_whatsapp" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("send_whatsapp", args)
            val number = to(args.getString("to"))
            val message = args.getString("message")
            val who = args.getString("to").let { if (Contacts.isMe(it)) "you" else it }
            val helper = WhatsAppSender.enabled(context)
            if (helper) WhatsAppSender.arm(message) { sent ->
                Speaker.say(context, if (sent) "Sent to $who." else "I couldn't press Send. Your message is ready; tap send.")
            }
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$number?text=" + Uri.encode(message))),
                if (helper) "Sending it to $who." else "Your message to $who is ready. Tap send, or turn on IRA in Accessibility settings so I can press Send.")
        },
        "navigate" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("navigate", args)
            val place = Uri.encode(args.getString("destination"))
            launchFirst("Starting directions to ${args.getString("destination")}.",
                Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$place")).setPackage("com.google.android.apps.maps"),
                Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$place")))
        },
        "play_youtube" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("play_youtube", args)
            val query = args.getString("query")
            launchFirst("Searching YouTube for $query.",
                Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra("query", query),
                Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))))
        },
        "play_spotify" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("play_spotify", args)
            val query = args.getString("query")
            launchFirst("Searching Spotify for $query.",
                Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(query))),
                Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com/search/" + Uri.encode(query))))
        },
        "web_search" to CapabilityExecutor { args ->
            CapabilityPolicy.validate("web_search", args)
            val query = args.getString("query")
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))), "Searching the web for $query.")
        }
    )
    val capabilities: List<String> get() = CapabilityPolicy.names.filter {
        when (it) {
            "open_app" -> allowed.isNotEmpty()
            "flashlight" -> torchCameraId() != null
            else -> true
        }
    }
    fun execute(action: DeviceAction, deviceId: String): String {
        validate(action, deviceId)
        val executor = executors[action.capability] ?: error("Unknown capability: ${action.capability}")
        return executor.execute(action.args)
    }

    /**
     * Run an action another device asked for. Returns (ok, message) for IRA-OS.
     * Nobody may be looking at the phone, so anything needing a local "Yes" is refused,
     * and so is opening an app while IRA is in the background (Android blocks it).
     */
    fun executeRemote(remote: RemoteAction, appVisible: Boolean, hasCameraPermission: Boolean): Pair<Boolean, String> {
        val action = remote.action
        return try {
            validate(action, action.device)
            when {
                CapabilityPolicy.requiresConfirmation(action) && !remote.confirmed -> false to "That needs to be approved on the phone itself."
                action.capability in CapabilityPolicy.opensScreen && !appVisible -> false to "Android only lets IRA open apps while it is on screen."
                action.capability == "flashlight" && !hasCameraPermission -> false to "Open IRA on the phone once to allow flashlight control."
                else -> true to execute(action, action.device)
            }
        } catch (e: Exception) {
            false to (e.message ?: "The phone refused that action.")
        }
    }

    fun validate(action: DeviceAction, deviceId: String) {
        require(action.device == deviceId) { "Action targets another device" }
        require(action.capability in capabilities) { "Capability is unavailable" }
        CapabilityPolicy.validate(action.capability, action.args)
        if (action.capability == "open_app") require(action.args.getString("package_name") in allowed) { "App is not allowlisted" }
    }

    private fun torchCameraId(): String? = runCatching {
        camera.cameraIdList.firstOrNull { id ->
            val characteristics = camera.getCameraCharacteristics(id)
            characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: camera.cameraIdList.firstOrNull { id -> camera.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
    }.getOrNull()
}
