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
        /** It sounded like "IRA" for a moment, but it wasn't. */
        fun onAsleep() {}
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
            var lastLevelAt = 0L
            var peak = 0f
            val wakeWords = mutableListOf<Word>()   // this sentence, as the "IRA"-only recognizer heard it
            val fullWords = mutableListOf<Word>()   // this sentence, as the full recognizer heard it
            var hinted = false                       // "IRA" may be coming: the core turns green
            var sentenceStartedAt = 0L
            var followAtStart = false
            var lastPartial = ""
            var partialChangedAt = 0L
            // Battery: speech recognition is the expensive part, so in a quiet room nothing is
            // recognized at all. The last 0.6 s is kept, so the start of "IRA" isn't lost.
            val preRoll = ArrayDeque<ByteArray>()
            var quietSince = 0L
            var resting = false
            while (running) {
                val n = record.read(buffer, 0, buffer.size)
                if (n <= 0) continue
                val now = System.currentTimeMillis()
                val l = level(buffer, n)
                if (l > peak) peak = l
                if (now - lastLevelAt > 70) { lastLevelAt = now; main.post { events.onLevel(l) } }

                if (l >= QUIET_LEVEL) quietSince = 0L else if (quietSince == 0L) quietSince = now
                val midSentence = hinted || lastPartial.isNotEmpty() || wakeWords.isNotEmpty() || fullWords.isNotEmpty()
                if (quietSince != 0L && now - quietSince > 1500 && !midSentence && !followUp()) {
                    if (!resting) { resting = true; Log.d(TAG, "quiet: resting") }
                    preRoll.addLast(buffer.copyOf(n))
                    if (preRoll.size > 6) preRoll.removeFirst()
                    continue
                }
                if (resting) {
                    resting = false
                    Log.d(TAG, "sound: listening again")
                    for (chunk in preRoll) {
                        if (wake.acceptWaveForm(chunk, chunk.size)) wakeWords += parse(JSONObject(wake.result))
                        if (full.acceptWaveForm(chunk, chunk.size)) fullWords += parse(JSONObject(full.result))
                    }
                    preRoll.clear()
                }

                if (wake.acceptWaveForm(buffer, n)) wakeWords += parse(JSONObject(wake.result))
                else if (!hinted && JSONObject(wake.partialResult).optString("partial").split(" ").contains("ira")) {
                    hinted = true; main.post { events.onAwake() }
                }
                // A sentence ends at a pause, or (with background noise, which hides pauses) once its
                // words stop changing for a second; then both recognizers are read out together.
                var ended = full.acceptWaveForm(buffer, n)
                if (ended) fullWords += parse(JSONObject(full.result))
                else {
                    val partial = JSONObject(full.partialResult).optString("partial")
                    if (partial.isNotEmpty() && sentenceStartedAt == 0L) { sentenceStartedAt = now; followAtStart = followUp() }
                    if (partial != lastPartial) { lastPartial = partial; partialChangedAt = now }
                    if (partial.isNotEmpty() && (now - partialChangedAt > 1000 || now - sentenceStartedAt > 8000)) {
                        fullWords += parse(JSONObject(full.finalResult)); ended = true
                    }
                }
                if (!ended) continue
                wakeWords += parse(JSONObject(wake.finalResult))
                val command = decide(wakeWords, fullWords)
                val text = fullWords.joinToString(" ") { it.word }
                val following = followAtStart || followUp()
                Log.d(TAG, "sentence: \"$text\" -> ${command?.let { "IRA: \"$it\"" } ?: "not for IRA"} followUp=$following peak=${"%.2f".format(peak)}")
                when {
                    command != null && command.isNotEmpty() -> main.post { events.onCommand(command) }
                    command != null -> main.post { events.onWakeOnly() }
                    // a follow-up needs a real sentence: two words or more, or yes / no / stop
                    following && (text.split(" ").count { it.isNotBlank() } >= 2 || WakeWord.isYes(text) || WakeWord.isNo(text) || WakeWord.isStop(text)) ->
                        main.post { events.onCommand(text) }
                    hinted -> main.post { events.onAsleep() }
                }
                wakeWords.clear(); fullWords.clear(); hinted = false; peak = 0f
                sentenceStartedAt = 0L; followAtStart = false; lastPartial = ""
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

    companion object {
        private const val TAG = "IRA-wake"
        /** Below this microphone level (see [level]) the room counts as quiet. */
        const val QUIET_LEVEL = 0.06f
        const val MODEL_NAME = "vosk-model-small-en-in-0.4"
        // Only "IRA" and its greetings; "[unk]" soaks up every other word.
        const val WAKE_GRAMMAR = """["ira", "hey ira", "okay ira", "hi ira", "[unk]"]"""

        /** One recognized word and when it was said (seconds from the start of listening). */
        data class Word(val word: String, val start: Double, val end: Double)

        private val GREETINGS = setOf("hey", "hi", "okay", "ok", "hello")
        // What the full model writes for "IRA" itself (measured on Indian voices).
        private val IRA_LIKE = setOf("ira", "sera", "either", "iraq", "iran", "era", "eera", "aira", "ayra", "hira", "i", "a",
            "the", "are", "eye", "ra", "air", "her", "error", "iris", "hey", "hi", "okay", "ok")

        fun parse(result: JSONObject): List<Word> {
            val list = result.optJSONArray("result") ?: return emptyList()
            return (0 until list.length()).map { i -> list.getJSONObject(i).let { Word(it.optString("word"), it.optDouble("start"), it.optDouble("end")) } }
        }

        /**
         * Whether a sentence was said to IRA: the command after "IRA" ("" for "IRA" alone), or null.
         * Strict, so ordinary talk never wakes it (checked on 20 recordings, 20 right):
         * "IRA" must start the sentence (a greeting may come first), and where the "IRA"-only
         * recognizer heard it, the full recognizer must not have heard an ordinary word ("Rishu",
         * "Hira", "era" in the middle of a sentence).
         */
        fun decide(wake: List<Word>, full: List<Word>): String? {
            val ira = wake.firstOrNull { it.word == "ira" } ?: return null
            if (full.any { it.end <= ira.start + 0.05 && it.word !in GREETINGS }) return null
            if (full.any { it.start < ira.end - 0.05 && it.end > ira.start + 0.05 && it.word !in IRA_LIKE }) return null
            return full.filter { it.start >= ira.end - 0.05 && !(it.word in IRA_LIKE && it.start < ira.end + 0.3) }
                .joinToString(" ") { it.word }
        }

        @Volatile private var model: Model? = null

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
