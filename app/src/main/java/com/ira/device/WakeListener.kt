package com.ira.device

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.math.sqrt

/**
 * Hands-free "IRA", fully on the phone with Vosk (offline speech recognition, Apache 2.0).
 *
 * Android's own speech service is made for one question after a button press: used as an always-on
 * listener it misses the start of speech and, on some phones, returns nothing unless told to stop.
 * This listener reads the microphone itself and runs two Vosk recognizers on the same audio:
 *  - a wake recognizer that only knows "IRA" (plus "[unk]" for everything else), and
 *  - a full recognizer that writes down the question.
 * When the wake recognizer hears "IRA", the words the full recognizer heard after it are the command
 * ("IRA, what's the time?" in one breath works). "IRA" alone gets [Events.onWakeOnly]. During a
 * follow-up window (after IRA answers) anything said is a command. Nothing leaves the phone.
 */
class WakeListener(private val context: Context) {
    interface Events {
        /** "IRA" was heard: show that IRA is listening. */
        fun onAwake()
        /** The words after "IRA" (or anything said during a follow-up). */
        fun onCommand(text: String)
        /** "IRA" alone, nothing after it. */
        fun onWakeOnly()
        /** The microphone level, 0 to 1. */
        fun onLevel(level: Float)
        /** Getting ready (unpacking the model the first time) or a problem. */
        fun onStatus(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var thread: Thread? = null

    @Synchronized
    fun start(events: Events, followUp: () -> Boolean) {
        if (running) return
        running = true
        thread = Thread({ run(events, followUp) }, "ira-wake").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        running = false
        thread?.join(1500)
        thread = null
    }

    @SuppressLint("MissingPermission")  // started only once RECORD_AUDIO is granted
    private fun run(events: Events, followUp: () -> Boolean) {
        val model = try {
            loadModel { message -> main.post { events.onStatus(message) } }
        } catch (e: Exception) {
            Log.e(TAG, "wake model failed", e)
            main.post { events.onStatus("Hands-free couldn't start: ${e.message}") }
            running = false
            return
        }
        val rate = 16000
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, rate))  // at least 0.5 s of buffer
        val wake = Recognizer(model, rate.toFloat(), WAKE_GRAMMAR).apply { setWords(true) }
        val full = Recognizer(model, rate.toFloat()).apply { setWords(true) }
        try {
            if (record.state != AudioRecord.STATE_INITIALIZED) error("the microphone is busy")
            record.startRecording()
            main.post { events.onStatus("") }
            Log.d(TAG, "listening for IRA")
            val buffer = ByteArray(3200)  // 0.1 s
            var samples = 0L
            var lastLevelAt = 0L
            var peak = 0f
            wakeEnd = -1.0; awakeAt = 0L; usedUntil = 0.0
            sentenceStartedAt = 0L; followAtStart = false; lastPartial = ""; partialChangedAt = 0L
            while (running) {
                val n = record.read(buffer, 0, buffer.size)
                if (n <= 0) continue
                samples += n / 2
                val now = System.currentTimeMillis()
                val l = level(buffer, n)
                if (l > peak) peak = l
                if (now - lastLevelAt > 70) { lastLevelAt = now; main.post { events.onLevel(l) } }

                // 1. the wake recognizer: did "IRA" just come?
                val wakeFinal = wake.acceptWaveForm(buffer, n)
                val wakeJson = JSONObject(if (wakeFinal) wake.result else wake.partialResult)
                if (wakeFinal) {
                    val words = wakeJson.optJSONArray("result")
                    if (words != null) for (i in 0 until words.length()) {
                        val w = words.getJSONObject(i)
                        if (w.optString("word") == "ira" && w.optDouble("start") >= usedUntil) wakeEnd = w.optDouble("end")
                    }
                } else if (wakeEnd < 0 && wakeJson.optString("partial").split(" ").contains("ira")) {
                    wakeEnd = samples / rate.toDouble() - 0.8  // refined when the final result comes
                }
                if (wakeEnd >= 0 && awakeAt == 0L) { awakeAt = now; Log.d(TAG, "heard IRA"); main.post { events.onAwake() } }

                // 2. the full recognizer: a sentence ended? With background noise it may never hear the
                // silence that ends one, so after "IRA" the words count as finished once they stop
                // changing for a second (getFinalResult ends the sentence there).
                val ended = full.acceptWaveForm(buffer, n)
                var result: JSONObject? = if (ended) JSONObject(full.result) else null
                if (!ended) {
                    val partial = JSONObject(full.partialResult).optString("partial")
                    if (partial.isNotEmpty() && sentenceStartedAt == 0L) { sentenceStartedAt = now; followAtStart = followUp() }
                    if (partial != lastPartial) { lastPartial = partial; partialChangedAt = now }
                    val settled = partial.isNotEmpty() && now - partialChangedAt > 1000
                    if (wakeEnd >= 0 && (settled || (partial.isNotEmpty() && now - awakeAt > 7000))) result = JSONObject(full.finalResult)
                }
                if (result != null) {
                    val (text, _) = words(result, if (wakeEnd >= 0) wakeEnd - 0.05 else 0.0)
                    // a follow-up counts if it started inside the window, even if it ends after it
                    val following = followAtStart || followUp()
                    Log.d(TAG, "sentence: \"$text\" awake=${wakeEnd >= 0} followUp=$following peak=${"%.2f".format(peak)}")
                    peak = 0f
                    sentenceStartedAt = 0L; followAtStart = false; lastPartial = ""
                    when {
                        wakeEnd >= 0 && text.isNotEmpty() -> { reset(samples / rate.toDouble()); main.post { events.onCommand(text) } }
                        wakeEnd < 0 && following && text.isNotEmpty() -> main.post { events.onCommand(text) }
                    }
                }
                // "IRA" and then nothing: answer "Yes?"
                if (awakeAt != 0L && now - awakeAt > 4000 && lastPartial.isEmpty()) { reset(samples / rate.toDouble()); main.post { events.onWakeOnly() } }
            }
        } catch (e: Exception) {
            Log.e(TAG, "listening failed", e)
            main.post { events.onStatus("Hands-free stopped: ${e.message}") }
        } finally {
            runCatching { record.stop() }
            record.release()
            wake.close()
            full.close()
            Log.d(TAG, "stopped listening")
        }
    }

