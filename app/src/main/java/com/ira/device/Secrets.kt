package com.ira.device

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class DeviceSettings(context: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        context, "ira_device_secure",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
    var url: String get() = prefs.getString("url", "") ?: ""; set(value) = prefs.edit().putString("url", value.trim()).apply()
    /** Optional standby brain, used while the main one is unreachable. */
    var standbyUrl: String get() = prefs.getString("standby_url", "") ?: ""; set(value) = prefs.edit().putString("standby_url", value.trim()).apply()
    /** Main brain first, then the standby if set. */
    val urls: List<String> get() = listOf(url, standbyUrl).filter(String::isNotBlank).distinct()
    var token: String get() = prefs.getString("token", "") ?: ""; set(value) = prefs.edit().putString("token", value).apply()
    var allowedPackages: Set<String>
        get() = prefs.getStringSet("allowed_packages", emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet("allowed_packages", value).apply()
    val deviceId: String get() = prefs.getString("device_id", null) ?: "android-${java.util.UUID.randomUUID().toString().take(8)}".also { prefs.edit().putString("device_id", it).apply() }
    /** The name other devices and the assistant use for this phone. */
    var deviceName: String
        get() = prefs.getString("device_name", null)?.takeIf(String::isNotBlank) ?: "Phone"
        set(value) = prefs.edit().putString("device_name", value.trim().take(80)).apply()
    /** Stay connected in the background so other devices can control this phone. */
    var stayConnected: Boolean
        get() = prefs.getBoolean("stay_connected", true)
        set(value) = prefs.edit().putBoolean("stay_connected", value).apply()
    /** Send the phone's approximate location with requests (weather where you are, "where am I?"). */
    var shareLocation: Boolean
        get() = prefs.getBoolean("share_location", false)
        set(value) = prefs.edit().putBoolean("share_location", value).apply()
    /** Speak incoming WhatsApp and text messages out loud (needs notification access). */
    var readMessages: Boolean
        get() = prefs.getBoolean("read_messages", false)
        set(value) = prefs.edit().putBoolean("read_messages", value).apply()
    /** Keep listening for "IRA" after the app leaves the screen (a microphone foreground service). */
    var listenInBackground: Boolean
        get() = prefs.getBoolean("listen_in_background", false)
        set(value) = prefs.edit().putBoolean("listen_in_background", value).apply()
    /** Listen for "IRA" while the app is on screen. */
    var handsFree: Boolean
        get() = prefs.getBoolean("hands_free", false)
        set(value) = prefs.edit().putBoolean("hands_free", value).apply()
    val isPaired: Boolean get() = url.isNotBlank() && token.isNotBlank()
}
