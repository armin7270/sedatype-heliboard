package ir.tipstopnetwork.sedatype.speech

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import ir.tipstopnetwork.sedatype.ime.KbSettings
import ir.tipstopnetwork.sedatype.ime.WhisperSetting
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Recording front-end shared by the buffer-based engines (v0.4).
 * Records 16 kHz mono PCM into memory (little-endian shorts); the
 * caller converts to a FloatArray when recording stops. Dictation
 * bursts are short, so an in-memory buffer is fine (hard cap 180 s).
 */
class AudioBufferRecorder {

    private val recording = AtomicBoolean(false)
    @Volatile private var recorder: AudioRecord? = null

    // v0.9.28 «حالت نجوا» state of the last recording.
    @Volatile var whisperActive = false
        private set
    @Volatile var whisperLogFragment = "whisper=off avgRmsDb=-99 maxGain=1.0"
        private set

    fun stop() {
        recording.set(false)
    }

    /** Blocking record loop; returns the captured samples. */
    @SuppressLint("MissingPermission") // caller checks RECORD_AUDIO first
    fun record(
        whisperSetting: WhisperSetting = WhisperSetting.OFF,
        onWhisperActivated: () -> Unit = {}
    ): FloatArray {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return FloatArray(0)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf * 4, sampleRate * 2)
        )
        recorder = rec
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return FloatArray(0)
        }
        val pcm = ByteArrayOutputStream()
        val buf = ShortArray(1600)
        val floatBuf = FloatArray(1600)
        // v0.9.28: quiet-voice detection + AGC on the way in,
        // so buffered packs (Shenava-only / whisper.cpp) hear
        // soft speech at normal level too.
        val quietVoice = QuietVoiceProcessor(whisperSetting) {
            whisperActive = true
            onWhisperActivated()
        }
        whisperActive = quietVoice.active
        if (quietVoice.active) onWhisperActivated()
        // 180 s hard cap, ENFORCED by the loop condition below: at
        // the cap the loop exits cleanly and the caller transcribes
        // whatever was captured (verified v0.4.1).
        val maxSamples = sampleRate * 180
        var total = 0
        recording.set(true)
        try {
            rec.startRecording()
            while (recording.get() && total < maxSamples) {
                val read = rec.read(buf, 0, buf.size)
                if (read > 0) {
                    quietVoice.process(buf, read, floatBuf)
                    whisperActive = quietVoice.active
                    for (i in 0 until read) {
                        val v = (floatBuf[i] * 32768.0f).toInt()
                            .coerceIn(-32768, 32767)
                        pcm.write(v and 0xFF)
                        pcm.write((v shr 8) and 0xFF)
                    }
                    total += read
                } else if (read < 0) {
                    break
                }
            }
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
            recorder = null
            recording.set(false)
        }
        whisperLogFragment = quietVoice.logFragment()
        val bytes = pcm.toByteArray()
        val out = FloatArray(bytes.size / 2)
        for (i in out.indices) {
            val v = (bytes[i * 2].toInt() and 0xFF) or (bytes[i * 2 + 1].toInt() shl 8)
            out[i] = v.toShort() / 32768.0f
        }
        return out
    }
}

/** Base class: record → transcribe buffer on a worker → final result. */
abstract class BufferSpeechEngine(context: Context) : SpeechEngine {