    // The loop's wake state (used only by the listening thread).
    private var wakeEnd = -1.0     // stream time (s) where the last "IRA" ended; -1 = not awake
    private var awakeAt = 0L       // when "IRA" was heard (wall clock); 0 = not awake
    private var usedUntil = 0.0    // audio before this (s) was already handled: its "IRA" can't wake again
    private var sentenceStartedAt = 0L   // when the current sentence's first words came (wall clock)
    private var followAtStart = false    // the follow-up window was open when it started
    private var lastPartial = ""
    private var partialChangedAt = 0L
    private fun reset(streamTime: Double) { wakeEnd = -1.0; awakeAt = 0L; usedUntil = streamTime }

    companion object {
        private const val TAG = "IRA-wake"
        const val MODEL_NAME = "vosk-model-small-en-in-0.4"
        // Only "IRA" and its greetings; "[unk]" soaks up every other word.
        const val WAKE_GRAMMAR = """["ira", "hey ira", "okay ira", "hi ira", "[unk]"]"""

        @Volatile private var model: Model? = null

        /** The words of a Vosk result that start at or after [from] seconds, and where the result ends (-1 if empty). */
        fun words(result: JSONObject, from: Double): Pair<String, Double> {
            val list = result.optJSONArray("result") ?: return "" to -1.0
            val kept = mutableListOf<String>()
            var end = -1.0
            for (i in 0 until list.length()) {
                val w = list.getJSONObject(i)
                end = w.optDouble("end", end)
                if (w.optDouble("start") >= from && w.optString("word") !in setOf("ira", "hey", "okay", "[unk]")) kept += w.optString("word")
            }
            return kept.joinToString(" ") to end
        }

        /** The 0..1 loudness of 16-bit PCM audio, for the core's waveform. */
        fun level(pcm: ByteArray, length: Int): Float {
            var sum = 0.0
            var count = 0
            var i = 0
            while (i + 1 < length) {
                val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toDouble()
                sum += s * s; count++; i += 2
            }
            if (count == 0) return 0f
            val rms = sqrt(sum / count) / 32768.0
            return (rms * 8).coerceIn(0.0, 1.0).toFloat()
        }

        /** Unpacks the bundled model the first time (about 56 MB), then loads it once per app run. */
        @Synchronized
        fun loadModel(status: (String) -> Unit): Model {
            model?.let { return it }
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            val root = File(context0!!.filesDir, "vosk")
            val dir = File(root, MODEL_NAME)
            if (!File(dir, "am/final.mdl").exists()) {
                status("Getting ready to hear \"IRA\" (first time only)…")
                root.deleteRecursively()
                root.mkdirs()
                ZipInputStream(context0!!.assets.open("vosk-model.zip")).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val out = File(root, entry.name).canonicalFile
                        require(out.path.startsWith(root.canonicalPath)) { "bad model file" }
                        if (entry.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { zip.copyTo(it) } }
                    }
                }
            }
            return Model(dir.absolutePath).also { model = it }
        }

        @Volatile internal var context0: Context? = null
    }

    init { context0 = context.applicationContext }
}
