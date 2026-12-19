package com.ira.device

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Presses WhatsApp's Send button for IRA, and nothing else.
 *
 * Only after the owner said yes to sending a specific message (see the send_whatsapp action):
 * [arm] remembers that message for 20 seconds, IRA opens the chat with it typed in, and this
 * service presses Send once, only in WhatsApp, and only if the typed text is exactly the approved
 * message. Otherwise it does nothing. The owner turns it on in Android's Accessibility settings.
 */
class WhatsAppSender : AccessibilityService() {
    override fun onServiceConnected() { instance = this; Log.d(TAG, "ready") }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }
    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val job = armed ?: return
        val pkg = event?.packageName?.toString() ?: return
        if (pkg !in PACKAGES) return
        val root = rootInActiveWindow ?: return
        if (job.call) { call(job, root); return }
        val entry = root.findAccessibilityNodeInfosByViewId("$pkg:id/entry").firstOrNull()
        val send = root.findAccessibilityNodeInfosByViewId("$pkg:id/send").firstOrNull()
            ?: findByDescription(root, "Send")?.let(::clickable)
        val typed = entry?.text?.toString() ?: return
        if (send == null || !sameText(typed, job.message)) return
        armed = null
        val ok = send.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        Log.d(TAG, "pressed Send: $ok")
        main.post { job.done(ok) }
    }

    /** A WhatsApp voice call: press the chat's call button, then the "Call" in WhatsApp's own question. */
    private fun call(job: Armed, root: AccessibilityNodeInfo) {
        if (!job.pressedCall) {
            val button = CALL_LABELS.firstNotNullOfOrNull { findByDescription(root, it) } ?: return
            job.pressedCall = clickable(button)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            Log.d(TAG, "pressed voice call: ${job.pressedCall}")
            if (job.pressedCall) main.postDelayed({ if (armed === job) { armed = null; main.post { job.done(true) } } }, 2500)
            return
        }
        // WhatsApp may ask "Start voice call?": answer its Call button
        val confirm = root.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull()
            ?: CONFIRM_LABELS.firstNotNullOfOrNull { label -> root.findAccessibilityNodeInfosByText(label).firstOrNull { it.text?.toString().equals(label, true) } }
            ?: return
        armed = null
        val ok = clickable(confirm)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        Log.d(TAG, "confirmed call: $ok")
        main.post { job.done(ok) }
    }

    private fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = node
        while (n != null && !n.isClickable) n = n.parent
        return n
    }

    private fun findByDescription(node: AccessibilityNodeInfo, description: String): AccessibilityNodeInfo? {
        if (node.contentDescription?.toString().equals(description, ignoreCase = true)) return node
        for (i in 0 until node.childCount) node.getChild(i)?.let { child -> findByDescription(child, description)?.let { return it } }
        return null
    }

    private class Armed(val message: String, val call: Boolean, val done: (Boolean) -> Unit) { var pressedCall = false }

    companion object {
        private const val TAG = "IRA-send"
        val PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
        private val main by lazy { Handler(Looper.getMainLooper()) }
        @Volatile private var instance: WhatsAppSender? = null
        @Volatile private var armed: Armed? = null

        /** The running helper, whose window IRA's overlay can use; null when it is off. */
        fun service(): AccessibilityService? = instance

        /** Whether the owner turned IRA's Send helper on in Accessibility settings. */
        fun enabled(context: Context): Boolean {
            if (instance != null) return true
            val me = ComponentName(context, WhatsAppSender::class.java).flattenToString()
            val on = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return on.split(':').any { it.equals(me, ignoreCase = true) }
        }

        /** Press Send for [message] in the next 20 s; [done] says whether it was sent. */
        private val CALL_LABELS = listOf("Voice call", "Audio call", "Call")
        private val CONFIRM_LABELS = listOf("Call", "CALL", "Voice call", "Start call")

        /** Start a WhatsApp voice call from the chat IRA is opening, in the next 20 s. */
        fun armCall(done: (Boolean) -> Unit) {
            val job = Armed("", true, done)
            armed = job
            main.postDelayed({ if (armed === job) { armed = null; done(job.pressedCall) } }, 20_000)
        }

        fun arm(message: String, done: (Boolean) -> Unit) {
            val job = Armed(message, false, done)
            armed = job
            main.postDelayed({ if (armed === job) { armed = null; done(false) } }, 20_000)
        }

        /** The typed text is the approved message (spaces and line ends aside). */
        fun sameText(typed: String, approved: String): Boolean =
            typed.trim().replace(Regex("\\s+"), " ") == approved.trim().replace(Regex("\\s+"), " ")
    }
}
