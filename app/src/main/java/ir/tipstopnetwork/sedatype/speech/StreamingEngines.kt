package ir.tipstopnetwork.sedatype.speech

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import ir.tipstopnetwork.sedatype.ime.KbSettings
import com.k2fsa.sherpa.onnx.OnlineStream
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TRUE LIVE streaming engines (v0.8).
 *
 * Armin's verdict on v0.7: the record-then-transcribe path (and the
 * 3-engine ensemble) is far too slow — he wants to SPEAK AND SEE THE
 * TEXT TYPED INSTANTLY. So the sherpa-onnx and Vosk packs now stream:
 * microphone audio is fed to the recognizer WHILE recording, partial
 * hypotheses are emitted continuously (the IME renders them as
 * composing text), and endpoints finalize segments on the fly.
 *
 * The whisper.cpp packs cannot stream and keep the buffered engine;
 * their pack notes say so explicitly.
 *
 * [StreamingSpeechEngine] is the shared skeleton — AudioRecord loop,
 * acoustic effects, session guard, main conventions — modeled on
 * [TinyAsrSpeechEngine]. Concrete engines only implement the
 * recognizer-specific open/feed/finish/close steps, all on the
 * engine's single worker thread.
 */
abstract class StreamingSpeechEngine(context: Context) : SpeechEngine, SegmentRestartable {

