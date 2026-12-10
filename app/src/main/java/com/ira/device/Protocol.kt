package com.ira.device

import org.json.JSONArray
import org.json.JSONObject

data class DeviceAction(
    val device: String,
    val capability: String,
    val args: JSONObject,
    val requiresConfirmation: Boolean
)

data class BrainResponse(val reply: String?, val actions: List<DeviceAction>, val remembered: List<String>, val error: String?)

object Protocol {
    fun actionsForDevice(actions: List<DeviceAction>, deviceId: String): List<DeviceAction> = actions.filter { it.device == deviceId }
    fun request(text: String, deviceId: String, capabilities: List<String>): String = JSONObject()
        .put("text", text).put("device_id", deviceId).put("capabilities", JSONArray(capabilities)).toString()

    fun parse(frame: String): BrainResponse {
        val obj = JSONObject(frame)
        if (obj.has("error")) return BrainResponse(null, emptyList(), emptyList(), obj.optString("error"))
        val actions = buildList {
            val array = obj.optJSONArray("actions") ?: JSONArray()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                add(DeviceAction(
                    device = item.optString("device"),
                    capability = item.optString("capability"),
                    args = item.optJSONObject("args") ?: JSONObject(),
                    requiresConfirmation = item.optBoolean("requires_confirmation", false)
                ))
            }
        }
        val remembered = obj.optJSONArray("remembered")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) } } ?: emptyList()
        return BrainResponse(obj.optString("reply").takeIf(String::isNotBlank), actions, remembered, null)
    }
}