    protected val appContext: Context = context.applicationContext
    protected val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "SedaType-BufASR") }

    @Volatile override var state: SpeechEngine.State = SpeechEngine.State.READY
        protected set
    @Volatile override var lastError: String? = null
        protected set

    @Volatile protected var listener: SpeechEngine.Listener? = null
    protected val recorder = AudioBufferRecorder()
    @Volatile private var sessionActive = false
    @Volatile private var guardToken = 0

    protected abstract fun transcribe(samples: FloatArray): String?
    protected open fun readyCheck(): String? = null // returns error if not usable

    override fun startListening(listener: SpeechEngine.Listener, english: Boolean) {
        this.listener = listener
        val err = readyCheck()
        if (err != null) {
            state = SpeechEngine.State.ERROR
            listener.onStateChanged(state)
            listener.onError(err)
            return
        }
        if (sessionActive) return
        guardToken = EngineSessionGuard.tryAcquireToken()
        if (guardToken == 0) {
            state = SpeechEngine.State.ERROR
            listener.onStateChanged(state)
            listener.onError(EngineSessionGuard.BUSY_MESSAGE)
            return
        }
        sessionActive = true
        try {
            worker.execute {
            try {
                state = SpeechEngine.State.LISTENING
                listener.onStateChanged(state)
                val samples = recorder.record(
                    KbSettings.getWhisperSetting(appContext)
                ) {
                    ErrLog.log(
                        appContext, "whisper",
                        "whisper=on langLock=fa"
                    )
                    listener.onWhisperModeChanged(true)
                }
                ErrLog.log(
                    appContext, "stream",
                    "stream buffered: " + recorder.whisperLogFragment +
                        " langLock=fa"
                )
                if (samples.size < 1600) { // < 0.1 s: treat as no speech
                    state = SpeechEngine.State.READY
                    listener.onStateChanged(state)
                    listener.onError("صدایی تشخیص داده نشد — دوباره تلاش کنید")
                } else {
                    onProcessingStart(listener)
                    val text = transcribe(samples)?.trim().orEmpty()
                    state = SpeechEngine.State.READY
                    listener.onStateChanged(state)
                    if (text.isEmpty()) {
                        listener.onError("صدایی تشخیص داده نشد — دوباره تلاش کنید")
                    } else {
                        listener.onFinalResult(text)
                    }
                }
            } catch (e: SecurityException) {
                fail("مجوز میکروفون داده نشده است")
            } catch (e: Exception) {
                fail(e.message ?: "خطای موتور گفتار")
            } finally {
                sessionActive = false
                EngineSessionGuard.release(guardToken)
                guardToken = 0
            }
            }
        } catch (e: Exception) { // worker already shut down (released)
            sessionActive = false
            EngineSessionGuard.release(guardToken)
                guardToken = 0
        }
    }

    protected open fun onProcessingStart(listener: SpeechEngine.Listener) {}

    /** Runs on the worker AFTER all queued session work has drained. */
    protected open fun onWorkerDrained() {}

    protected fun fail(message: String) {
        lastError = message
        state = SpeechEngine.State.ERROR
        listener?.onStateChanged(state)
        listener?.onError(message)
    }

    override fun stopListening() {
        recorder.stop()
    }

    override fun release() {
        recorder.stop()
        // Close ordering (v0.4.1): stop flag first, then the drain
        // hook runs ON the worker after in-flight transcription
        // finishes — native handles are closed there, never from the
        // caller's thread while a session might still use them.
        runCatching { worker.execute { runCatching { onWorkerDrained() } } }
        worker.shutdown()
    }
}

/**
 * Single-pack buffered engine — since v0.8 this serves ONLY the
 * whisper.cpp packs (givia / Nava): whisper needs the whole
 * utterance and cannot stream. The sherpa-onnx and Vosk packs moved
 * to the live engines in StreamingEngines.kt.
 */
class RecordedBufferEngine(context: Context, private val packId: String) :
    BufferSpeechEngine(context) {

    override fun isModelDownloaded(): Boolean =
        Packs.isReady(appContext, Packs.byId(packId))

    override fun readyCheck(): String? =
        if (isModelDownloaded()) null else "پکیج این موتور دانلود نشده است"

    override fun transcribe(samples: FloatArray): String? =
        PackTranscribers.transcribe(
            appContext, Packs.byId(packId), samples,
            whisper = recorder.whisperActive
        )

    override fun onWorkerDrained() {
        // v0.9.38: Shenava stays warm across sessions (idle /
        // trim eviction in PackTranscribers); whisper packs
        // still release their context at drain.
        if (packId != Packs.ID_SHENAVA) {
            PackTranscribers.closePack(packId)
        }
    }
}
