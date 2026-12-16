package com.ira.device

import org.json.JSONArray
import org.json.JSONObject

data class DeviceAction(
    val device: String,
    val capability: String,
    val args: JSONObject,
    val requiresConfirmation: Boolean
)

/** A result of an action IRA-OS sent to another device for this request. */
data class Dispatched(val device: String, val capability: String, val status: String, val message: String)

/** A risky action on another device that IRA-OS wants approved on this phone first. */
data class Confirmation(val id: String, val device: String, val capability: String, val args: JSONObject) {
    val question: String get() = "Do you want me to ${capability.replace('_', ' ')} on $device?"
}

data class BrainResponse(
    val reply: String?,
    val actions: List<DeviceAction>,
    val remembered: List<String>,
    val error: String?,
    val dispatched: List<Dispatched> = emptyList(),
    val confirmations: List<Confirmation> = emptyList()
)

/** An action another device asked IRA-OS to run on this phone. */
data class RemoteAction(val id: String, val action: DeviceAction, val confirmed: Boolean, val fromDevice: String)

/** One argument's type and range, in the format IRA-OS reads from the hello frame. */
data class ArgSpec(val type: String, val min: Int? = null, val max: Int? = null)

data class CapabilitySpec(val name: String, val args: Map<String, ArgSpec>, val description: String = "")

/** Frames IRA-OS sends on a connection that stays open (device protocol version 2). */
sealed class ServerFrame {
    data class Welcome(val deviceId: String, val devices: List<String>) : ServerFrame()
    data class Reply(val id: String, val response: BrainResponse) : ServerFrame()
    data class Error(val id: String?, val message: String) : ServerFrame()
    data class Action(val remote: RemoteAction) : ServerFrame()
    data class ConfirmResult(val id: String, val status: String, val message: String) : ServerFrame()
    object Pong : ServerFrame()
    object Unknown : ServerFrame()
}

object Protocol {
    fun actionsForDevice(actions: List<DeviceAction>, deviceId: String): List<DeviceAction> = actions.filter { it.device == deviceId }

    /** Version 1: one request per connection. */
    fun request(text: String, deviceId: String, capabilities: List<String>, location: Pair<Double, Double>? = null): String = JSONObject()
        .put("text", text).put("device_id", deviceId).put("capabilities", JSONArray(capabilities)).put("platform", "android")
        .apply { if (location != null) put("location", PhoneLocation.json(location)) }.toString()

    fun hello(deviceId: String, name: String, capabilities: List<CapabilitySpec>): String = JSONObject()
        .put("type", "hello").put("device_id", deviceId).put("name", name).put("platform", "android")
        .put("capabilities", JSONArray(capabilities.map(::capabilityJson))).toString()

    fun capabilityJson(spec: CapabilitySpec): JSONObject {
        val args = JSONObject()
        spec.args.forEach { (name, arg) ->
            val value = JSONObject().put("type", arg.type)
            arg.min?.let { value.put("min", it) }
            arg.max?.let { value.put("max", it) }
            args.put(name, value)
        }
        return JSONObject().put("name", spec.name).put("args", args).also { if (spec.description.isNotBlank()) it.put("description", spec.description) }
    }

    fun requestFrame(id: String, text: String, location: Pair<Double, Double>? = null): String =
        JSONObject().put("type", "request").put("id", id).put("text", text)
            .apply { if (location != null) put("location", PhoneLocation.json(location)) }.toString()

    fun actionResult(id: String, ok: Boolean, message: String): String =
        JSONObject().put("type", "action_result").put("id", id).put("ok", ok).put("message", message.take(500)).toString()

    fun confirm(id: String, approve: Boolean): String = JSONObject().put("type", "confirm").put("id", id).put("approve", approve).toString()

    fun parse(frame: String): BrainResponse = response(JSONObject(frame))

    private fun response(obj: JSONObject): BrainResponse {
        if (obj.has("error")) return BrainResponse(null, emptyList(), emptyList(), obj.optString("error"))
        val actions = objects(obj.optJSONArray("actions")).map(::action)
        val remembered = obj.optJSONArray("remembered")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) } } ?: emptyList()
        val dispatched = objects(obj.optJSONArray("dispatched")).map {
            Dispatched(it.optString("device"), it.optString("capability"), it.optString("status"), it.optString("message"))
        }
        val confirmations = objects(obj.optJSONArray("confirmations")).mapNotNull {
            val id = it.optString("id")
            if (id.isBlank()) null else Confirmation(id, it.optString("device"), it.optString("capability"), it.optJSONObject("args") ?: JSONObject())
        }
        return BrainResponse(obj.optString("reply").takeIf(String::isNotBlank), actions, remembered, null, dispatched, confirmations)
    }

    private fun action(item: JSONObject) = DeviceAction(
        device = item.optString("device"),
        capability = item.optString("capability"),
        args = item.optJSONObject("args") ?: JSONObject(),
        requiresConfirmation = item.optBoolean("requires_confirmation", false)
    )

    private fun objects(array: JSONArray?): List<JSONObject> =
        if (array == null) emptyList() else (0 until array.length()).mapNotNull { array.optJSONObject(it) }

    /** Parse a version 2 frame; anything malformed becomes [ServerFrame.Unknown]. */
    fun parseServer(text: String, deviceId: String): ServerFrame {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return ServerFrame.Unknown
        val id = obj.optString("id").takeIf(String::isNotBlank)
        return when (obj.optString("type")) {
            "welcome" -> ServerFrame.Welcome(obj.optString("device_id"),
                objects(obj.optJSONArray("devices")).map { it.optString("id") }.filter(String::isNotBlank))
            "reply" -> if (id == null) ServerFrame.Unknown else ServerFrame.Reply(id, response(obj))
            "error" -> ServerFrame.Error(id, obj.optString("error").ifBlank { "IRA-OS error" })
            "action" -> if (id == null || obj.optString("capability").isBlank()) ServerFrame.Unknown else ServerFrame.Action(RemoteAction(
                id = id,
                action = DeviceAction(deviceId, obj.optString("capability"), obj.optJSONObject("args") ?: JSONObject(),
                    obj.optBoolean("requires_confirmation", false)),
                confirmed = obj.optBoolean("confirmed", false),
                fromDevice = obj.optString("from_device")
            ))
            "confirm_result" -> if (id == null) ServerFrame.Unknown else
                ServerFrame.ConfirmResult(id, obj.optString("status"), obj.optString("message"))
            "pong" -> ServerFrame.Pong
            else -> ServerFrame.Unknown
        }
    }
}