    protected val appContext: Context = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SedaType-StreamASR")
    }

    @Volatile override var state: SpeechEngine.State = SpeechEngine.State.READY
        protected set
    @Volatile override var lastError: String? = null
        protected set

    @Volatile protected var listener: SpeechEngine.Listener? = null
    private val listening = AtomicBoolean(false)
    @Volatile private var guardToken = 0
    private val audioEffects = ArrayList<android.media.audiofx.AudioEffect>(3)
    // v0.9.3 re-baseline request (see SegmentRestartable): set from
    // any thread, consumed by the record loop on the worker.
    private val rebaselineRequested = AtomicBoolean(false)

    override fun restartSegment() {
        if (listening.get()) rebaselineRequested.set(true)
    }

    /** Human tag for ErrLog lines (pack id). */
    protected abstract fun sessionTag(): String

    /** Fast caller-thread check: error message if the pack is unusable, else null. */
    protected abstract fun readyCheck(): String?

    /** Create recognizer/stream on the worker. Error message or null. */
    protected abstract fun openSession(): String?

    /**
     * Feed one audio chunk (floats in [-1,1]) on the worker. Returns
     * the FULL display text (committed segments + live segment) when
     * it changed, or null when there is nothing new to show.
     */
    protected abstract fun feed(samples: FloatArray, count: Int): String?

    /** Finalize after the record loop stops; full final text or null. Worker thread. */
    protected abstract fun finishSession(): String?

    /**
     * Release native session handles. Worker thread, after the
     * session has drained. MUST be idempotent (may run twice: once
     * from the session's finally, once from release()).
     */
    protected abstract fun closeSession()

    /**
     * v0.9.3: throw away the current segment (live hypothesis AND
     * any segments committed inside this session) and start a fresh
     * one, keeping the recorder and recognizer model alive. Worker
     * thread. The discarded text is gone for good — that is the
     * point: it can never be re-emitted by a later partial.
     */
    protected abstract fun recycleSession()

    override fun startListening(listener: SpeechEngine.Listener, english: Boolean) {
        this.listener = listener
        rebaselineRequested.set(false)
        val err = readyCheck()
        if (err != null) {
            state = SpeechEngine.State.ERROR
            listener.onStateChanged(state)
            listener.onError(err)
            return
        }
        if (!listening.compareAndSet(false, true)) return
        guardToken = EngineSessionGuard.tryAcquireToken()
        if (guardToken == 0) {
            listening.set(false)
            fail(EngineSessionGuard.BUSY_MESSAGE)
            return
        }
        try {
            worker.execute { runSession() }
        } catch (e: Exception) { // engine already released
            EngineSessionGuard.release(guardToken)
            guardToken = 0
            listening.set(false)
        }
    }

    @SuppressLint("MissingPermission") // caller checks RECORD_AUDIO first
    private fun runSession() {
        var recorder: AudioRecord? = null
        try {
            openSession()?.let { msg ->
                fail(msg)
                return
            }
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                fail("بافر میکروفون در دسترس نیست")
                return
            }
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 4, sampleRate * 2)
            )
            attachEffects(rec.audioSessionId)
            recorder = rec
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                fail("میکروفون در دسترس نیست")
                rec.release()
                recorder = null
                return
            }

            state = SpeechEngine.State.LISTENING
            listener?.onStateChanged(state)
            ErrLog.log(appContext, "engine", "شروع استریم زنده: ${sessionTag()}")

            val chunk = 1600 // 100 ms @ 16 kHz
            val shortBuf = ShortArray(chunk)
            val floatBuf = FloatArray(chunk)
            // v0.9.28 «حالت نجوا» for the streaming packs too
            // (sherpa-online / Vosk are Persian-only models —
            // the language lock already holds by construction,
            // and ModeSpeechEngine filters their text anyway).
            val quietVoice = QuietVoiceProcessor(
                KbSettings.getWhisperSetting(appContext)
            ) {
                ErrLog.log(
                    appContext, "whisper", "whisper=on reason=auto langLock=fa"
                )
                listener?.onWhisperModeChanged(true)
            }
            if (quietVoice.active) {
                ErrLog.log(
                    appContext, "whisper",
                    "whisper=on reason=setting langLock=fa"
                )
                listener?.onWhisperModeChanged(true)
            }
            var lastSent = ""
            var lastSentAt = 0L
            // v0.9.2 pipeline accounting: every chunk is fed (the
            // decode loop can never drop audio — the recorder buffer
            // plus back-to-back reads drain any backlog), partials
            // are emitted only on change with a 90 ms floor, and
            // displays skipped by the throttle are counted as
            // coalesced (the newest one is always posted next).
            var chunks = 0
            var coalesced = 0
            var feedTotalMs = 0L

            rec.startRecording()
            // Same 5-minute soft cap as the tinyasr engine.
            val deadlineMs = SystemClock.elapsedRealtime() + 5 * 60_000L
            while (listening.get()) {
                if (SystemClock.elapsedRealtime() >= deadlineMs) break
                // v0.9.3 re-baseline: the user edited the composing
                // text mid-dictation. Recycle the recognizer stream
                // and reset the display bookkeeping; the forced
                // empty partial marks the fresh baseline.
                if (rebaselineRequested.getAndSet(false)) {
                    runCatching { recycleSession() }
                    lastSent = ""
                    lastSentAt = SystemClock.elapsedRealtime()
                    listener?.onPartialResult("")
                }
                val read = rec.read(shortBuf, 0, shortBuf.size)
                if (read > 0) {
                    quietVoice.process(shortBuf, read, floatBuf)
                    chunks++
                    val feedT0 = SystemClock.elapsedRealtime()
                    val display = runCatching { feed(floatBuf, read) }.getOrNull()
                    feedTotalMs += SystemClock.elapsedRealtime() - feedT0
                    if (display != null && display != lastSent) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastSentAt >= 90L) {
                            listener?.onPartialResult(display)
                            lastSent = display
                            lastSentAt = now
                        } else {
                            coalesced++
                        }
                    }
                } else if (read < 0) {
                    break
                }
            }
            try { rec.stop() } catch (_: Exception) {}
            rec.release(); recorder = null
            releaseEffects()

            val finalText = runCatching { finishSession() }.getOrNull()?.trim().orEmpty()
            // v0.9.2 one-line session summary (diagnostics screen).
            ErrLog.log(
                appContext, "stream",
                "stream ${sessionTag()}: chunks=$chunks coalesced=$coalesced " +
                    "avgPartialLatencyMs=${if (chunks > 0) feedTotalMs / chunks else 0} " +
                    quietVoice.logFragment() + " langLock=fa"
            )
            state = SpeechEngine.State.READY
            listener?.onStateChanged(state)
            if (finalText.isEmpty()) {
                listener?.onError("صدایی تشخیص داده نشد — دوباره تلاش کنید")
            } else {
                listener?.onFinalResult(finalText)
            }
        } catch (e: SecurityException) {
            fail("مجوز میکروفون داده نشده است")
        } catch (e: Exception) {
            fail(e.message ?: "خطای موتور گفتار")
        } finally {
            try { recorder?.release() } catch (_: Exception) {}
            releaseEffects()
            runCatching { closeSession() }
            listening.set(false)
            EngineSessionGuard.release(guardToken)
            guardToken = 0
            ErrLog.log(appContext, "engine", "پایان استریم: ${sessionTag()}")
        }
    }

    // Same acoustic front-end as the tinyasr engine (NS / AGC / AEC
    // when the device offers them; silent fallback otherwise).
    private fun attachEffects(sessionId: Int) {
        releaseEffects()
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(sessionId)?.let { it.enabled = true; audioEffects.add(it) }
            }
        }
        runCatching {
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(sessionId)?.let { it.enabled = true; audioEffects.add(it) }
            }
        }
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(sessionId)?.let { it.enabled = true; audioEffects.add(it) }
            }
        }
    }

    private fun releaseEffects() {
        for (fx in audioEffects) runCatching { fx.release() }
        audioEffects.clear()
    }

    protected fun fail(message: String) {
        lastError = message
        state = SpeechEngine.State.ERROR
        listener?.onStateChanged(state)
        listener?.onError(message)
    }

    override fun stopListening() {
        listening.set(false)
    }

    override fun release() {
        stopListening()
        // Native closes are deferred onto the owning worker (after
        // the in-flight session drains) — never from the caller
        // thread (v0.4.1 close ordering).
        runCatching { worker.execute { runCatching { closeSession() } } }
        worker.shutdown()
    }
}

