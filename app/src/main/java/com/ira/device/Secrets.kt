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
    var token: String get() = prefs.getString("token", "") ?: ""; set(value) = prefs.edit().putString("token", value).apply()
    var allowedPackages: Set<String>
        get() = prefs.getStringSet("allowed_packages", emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet("allowed_packages", value).apply()
    val deviceId: String get() = prefs.getString("device_id", null) ?: "android-${java.util.UUID.randomUUID().toString().take(8)}".also { prefs.edit().putString("device_id", it).apply() }
}
