package com.ira.device

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Speaks text out loud from anywhere in the app, including the background service (reminders).
 *
 * IRA's own voice (the same Edge neural voice as on the laptop) is made by the brain: the text
 * goes to ``POST /v1/speak`` and the MP3 that comes back is played. When the brain can't make it
 * (offline, an old-phone brain without the voice package), the phone's own voice is used instead,
 * so IRA always answers out loud. Lines are spoken one after another; ``stop`` cuts IRA off.
 */
object Speaker {
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    private class Line(val gen: Int, val text: String, val audio: java.util.concurrent.Future<ByteArray?>)
    private val queue = LinkedBlockingQueue<Line>()
    // Voices are fetched one after another, ahead of playback: the next piece is ready when the
    // one being spoken ends.
    private val fetcher = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "ira-voice-fetch").apply { isDaemon = true } }
    private val generation = AtomicInteger()
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var worker: Thread? = null
    @Volatile private var appContext: Context? = null
    // The line being spoken; stop() releases it at once (a stopped player never reports completion).
    @Volatile private var current: CountDownLatch? = null

    /** True while IRA is speaking or has lines waiting. */
    @Volatile var speaking: Boolean = false; private set

    /** The brain address for speech: ws(s)://host/v1/device -> http(s)://host/v1/speak. */
    fun speakUrl(deviceUrl: String): String? {
        val uri = runCatching { java.net.URI(deviceUrl.trim()) }.getOrNull() ?: return null
        val scheme = when (uri.scheme) { "ws" -> "http"; "wss" -> "https"; else -> return null }
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "$scheme://${uri.host}$port/v1/speak"
    }

    fun say(context: Context, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        ensureStarted(context)
        speaking = true
        val gen = generation.get()
        val app = context.applicationContext
        for (piece in pieces(clean)) queue.put(Line(gen, piece, fetcher.submit<ByteArray?> {
            if (gen != generation.get()) null else runCatching { fetch(app, piece) }.getOrNull()
        }))
    }

    private val sentenceEnd = Regex("(?<=[.!?।])\\s+")

    /**
     * A long reply starts with its first sentence alone (the voice service needs about 1.5 s for a
     * sentence, 5 s or more for a paragraph); the rest follows in pieces of up to 320 characters.
     * Short replies stay whole, for one natural intonation.
     */
    fun pieces(text: String, quickStart: Int = 120, limit: Int = 320): List<String> {
        val sentences = text.trim().split(sentenceEnd).filter { it.isNotBlank() }
        if (text.length <= quickStart || sentences.size < 2) return listOf(text.trim())
        val out = mutableListOf(sentences[0])
        for ((i, sentence) in sentences.drop(1).withIndex()) {
            if (i > 0 && out.last().length + 1 + sentence.length <= limit) out[out.lastIndex] = out.last() + " " + sentence
            else out += sentence
        }
        return out
    }

    fun stop() {
        generation.incrementAndGet()
        queue.clear()
        runCatching { player?.stop() }
        tts?.stop()
        current?.countDown()
        speaking = false
    }

    @Synchronized
    private fun ensureStarted(context: Context) {
        if (worker != null) return
        val app = context.applicationContext
        appContext = app
        tts = TextToSpeech(app) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) tts?.language = Locale("en", "IN")
        }
        worker = Thread({ loop() }, "ira-speaker").apply { isDaemon = true; start() }
    }

    private fun loop() {
        while (true) {
            val line = queue.take()
            val gen = line.gen
            if (gen == generation.get()) {
                val context = appContext ?: continue
                val audio = runCatching { line.audio.get(20, TimeUnit.SECONDS) }.getOrNull()
                val played = audio != null && runCatching { play(context, audio, gen) }.getOrDefault(false)
                if (!played && gen == generation.get()) speakWithPhoneVoice(line.text, gen)
            }
            if (queue.isEmpty()) speaking = false
        }
    }

    /** IRA's voice for [text] from the brain, or null when it isn't available (the phone's voice is used). */
    private fun fetch(context: Context, text: String): ByteArray? {
        val settings = DeviceSettings(context)
        if (!settings.isPaired) return null
        // The brain in use first, then the others: IRA Brain on a phone can't make the voice (no
        // edge-tts there) but the laptop standby can.
        val urls = (listOfNotNull(IraLink.link?.activeUrl) + settings.urls).distinct().mapNotNull(::speakUrl)
        var audio: ByteArray? = null
        for (url in urls) {
            val request = Request.Builder().url(url).header("Authorization", "Bearer ${settings.token}")
                .post(JSONObject().put("text", text.take(1000)).toString().toRequestBody("application/json".toMediaType())).build()
            audio = runCatching {
                http.newCall(request).execute().use { response -> if (response.isSuccessful) response.body?.bytes() else null }
            }.getOrNull()
            if (audio != null && audio.isNotEmpty()) break
        }
        return audio?.takeIf { it.isNotEmpty() }
    }

    private fun play(context: Context, audio: ByteArray, gen: Int): Boolean {
        if (gen != generation.get()) return true
        val file = File(context.cacheDir, "ira-voice.mp3").apply { writeBytes(audio) }
        val done = CountDownLatch(1)
        current = done
        if (gen != generation.get()) return true
        val mp = MediaPlayer().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            setDataSource(file.absolutePath)
            setOnCompletionListener { done.countDown() }
            setOnErrorListener { _, _, _ -> done.countDown(); true }
            prepare()
        }
        player = mp
        mp.start()
        done.await(2, TimeUnit.MINUTES)
        runCatching { mp.release() }
        player = null
        return true
    }

    private fun speakWithPhoneVoice(text: String, gen: Int) {
        val engine = tts ?: return
        // the engine may still be starting
        repeat(30) { if (!ttsReady) Thread.sleep(100) }
        if (!ttsReady || gen != generation.get()) return
        val done = CountDownLatch(1)
        current = done
        if (gen != generation.get()) return
        val id = "ira-$gen-${text.hashCode()}"
        engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { if (utteranceId == id) done.countDown() }
            @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) { done.countDown() }
        })
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        done.await(2, TimeUnit.MINUTES)
    }
}
