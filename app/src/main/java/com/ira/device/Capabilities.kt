package com.ira.device

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraCharacteristics
import org.json.JSONObject
import kotlin.math.roundToInt

fun interface CapabilityExecutor { fun execute(args: JSONObject): String }

object CapabilityPolicy {
    val names = listOf("set_volume", "flashlight", "open_app", "get_battery")

    /** Exact argument formats sent to IRA-OS in the hello frame. */
    fun specs(available: List<String>, allowedPackages: Set<String>): List<CapabilitySpec> = available.mapNotNull { name ->
        when (name) {
            "set_volume" -> CapabilitySpec(name, mapOf("level" to ArgSpec("int", 0, 100)), "Set the phone's media volume in percent")
            "flashlight" -> CapabilitySpec(name, mapOf("on" to ArgSpec("bool")), "Turn the phone's flashlight on or off")
            "open_app" -> CapabilitySpec(name, mapOf("package_name" to ArgSpec("string")),
                "Open an app on the phone. Allowed package names: " + allowedPackages.sorted().joinToString(", "))
            "get_battery" -> CapabilitySpec(name, emptyMap(), "Read the phone's battery level")
            else -> null
        }
    }
    fun requiresConfirmation(action: DeviceAction): Boolean = action.requiresConfirmation || listOf("send", "delete", "call", "purchase", "command").any { action.capability.contains(it, true) }
    fun validate(capability: String, args: JSONObject) {
        when (capability) {
            "set_volume" -> { exactKeys(args, "level"); val value = args.get("level"); require(value is Int && value in 0..100) { "level must be an integer from 0 to 100" } }
            "flashlight" -> { exactKeys(args, "on"); require(args.get("on") is Boolean) { "on must be true or false" } }
            "open_app" -> {
                exactKeys(args, "package_name")
                val packageName = args.get("package_name")
                require(packageName is String && packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))) { "package_name must be a valid package name" }
            }
            "get_battery" -> exactKeys(args)
            else -> error("Unknown capability: $capability")
        }
    }
    private fun exactKeys(args: JSONObject, vararg keys: String) { require(args.keys().asSequence().toSet() == keys.toSet()) { "Invalid arguments" } }
}

class CapabilityRegistry(private val context: Context, allowedPackages: Set<String>) {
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
                CapabilityPolicy.requiresConfirmation(action) -> false to "That needs to be approved on the phone itself."
                action.capability == "open_app" && !appVisible -> false to "Android only lets IRA open apps while it is on screen."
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
