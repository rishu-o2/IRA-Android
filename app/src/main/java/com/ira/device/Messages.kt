package com.ira.device

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Incoming messages, read out loud and answered by voice, like Siri's "announce messages".
 *
 * When the owner turned on "Read my messages aloud" and gave IRA notification access, a new
 * WhatsApp or text message is spoken ("Soniya says: ..."). "Reply ..." then answers it through the
 * message's own reply button (the same one in the notification), after the owner's yes. Messages
 * stay on the phone: they are spoken here and only reach the brain if the owner asks about them.
 */
class MessageListener : NotificationListenerService() {
    override fun onListenerConnected() { Log.d(TAG, "ready") }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val message = Messages.from(this, sbn) ?: return
        if (!Messages.remember(message)) return
        val settings = DeviceSettings(this)
        val audio = getSystemService(AudioManager::class.java)
        // quiet when the phone is on silent or vibrate, or in a call
        if (settings.readMessages && audio.ringerMode == AudioManager.RINGER_MODE_NORMAL && audio.mode == AudioManager.MODE_NORMAL)
            Speaker.say(this, Messages.spoken(message))
    }

    companion object { private const val TAG = "IRA-msg" }
}

object Messages {
    data class Message(val key: String, val app: String, val from: String, val text: String, val at: Long,
                       val reply: Notification.Action? = null)

    private val recent = ArrayDeque<Message>()
    private const val KEEP = 15
    private const val REPLY_WINDOW_MS = 10 * 60 * 1000L

    private val appNames = mapOf("com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp")

    /** Whether the owner gave IRA notification access in Android settings. */
    fun allowed(context: Context): Boolean {
        val on = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
        val me = ComponentName(context, MessageListener::class.java).flattenToString()
        return on.split(':').any { it.equals(me, ignoreCase = true) }
    }

    /** A chat message from a notification, or null for anything else (summaries, ongoing, other apps). */
    fun from(context: Context, sbn: StatusBarNotification): Message? {
        val pkg = sbn.packageName
        val sms = runCatching { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()
        if (pkg !in appNames && pkg != sms) return null
        val n = sbn.notification
        if (sbn.isOngoing || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val extras: Bundle = n.extras
        val from = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (!worthReading(from, text)) return null
        val reply = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
        return Message(sbn.key, appNames[pkg] ?: "a text", from, text, System.currentTimeMillis(), reply)
    }

    /** Real messages only: not "3 new messages", "Checking for new messages", missed calls and the like. */
    fun worthReading(from: String, text: String): Boolean =
        from.isNotBlank() && text.isNotBlank() && from != "WhatsApp" &&
            !Regex("^\\d+ (new )?messages?( from \\d+ chats?)?$|^checking for new messages|^(missed|incoming|ongoing) (voice |video )?call", RegexOption.IGNORE_CASE)
                .containsMatchIn(text)

    /** True when this message is new (the same notification is often posted again). */
    @Synchronized
    fun remember(message: Message): Boolean {
        if (recent.any { it.key == message.key && it.text == message.text }) return false
        recent.addLast(message)
        while (recent.size > KEEP) recent.removeFirst()
        return true
    }

    fun spoken(message: Message): String {
        val text = if (message.text.length > 300) message.text.take(300) + " and more" else message.text
        return "${message.from} says: $text"
    }

    /** "Read my messages": the latest ones, newest last. */
    @Synchronized
    fun summary(): String {
        if (recent.isEmpty()) return "No new messages since I started listening."
        val last = recent.toList().takeLast(5)
        return (if (recent.size > 5) "Your last 5 messages. " else "") + last.joinToString(" ") { spoken(it) + "." }
    }

    /** The message a "reply" goes to: the latest one that can be answered, if it is recent. */
    @Synchronized
    fun replyTarget(now: Long = System.currentTimeMillis()): Message? =
        recent.lastOrNull { it.reply != null && now - it.at < REPLY_WINDOW_MS }

    /** Send [text] through the message's own reply button. */
    fun reply(context: Context, text: String): String {
        val target = replyTarget() ?: error("There's no recent message I can reply to.")
        val action = target.reply ?: error("That message can't be answered from here.")
        val intent = Intent()
        val results = Bundle()
        for (input in action.remoteInputs ?: emptyArray()) results.putCharSequence(input.resultKey, text)
        RemoteInput.addResultsToIntent(action.remoteInputs, intent, results)
        try {
            action.actionIntent.send(context, 0, intent)
        } catch (e: PendingIntent.CanceledException) {
            error("That message is gone, so I couldn't reply.")
        }
        return "Replied to ${target.from}."
    }

    @Synchronized fun clearForTest() { recent.clear() }
}
