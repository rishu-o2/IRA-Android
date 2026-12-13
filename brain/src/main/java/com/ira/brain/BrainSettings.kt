package com.ira.brain

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Base64

/** Secrets and options, kept in Android Keystore-backed encrypted preferences. */
class BrainSettings(private val context: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        context, "ira_brain_secure",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    /** The admin token every brain and the owner's tools share (IRA_TOKEN). */
    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(value) = prefs.edit().putString("token", value.trim()).apply()
    var geminiKey: String
        get() = prefs.getString("gemini_key", "") ?: ""
        set(value) = prefs.edit().putString("gemini_key", value.trim()).apply()
    var port: Int
        get() = prefs.getInt("port", 8765)
        set(value) = prefs.edit().putInt("port", value).apply()
    /** Start the brain when the phone boots. */
    var autoStart: Boolean
        get() = prefs.getBoolean("auto_start", true)
        set(value) = prefs.edit().putBoolean("auto_start", value).apply()

    val isConfigured: Boolean get() = token.length >= 16

    /** The settings JSON that ira_os.android expects. */
    fun json(host: String = "127.0.0.1"): String = JSONObject()
        .put("files_dir", context.filesDir.resolve("brain").absolutePath)
        .put("token", token)
        .put("gemini_key", geminiKey)
        .put("host", host)
        .put("port", port)
        .put("backup_keep", 14)
        .toString()

    companion object {
        fun newToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    }
}

/** This phone's Tailscale address (100.64.0.0/10), or null when Tailscale is off. */
object Tailscale {
    fun address(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .firstOrNull(::isTailnet)
    }.getOrNull()

    fun isTailnet(ip: String): Boolean {
        val parts = ip.split(".").mapNotNull(String::toIntOrNull)
        return parts.size == 4 && parts[0] == 100 && parts[1] in 64..127
    }
}

/** What the brain is doing, shared by the service and the screen. */
sealed class BrainStatus {
    object Stopped : BrainStatus()
    object WaitingForTailscale : BrainStatus()
    object Starting : BrainStatus()
    data class Running(val host: String, val port: Int) : BrainStatus()
    data class Failed(val message: String) : BrainStatus()
}

object BrainState {
    private val _status = MutableStateFlow<BrainStatus>(BrainStatus.Stopped)
    val status: StateFlow<BrainStatus> = _status
    internal fun set(status: BrainStatus) { _status.value = status }
}
