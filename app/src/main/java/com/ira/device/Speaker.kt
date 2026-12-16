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
    private val queue = LinkedBlockingQueue<Pair<Int, String>>()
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
        queue.put(generation.get() to clean)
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
            val (gen, text) = queue.take()
            if (gen == generation.get()) {
                val context = appContext ?: continue
                val played = runCatching { playNatural(context, text, gen) }.getOrDefault(false)
                if (!played && gen == generation.get()) speakWithPhoneVoice(text, gen)
            }
            if (queue.isEmpty()) speaking = false
        }
    }

    /** IRA's voice from the brain. False when it isn't available, so the phone's voice is used. */
    private fun playNatural(context: Context, text: String, gen: Int): Boolean {
        val settings = DeviceSettings(context)
        if (!settings.isPaired) return false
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
        if (audio == null) return false
        if (audio.isEmpty() || gen != generation.get()) return gen != generation.get()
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
