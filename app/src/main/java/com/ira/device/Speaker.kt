package com.ira.device

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Speaks text out loud from anywhere in the app, including the background service (reminders
 * announced by IRA-OS). Uses the phone's text-to-speech; lines asked for before it is ready are
 * spoken once it is.
 */
object Speaker {
    private var tts: TextToSpeech? = null
    private var ready = false
    private val waiting = mutableListOf<String>()

    @Synchronized
    fun say(context: Context, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val engine = tts ?: TextToSpeech(context.applicationContext) { status ->
            synchronized(this) {
                ready = status == TextToSpeech.SUCCESS
                if (ready) {
                    tts?.language = Locale.getDefault()
                    waiting.forEach { speakNow(it) }
                }
                waiting.clear()
            }
        }.also { tts = it }
        if (ready) speakNow(clean) else waiting += clean
        if (engine.isSpeaking) Unit
    }

    @Synchronized
    fun stop() { tts?.stop() }

    private fun speakNow(text: String) { tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "ira-${text.hashCode()}") }
}