// =====================================================================
// sherpa-onnx streaming — Shenava-Koochik (RNNT) + Nemotron (NeMo)
// =====================================================================

/**
 * Only TRUE streaming sherpa exports run through the sherpa-onnx
 * [OnlineRecognizer] here (modelType "nemo_transducer", see
 * [PackTranscribers]):
 *  - v0.9.6: Shenava-Koochik RNNT is NOT one of them — its author
 *    exported it full-context (att_context [-1,-1]) for the OFFLINE
 *    recognizer; routing it here aborted the native layer and
 *    force-closed the IME. It now runs via RecordedBufferEngine /
 *    OfflineRecognizer.
 *  - Nemotron's export is a streaming NeMo transducer
 *    (1120 ms chunks); OnlineRecognizer drives its chunking
 *    internally, we just feed 100 ms slices.
 * Endpoint detection (recognizer defaults: ~2.4 s / ~1.2 s trailing
 * silence, 20 s utterance cap) commits each finished segment and
 * resets the stream, exactly like the tinyasr engine's VAD commits.
 */
class StreamingSherpaEngine(context: Context, private val packId: String) :
    StreamingSpeechEngine(context) {

    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    private val committed = StringBuilder()

    override fun sessionTag(): String = packId

    override fun isModelDownloaded(): Boolean =
        Packs.isReady(appContext, Packs.byId(packId))

    override fun readyCheck(): String? =
        if (isModelDownloaded()) null else "پکیج این موتور دانلود نشده است"

    override fun openSession(): String? {
        val def = Packs.byId(packId)
        // v0.9.6: Shenava is an OFFLINE model — never open it here.
        if (packId == Packs.ID_SHENAVA) {
            return "شنوا مدل آفلاین است و از مسیر خودش اجرا می‌شود"
        }
        recognizer = PackTranscribers.sherpaOnlineRecognizer(appContext, def)
            ?: return "بارگذاری مدل ${def.nameFa} ناموفق بود"
        stream = recognizer!!.createStream()
        committed.setLength(0)
        return null
    }

    override fun feed(samples: FloatArray, count: Int): String? {
        val rec = recognizer ?: return null
        val st = stream ?: return null
        st.acceptWaveform(
            if (count == samples.size) samples else samples.copyOf(count), 16000
        )
        while (rec.isReady(st)) rec.decode(st)
        val segment = rec.getResult(st).text.trim()
        if (rec.isEndpoint(st)) {
            if (segment.isNotEmpty()) appendSegment(segment)
            rec.reset(st)
            return displayText("")
        }
        return displayText(segment)
    }

    override fun finishSession(): String? {
        val rec = recognizer ?: return committedText()
        val st = stream ?: return committedText()
        st.inputFinished()
        while (rec.isReady(st)) rec.decode(st)
        val segment = rec.getResult(st).text.trim()
        if (segment.isNotEmpty()) appendSegment(segment)
        return committedText()
    }

    override fun closeSession() {
        runCatching { stream?.release() }
        stream = null
        recognizer = null
        PackTranscribers.closePack(packId)
    }

    override fun recycleSession() {
        // The live stream's hypothesis dies with the stream, and
        // this session's committed segments are forgotten.
        runCatching { stream?.release() }
        stream = recognizer?.createStream()
        committed.setLength(0)
    }

    private fun appendSegment(text: String) {
        if (committed.isNotEmpty() && !committed.endsWith(" ")) committed.append(' ')
        committed.append(text)
    }

    private fun committedText(): String? =
        committed.toString().trim().ifEmpty { null }

    private fun displayText(segment: String): String {
        val c = committed.toString().trim()
        return when {
            c.isEmpty() -> segment
            segment.isEmpty() -> c
            else -> "$c $segment"
        }
    }
}

// =====================================================================
// Vosk streaming
// =====================================================================

/**
 * Vosk's [org.vosk.Recognizer] is incremental by design:
 * acceptWaveForm returns true when an utterance endpoint is reached
 * (then getResult holds the segment), and getPartialResult exposes
 * the live hypothesis between endpoints. Same commit-on-endpoint
 * shape as the sherpa engine.
 */
class StreamingVoskEngine(context: Context) : StreamingSpeechEngine(context) {

    private var recognizer: org.vosk.Recognizer? = null
    private val committed = StringBuilder()

    override fun sessionTag(): String = Packs.ID_VOSK

    override fun isModelDownloaded(): Boolean =
        Packs.isReady(appContext, Packs.byId(Packs.ID_VOSK))

    override fun readyCheck(): String? =
        if (isModelDownloaded()) null else "پکیج این موتور دانلود نشده است"

    override fun openSession(): String? {
        val model = PackTranscribers.voskModel(appContext)
            ?: return "بارگذاری مدل واسک ناموفق بود"
        recognizer = org.vosk.Recognizer(model, 16000.0f)
        committed.setLength(0)
        return null
    }

    override fun feed(samples: FloatArray, count: Int): String? {
        val rec = recognizer ?: return null
        // Vosk consumes little-endian 16-bit PCM bytes.
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = (samples[i] * 32767.0f).toInt().coerceIn(-32768, 32767)
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val endpoint = rec.acceptWaveForm(bytes, bytes.size)
        return if (endpoint) {
            val text = JSONObject(rec.getResult()).optString("text").trim()
            if (text.isNotEmpty()) appendSegment(text)
            displayText("")
        } else {
            val partial = JSONObject(rec.getPartialResult()).optString("partial").trim()
            displayText(partial)
        }
    }

    override fun finishSession(): String? {
        val rec = recognizer ?: return committedText()
        val text = JSONObject(rec.getFinalResult()).optString("text").trim()
        if (text.isNotEmpty()) appendSegment(text)
        return committedText()
    }

    override fun closeSession() {
        runCatching { recognizer?.close() }
        recognizer = null
        PackTranscribers.closePack(Packs.ID_VOSK)
    }

    override fun recycleSession() {
        runCatching { recognizer?.close() }
        recognizer = null
        val model = PackTranscribers.voskModel(appContext)
        if (model != null) recognizer = org.vosk.Recognizer(model, 16000.0f)
        committed.setLength(0)
    }

    private fun appendSegment(text: String) {
        if (committed.isNotEmpty() && !committed.endsWith(" ")) committed.append(' ')
        committed.append(text)
    }

    private fun committedText(): String? =
        committed.toString().trim().ifEmpty { null }

    private fun displayText(segment: String): String {
        val c = committed.toString().trim()
        return when {
            c.isEmpty() -> segment
            segment.isEmpty() -> c
            else -> "$c $segment"
        }
    }
}
