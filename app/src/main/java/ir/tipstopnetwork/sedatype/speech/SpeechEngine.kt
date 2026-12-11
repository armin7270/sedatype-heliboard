package ir.tipstopnetwork.sedatype.speech

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.content.Intent
import ir.tipstopnetwork.sedatype.ime.CorrectionLevel
import ir.tipstopnetwork.sedatype.ime.KbSettings
import ir.tipstopnetwork.sedatype.ime.WhisperSetting
import org.json.JSONArray
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Which recognizer the user wants. Persisted via [SpeechSettings]. */
enum class SpeechMode { AUTO, OFFLINE, ONLINE }

fun speechModeLabel(mode: SpeechMode): String = when (mode) {
    SpeechMode.AUTO -> "خودکار"
    SpeechMode.OFFLINE -> "آفلاین"
    SpeechMode.ONLINE -> "آنلاین"
}

object SpeechSettings {
    private const val PREFS = "sedatype_speech"
    private const val KEY_MODE = "mode"
    private const val KEY_FA_MODEL = "fa_model"
    private const val KEY_ACTIVE_PACK = "active_pack"
    private const val KEY_ACTIVE_MANUAL = "active_pack_manual"
    private const val KEY_ENSEMBLE = "ensemble"
    private const val KEY_SHENAVA_BROKEN = "shenava_broken"

    /** v0.9.6: set when the Shenava pack fails validation/native load; cleared on re-download or a successful load. */
    fun isShenavaBroken(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHENAVA_BROKEN, false)

    fun setShenavaBroken(context: Context, broken: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SHENAVA_BROKEN, broken).apply()
    }
    private const val KEY_POLISH = "polish_enabled"
    private const val KEY_GEMINI_KEY = "gemini_api_key"

    const val FA_MODEL_STOCK = "stock"
    const val FA_MODEL_LOMBALO = "lombalo"

    /** Which offline Persian pack is active: stock en-fa or lombalo. */
    fun getFaModel(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_FA_MODEL, FA_MODEL_STOCK) ?: FA_MODEL_STOCK

    fun setFaModel(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_FA_MODEL, id).apply()
    }

    /** The pack used as THE offline engine when not in ensemble mode. */
    fun getActivePack(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_PACK, Packs.ID_TINYASR) ?: Packs.ID_TINYASR

    fun setActivePack(context: Context, packId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACTIVE_PACK, packId).apply()
        // Keep the tinyasr-family sub-choice in sync for the old path.
        when (packId) {
            Packs.ID_LOMBALO -> setFaModel(context, FA_MODEL_LOMBALO)
            Packs.ID_TINYASR -> setFaModel(context, FA_MODEL_STOCK)
        }
    }

    /**
     * v0.9.4: true once the user has EXPLICITLY tapped «انتخاب» for a
     * pack in the Pack Manager. Programmatic switches (delete
     * fallback, Shenava auto-activation) do NOT set this — it gates
     * whether the Shenava download may auto-activate itself.
     */
    fun isActivePackManuallyChosen(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ACTIVE_MANUAL, false)

    fun setActivePackManuallyChosen(context: Context, chosen: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ACTIVE_MANUAL, chosen).apply()
    }

    /**
     * LEGACY (v0.4–0.7): the ROVER ensemble toggle. The ensemble was
     * removed in v0.8; these accessors remain only so the persisted
     * key stays harmless — nothing reads them for routing or UI.
     */
    fun isEnsemble(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENSEMBLE, false)

    fun setEnsemble(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENSEMBLE, on).apply()
    }

    // ---- Cloud polish (v0.9) -------------------------------------
    // The user's OWN Google AI Studio key. Stored in the same
    // app-private prefs file; never logged, never leaves the device
    // except as the x-goog-api-key header to Google's API.

    fun isPolishEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_POLISH, false)

    fun setPolishEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_POLISH, on).apply()
    }

    fun getGeminiKey(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI_KEY, null)?.takeIf { it.isNotBlank() }

    fun setGeminiKey(context: Context, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_GEMINI_KEY, key.trim()).apply()
    }

    fun clearGeminiKey(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_GEMINI_KEY).apply()
    }

    // ---- Anonymous contribution (v0.9.16) --------------------
    // Opt-in only, OFF by default. See ContributionClient for
    // exactly what is (and is not) sent.

    private const val KEY_CONTRIB = "contrib_enabled"
    private const val KEY_CONTRIB_ENDPOINT = "contrib_endpoint"

    fun isContribEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_CONTRIB, false)

    fun setContribEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_CONTRIB, on).apply()
    }

    fun getContribEndpoint(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CONTRIB_ENDPOINT, null)
            ?.takeIf { it.isNotBlank() }
            ?: ContributionClient.DEFAULT_ENDPOINT

    fun setContribEndpoint(context: Context, url: String) {
        val ed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            ed.remove(KEY_CONTRIB_ENDPOINT)
        } else {
            ed.putString(KEY_CONTRIB_ENDPOINT, trimmed)
        }
        ed.apply()
    }

    fun getMode(context: Context): SpeechMode {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODE, SpeechMode.AUTO.name)
        return runCatching { SpeechMode.valueOf(raw!!) }.getOrDefault(SpeechMode.AUTO)
    }

    fun setMode(context: Context, mode: SpeechMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode.name).apply()
    }
}

/**
 * Seam between the UI (app screens + IME voice panel) and a recognizer.
 *
 * v0.2 implementations:
 *  - [TinyAsrSpeechEngine]  — offline, on-device (tinyasr en-fa, GPL-3.0)
 *  - [OnlineSpeechEngine]   — Android system SpeechRecognizer (fa-IR)
 *  - [ModeSpeechEngine]     — mode-aware delegate used by all UI code
 */
interface SpeechEngine {

    enum class State { MODEL_MISSING, READY, LISTENING, ERROR, UNAVAILABLE }

    val state: State
    val lastError: String?

    /** True once the Persian offline model is present on device. */
    fun isModelDownloaded(): Boolean

    /**
     * Start a listening session. [english] (v0.9.3) asks for an
     * English dictation session when the backing recognizer
     * supports it (online recognizer → en-US; tinyasr → language
     * order "en,fa"). Persian-only packs ignore it and dictate
     * Persian — the IME warns the user in that case.
     */
    fun startListening(listener: Listener, english: Boolean = false)
    fun stopListening()
    fun release()

    interface Listener {
        fun onPartialResult(text: String)
        fun onFinalResult(text: String)
        fun onError(message: String)
        fun onStateChanged(state: State)

        /**
         * v0.9 cloud-polish progress for OFFLINE finals. Called with
         * polishing=true right before the (up to ~15 s) polish call,
         * then polishing=false with applied=true/false, immediately
         * BEFORE onFinalResult delivers the (possibly polished) text.
         * Default: ignored — only surfaces that show a status line
         * override it.
         */
        fun onPolishingChanged(polishing: Boolean, applied: Boolean) {}

        /**
         * v0.9.28 «حالت نجوا»: quiet-voice mode became active
         * (auto-detected soft speech, or forced ON in settings).
         * Surfaces show a small indicator in the voice panel.
         * Default: ignored.
         */
        fun onWhisperModeChanged(active: Boolean) {}

        /**
         * v0.9.7 hybrid Shenava dictation: after the live tinyasr
         * final has been delivered (and committed by the surface),
         * the Shenava offline pass may produce a better version of
         * THE SAME segment. Surfaces that track what they committed
         * may replace that segment's text with [text]; the default
         * implementation ignores it.
         */
        fun onSegmentReplacement(text: String) {}

        /**
         * v0.9.18 hybrid: a segment-wise correction landed
         * AFTER the final was delivered and changed the text
         * the surface committed as its replacement-guard
         * baseline. [text] is the corrected full segment text;
         * surfaces rebaseline their guard to it so the pending
         * Shenava final pass stays applicable (at Enter the
         * exact-match guard would otherwise drop it).
         * Default: ignored.
         */
        fun onGuardRebaseline(text: String) {}

        /** v0.9.7 hybrid: true while the Shenava offline final pass runs. */
        fun onHybridProcessingChanged(processing: Boolean) {}
    }
}

/**
 * Process-wide single-session guard (v0.4.1).
 *
 * The IME and DictationActivity each own a separate ModeSpeechEngine
 * (and therefore separate delegate engines). Without this guard two
 * surfaces could run two AudioRecords / two native sessions at once —
 * a prime suspect for the "crashes after talking for a while" report.
 * Exactly ONE top-level listening session may be active process-wide;
 * a second start fails fast with a clear message instead of colliding.
 */
object EngineSessionGuard {
    private val busy = AtomicBoolean(false)
    @Volatile private var acquiredAtMs = 0L
    // v0.9.38 owner token: release() used to be unconditional,
    // so after a stale-guard steal the OLD session's finally
    // freed the NEW session's guard — a third start could then
    // collide with live dictation. Every acquire now returns a
    // token and only the owner's release frees the guard.
    private val generation = AtomicInteger(0)
    @Volatile private var ownerToken = 0

    /** Returns a non-zero owner token, or 0 when busy. */
    fun tryAcquireToken(): Int {
        if (busy.compareAndSet(false, true)) {
            acquiredAtMs = android.os.SystemClock.elapsedRealtime()
            ownerToken = generation.incrementAndGet()
            return ownerToken
        }
        // v0.9.29 self-heal: a guard held for over 30 s with a
        // NEW start request means the old session is wedged
        // (Armin's 07:52/07:55 log: «موتور دیگری در حال استفاده
        // است» repeated, dictation never started). A healthy
        // session frees the guard in its finally; the surface
        // stops the old session before starting a new one, so
        // stealing a stale guard cannot hurt live dictation.
        val heldMs = android.os.SystemClock.elapsedRealtime() - acquiredAtMs
        if (heldMs > 30_000L) {
            acquiredAtMs = android.os.SystemClock.elapsedRealtime()
            ownerToken = generation.incrementAndGet()
            return ownerToken
        }
        return 0
    }

    fun tryAcquire(): Boolean = tryAcquireToken() != 0

    /** Free the guard only if [token] still owns it. */
    fun release(token: Int) {
        if (token != 0 && token == ownerToken) {
            ownerToken = 0
            busy.set(false)
        }
    }

    fun release() { busy.set(false); ownerToken = 0 }

    fun isBusy(): Boolean = busy.get()

    /** How long the current owner has held the guard (0 = free). */
    fun heldMs(): Long =
        if (!busy.get()) 0L
        else android.os.SystemClock.elapsedRealtime() - acquiredAtMs

    const val BUSY_MESSAGE = "موتور دیگری در حال استفاده است — چند ثانیه صبر کنید"
}

/**
 * v0.9.3 — mid-session segment restart ("user edit = segment
 * boundary"). Streaming engines re-apply their FULL hypothesis on
 * every partial, so text the user deletes inside the composing
 * region would be resurrected by the next partial. When the IME
 * detects such an edit it locks the edited text in and calls
 * [restartSegment]: the engine discards the current segment's
 * hypothesis and starts a fresh segment WITHOUT ending the
 * session — no final/error is delivered for the discarded segment,
 * the [EngineSessionGuard] stays held, the microphone keeps
 * running, and the next partials contain only newly-spoken words.
 * Each engine signals the fresh baseline by emitting exactly one
 * empty partial ("") right after the recycle.
 */
interface SegmentRestartable {
    fun restartSegment()
}

// =====================================================================
// Offline engine — tinyasr
// =====================================================================

class TinyAsrSpeechEngine(context: Context) : SpeechEngine, SegmentRestartable {

    private val appContext = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SedaType-ASR").apply { priority = Thread.MAX_PRIORITY }
    }

    @Volatile override var state: SpeechEngine.State =
        if (ModelStore.isDownloaded(appContext)) SpeechEngine.State.READY
        else SpeechEngine.State.MODEL_MISSING
        private set
    @Volatile override var lastError: String? = null
        private set

    @Volatile private var modelPtr: Long = 0L
    @Volatile private var loadedModelPath: String? = null
    @Volatile private var sessionPtr: Long = 0L
    private val audioEffects = ArrayList<android.media.audiofx.AudioEffect>(3)
    private val listening = AtomicBoolean(false)
    @Volatile private var guardToken = 0
    @Volatile private var listener: SpeechEngine.Listener? = null
    @Volatile private var pinnedBigCores = 0
    // v0.9.3: session language (English layout → English-first
    // session) + the re-baseline request flag (see SegmentRestartable).
    @Volatile private var sessionEnglish = false
    private val rebaselineRequested = AtomicBoolean(false)

    // v0.9.28 «حالت نجوا»: quiet-voice state for the running
    // session. whisperActive is read by the hybrid engine to
    // give Shenava the accurate decode on whisper segments.
    @Volatile var whisperActive = false
        private set
    @Volatile private var whisperSetting = WhisperSetting.OFF

    /**
     * v0.9.7 hybrid tap: when set, every captured chunk (a COPY —
     * the internal float buffer is reused) is also handed to this
     * consumer on the worker thread, BEFORE any silence skipping,
     * so a parallel recorder sees the complete audio. Null (the
     * default) leaves the pure-tinyasr path byte-identical.
     */
    @Volatile var chunkTap: ((FloatArray, Int) -> Unit)? = null

    /**
     * v0.9.17 hybrid segment tap: invoked on the worker thread
     * at each session rotation with the text delta the rotation
     * just froze into the committed prefix (any joining space
     * included). Lets the hybrid engine run its accurate
     * offline pass per CLOSED segment instead of only at the
     * end of the whole dictation. The still-open tail is not
     * reported here — it arrives via onFinalResult.
     */
    @Volatile var segmentTap: ((String) -> Unit)? = null

    /**
     * Discard the current segment's hypothesis and start a fresh
     * native session mid-stream (v0.9.3). Only sets a flag — the
     * worker loop performs the recycle on its own thread, between
     * chunks, with the recorder and the session guard untouched.
     */
    override fun restartSegment() {
        if (listening.get()) rebaselineRequested.set(true)
    }

    // ---------------------------------------------------------------
    // Device profile for decode cost (v0.9.2).
    //
    // Why this exists: inside tinyasr (pinned source, src/session.rs)
    // the live text comes from a cheap greedy streaming pass, but the
    // ACCURATE text comes from a full-context RE-DECODE of the whole
    // "open" (not-yet-frozen) segment — with beam = opt.beam, and run
    // once per allowed language ("fa,en" = twice). On a low-end phone
    // that re-decode is the fast-speech lag: the longer the open
    // segment and the wider the beam, the further behind it falls.
    // So: beam 3 normally, beam 2 + the library's low_cpu mode
    // (greedy live refreshes, beam only at sentence ends) on devices
    // with ≤4 cores or ~≤3 GB RAM.
    // ---------------------------------------------------------------
    private class DeviceProfile(val beam: Int, val lowCpu: Boolean)

    private val deviceProfile: DeviceProfile by lazy {
        val cores = Runtime.getRuntime().availableProcessors()
        val totalMem = runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            mi.totalMem
        }.getOrDefault(0L)
        // 3 GB devices report a bit under 3 GiB; 4 GB a bit under 4 GiB.
        val lowEnd = cores <= 4 || (totalMem > 0 && totalMem <= 3_300_000_000L)
        DeviceProfile(beam = if (lowEnd) 2 else 3, lowCpu = lowEnd)
    }

    /**
     * Open a native session. v0.9.29 HOTFIX: back to the
     * proven 0.9.26 bilingual session langs="fa,en" primary
     * "fa". The 0.9.28 fa-ONLY session returned NO events at
     * all on Armin's device (07:57:05 log: segments=0,
     * avgRmsDb=-34, «صدایی تشخیص داده نشد» while speaking) —
     * dictation was dead. The language lock now lives where
     * it cannot kill decoding: the LangLock filter strips
     * every Latin token from partials AND finals before text
     * reaches the editor, so English output is still
     * forbidden in dictation. Whisper sessions (opt-in,
     * default OFF since 0.9.29) get a wider beam and no
     * low_cpu shortcut.
     */
    private fun newNativeSession(): Long {
        val whisper = whisperActive || whisperSetting == WhisperSetting.ON
        return TinyAsrNative.nativeSessionNew(
            modelPtr,
            "fa,en",
            "fa",
            if (whisper) maxOf(deviceProfile.beam, 4) else deviceProfile.beam,
            if (deviceProfile.lowCpu && !whisper) 1 else 0
        )
    }

    override fun isModelDownloaded(): Boolean =
        ModelStore.isDownloaded(appContext) ||
            (SpeechSettings.getFaModel(appContext) == SpeechSettings.FA_MODEL_LOMBALO &&
                ModelStore.isLombaloDownloaded(appContext))

    override fun startListening(listener: SpeechEngine.Listener, english: Boolean) {
        this.listener = listener
        // v0.9.28: dictation language is locked to Persian;
        // the english flag (manual layout) no longer applies.
        sessionEnglish = false
        whisperSetting = KbSettings.getWhisperSetting(appContext)
        whisperActive = whisperSetting == WhisperSetting.ON
        rebaselineRequested.set(false)
        if (!isModelDownloaded()) {
            state = SpeechEngine.State.MODEL_MISSING
            listener.onStateChanged(state)
            listener.onError("پکیج زبان فارسی دانلود نشده است")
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
            if (!ensureModelLoaded()) {
                listening.set(false)
                return
            }
            var sp = newNativeSession()
            if (sp == 0L) {
                fail("شروع نشست تشخیص گفتار ممکن نشد")
                listening.set(false)
                return
            }
            sessionPtr = sp

            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                fail("بافر میکروفون در دسترس نیست")
                cleanupSession()
                listening.set(false)
                return
            }
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                // Generous buffer (~1 s) so bursts never drop audio.
                maxOf(minBuf * 4, sampleRate * 2)
            )
            attachEffects(rec.audioSessionId)
            recorder = rec
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                fail("میکروفون در دسترس نیست")
                rec.release()
                recorder = null
                cleanupSession()
                listening.set(false)
                return
            }

            state = SpeechEngine.State.LISTENING
            listener?.onStateChanged(state)

            // v0.9.28 «حالت نجوا»: level measurement + AGC in
            // front of BOTH tinyasr and (via chunkTap) Shenava.
            val quietVoice = QuietVoiceProcessor(whisperSetting) {
                whisperActive = true
                ErrLog.log(
                    appContext, "whisper",
                    "whisper=on reason=auto langLock=fa"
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

            val committed = StringBuilder()
            var lastPartial = ""
            val chunk = 1600 // 100 ms @ 16 kHz
            val shortBuf = ShortArray(chunk)
            val floatBuf = FloatArray(chunk)

            // --- v0.9.2 streaming-cost state -------------------------
            // fedSinceCommit: samples pushed to the CURRENT native
            // session since its last internal sentence commit. The
            // library freezes sentences at pauses itself (its VAD /
            // end-of-turn logic), which resets this via commit events;
            // it only grows large during continuous pause-free fast
            // speech — exactly when its whole-segment re-decode gets
            // expensive. At ~8 s (or a 12 s hard cap) we rotate the
            // native session: finish it, keep its text, start fresh,
            // so the re-decoded buffer never grows past that.
            var fedSinceCommit = 0
            var rotations = 0
            var commitEvents = 0
            // Silence skipping: after 1.2 s of pushed near-silence
            // (enough for the library's VAD/end-of-turn to close the
            // sentence), further silent chunks are read but NOT
            // pushed — decoding silence burns the CPU budget that
            // fast speech needs.
            var pushedSilenceMs = 0L
            var skippedSilenceMs = 0L
            // Partial coalescing: post at most every 90 ms and only
            // on change; skipped posts are counted, never lost (the
            // newest text is posted by the next push / the final).
            var lastPostedText = ""
            var lastPostAtMs = 0L
            var coalesced = 0
            var pushCount = 0
            var pushTotalMs = 0L

            fun postPartial(force: Boolean = false) {
                val display = joinDisplay(committed, lastPartial)
                if (!force && display == lastPostedText) return
                val now = android.os.SystemClock.elapsedRealtime()
                if (!force && now - lastPostAtMs < 90L) {
                    coalesced++
                    return
                }
                lastPostedText = display
                lastPostAtMs = now
                listener?.onPartialResult(display)
            }

            fun pushAudio(samples: FloatArray, count: Int) {
                val t0 = android.os.SystemClock.elapsedRealtime()
                val events = runCatching {
                    TinyAsrNative.nativeSessionPush(sp, samples, count)
                }.getOrNull()
                pushCount++
                pushTotalMs += android.os.SystemClock.elapsedRealtime() - t0
                fedSinceCommit += count
                if (events != null && events.isNotEmpty()) {
                    val committedBefore = committed.length
                    lastPartial = dispatch(events, committed, lastPartial)
                    if (committed.length > committedBefore) {
                        commitEvents++
                        fedSinceCommit = 0 // the library froze a sentence
                    }
                    postPartial()
                }
            }

            // Rotate the native session (see fedSinceCommit above).
            // The old session is finished with the same 300 ms
            // end-padding the normal stop path uses, its text lands
            // in `committed`, and a fresh session takes over. The
            // recorder keeps running throughout. Returns false if
            // no fresh session could be opened — the caller must
            // stop the loop (pushing to a freed handle would crash).
            fun rotateSession(): Boolean {
                val committedBefore = committed.length
                runCatching { TinyAsrNative.nativeSessionPush(sp, FloatArray(4800), 4800) }
                val fin = runCatching { TinyAsrNative.nativeSessionFinish(sp) }.getOrNull()
                if (fin != null && fin.isNotEmpty()) {
                    lastPartial = dispatch(fin, committed, lastPartial)
                }
                val tailText = lastPartial.trim()
                if (tailText.isNotEmpty()) {
                    if (committed.isNotEmpty() && !committed.endsWith(" ")) committed.append(' ')
                    committed.append(tailText)
                }
                lastPartial = ""
                runCatching { TinyAsrNative.nativeSessionFree(sp) }
                sessionPtr = 0L
                val nsp = newNativeSession()
                if (nsp == 0L) return false
                sp = nsp
                sessionPtr = nsp
                fedSinceCommit = 0
                pushedSilenceMs = 0
                rotations++
                // v0.9.17: report the just-closed segment.
                val segDelta = committed.substring(committedBefore)
                if (segDelta.isNotEmpty()) {
                    segmentTap?.let { tap ->
                        runCatching { tap(segDelta) }
                    }
                }
                return true
            }

            rec.startRecording()
            // Soft cap: 5 minutes of continuous streaming, then the
            // session finishes gracefully and delivers what it has
            // instead of running unbounded (v0.4.1 hardening).
            val deadlineMs = android.os.SystemClock.elapsedRealtime() + 5 * 60_000L
            while (listening.get()) {
                if (android.os.SystemClock.elapsedRealtime() >= deadlineMs) break
                // v0.9.3 re-baseline: the user edited the composing
                // text, so this segment's hypothesis is poisoned —
                // the next full-text partial would resurrect the
                // deleted words. Recycle the native session and
                // FORGET its text (unlike rotateSession, which keeps
                // it): free the handle WITHOUT finishing/dispatching,
                // reset both buffers, open a fresh session. The
                // recorder and the guard never notice. The forced
                // empty partial tells the IME the fresh baseline is
                // live; new partials contain only new speech.
                if (rebaselineRequested.getAndSet(false)) {
                    runCatching { TinyAsrNative.nativeSessionFree(sp) }
                    sessionPtr = 0L
                    committed.setLength(0)
                    lastPartial = ""
                    fedSinceCommit = 0
                    pushedSilenceMs = 0
                    val nsp = newNativeSession()
                    if (nsp == 0L) break // finish with what little we have
                    sp = nsp
                    sessionPtr = nsp
                    postPartial(force = true) // posts "" — fresh baseline
                }
                val read = rec.read(shortBuf, 0, shortBuf.size)
                if (read > 0) {
                    // v0.9.28: QuietVoice converts PCM→float and,
                    // in whisper mode, lifts quiet speech to a
                    // normal level before tinyasr AND the hybrid
                    // tap (Shenava buffer) see it. Inactive/OFF
                    // is byte-identical to the old conversion.
                    val peak = quietVoice.process(shortBuf, read, floatBuf)
                    whisperActive = quietVoice.active
                    // v0.9.7: hybrid tap sees EVERY chunk, even
                    // the deep-silence ones the decoder skips.
                    chunkTap?.let { tap ->
                        runCatching { tap(floatBuf.copyOf(read), read) }
                    }
                    // Whisper VAD is more sensitive: lower quiet
                    // threshold + longer allowed silence, so soft
                    // mid-sentence pauses never cut a word.
                    // v0.9.38: a speech-like chunk (above the
                    // adaptive noise floor) is NEVER "quiet" —
                    // quiet speech at avgRmsDb≈-50 with whisper
                    // OFF used to fall under the fixed peak<650
                    // test and get silence-skipped after 1.2 s,
                    // so the decoder never heard it
                    // («صدایی تشخیص داده نشد» in Armin's log).
                    val quiet = !quietVoice.lastSpeechLike &&
                        peak < if (quietVoice.active) 220 else 650
                    val silenceBudgetMs = if (quietVoice.active) 2500L else 1200L
                    if (quiet && pushedSilenceMs >= silenceBudgetMs) {
                        // Deep silence: drain the recorder, skip the decode.
                        skippedSilenceMs += read * 1000L / sampleRate
                        continue
                    }
                    if (quiet) pushedSilenceMs += read * 1000L / sampleRate else pushedSilenceMs = 0
                    pushAudio(floatBuf, read)
                    // Rotate at ~8 s of uncommitted speech — at a
                    // quiet chunk boundary if one offers itself,
                    // unconditionally at the 12 s hard cap.
                    // Whisper segments run a little longer
                    // (11 s / 16 s) — fewer cuts inside soft
                    // sentences; the wider beam pays for it.
                    val rotateHardSec = if (quietVoice.active) 16 else 12
                    val rotateSoftSec = if (quietVoice.active) 11 else 8
                    if (fedSinceCommit >= rotateHardSec * sampleRate ||
                        (fedSinceCommit >= rotateSoftSec * sampleRate && quiet)
                    ) {
                        if (!rotateSession()) break
                        postPartial(force = true)
                    }
                } else if (read < 0) {
                    break
                }
            }
            try { rec.stop() } catch (_: Exception) {}
            rec.release(); recorder = null
            releaseEffects()

            // End-padding: 300 ms of silence so the VAD can close the
            // final segment without clipping the last word. (Audio is
            // streamed continuously from record-start, so the start
            // needs no pre-roll on our side.) Skipped if a failed
            // rotation already freed the session (sessionPtr == 0):
            // pushing to freed memory is a native crash, not an
            // exception runCatching could catch.
            val finalEvents = if (sessionPtr != 0L) {
                runCatching {
                    TinyAsrNative.nativeSessionPush(sp, FloatArray(4800), 4800)
                }
                runCatching {
                    TinyAsrNative.nativeSessionFinish(sp)
                }.getOrNull()
            } else {
                null
            }
            if (finalEvents != null && finalEvents.isNotEmpty()) {
                lastPartial = dispatch(finalEvents, committed, lastPartial)
            }
            cleanupSession()

            // v0.9.2 one-line session summary (diagnostics screen).
            ErrLog.log(
                appContext, "stream",
                "stream tinyasr: pack=tinyasr segments=${commitEvents + rotations} " +
                    "beam=${deviceProfile.beam} lowCpu=${if (deviceProfile.lowCpu) 1 else 0} " +
                    "coalesced=$coalesced " +
                    "avgPartialLatencyMs=${if (pushCount > 0) pushTotalMs / pushCount else 0} " +
                    "rotations=$rotations skippedSilenceMs=$skippedSilenceMs " +
                    quietVoice.logFragment() + " langLock=fa"
            )

            val finalText = committed.toString().trim()
                .ifEmpty { lastPartial.trim() }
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
            cleanupSession()
            listening.set(false)
            EngineSessionGuard.release(guardToken)
            guardToken = 0
        }
    }

    /**
     * Android acoustic front-end, when the device offers it:
     * noise suppression, automatic gain control, echo cancellation.
     * Each effect is checked with isAvailable and released after the
     * session; absence on a device is a normal, silent fallback.
     */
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

    /**
     * Buffer transcription: runs one recorded utterance through a
     * fresh session and returns the final text. Loads the requested
     * pack file directly (stock or lombalo), independent of the
     * streaming session's loaded model. Retained as a utility (the
     * v0.4 ensemble that used it was removed in v0.8).
     * Blocking — call from a background thread.
     */
    fun transcribeBuffer(samples: FloatArray, lombalo: Boolean): String? {
        val modelFile = if (lombalo) ModelStore.lombaloFile(appContext)
        else ModelStore.modelFile(appContext)
        if (!modelFile.exists() || !ModelStore.vadFile(appContext).exists()) return null
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: String? = null
        worker.execute {
            result = runCatching {
                val errOut = arrayOfNulls<String>(1)
                val ptr = TinyAsrNative.nativeLoadFromFiles(
                    modelFile.absolutePath,
                    ModelStore.vadFile(appContext).absolutePath,
                    2, errOut
                )
                if (ptr == 0L) return@runCatching null
                try {
                    val sp = TinyAsrNative.nativeSessionNew(
                        ptr, "fa,en", "fa",
                        deviceProfile.beam, if (deviceProfile.lowCpu) 1 else 0
                    )
                    if (sp == 0L) return@runCatching null
                    try {
                        val committed = StringBuilder()
                        var partial = ""
                        var offset = 0
                        val chunk = 1600
                        while (offset < samples.size) {
                            val len = minOf(chunk, samples.size - offset)
                            val slice = samples.copyOfRange(offset, offset + len)
                            val ev = TinyAsrNative.nativeSessionPush(sp, slice, len)
                            if (ev != null && ev.isNotEmpty()) {
                                partial = dispatch(ev, committed, partial)
                            }
                            offset += len
                        }
                        val tail = TinyAsrNative.nativeSessionPush(sp, FloatArray(4800), 4800)
                        if (tail != null && tail.isNotEmpty()) {
                            partial = dispatch(tail, committed, partial)
                        }
                        val fin = TinyAsrNative.nativeSessionFinish(sp)
                        if (fin != null && fin.isNotEmpty()) {
                            dispatch(fin, committed, partial)
                        }
                        committed.toString().trim().ifEmpty { null }
                    } finally {
                        runCatching { TinyAsrNative.nativeSessionFree(sp) }
                    }
                } finally {
                    runCatching { TinyAsrNative.nativeFreeModel(ptr) }
                }
            }.getOrNull()
            latch.countDown()
        }
        latch.await(180, java.util.concurrent.TimeUnit.SECONDS)
        return result
    }

    /** Pre-loads the model on the worker so the first dictation is instant. */
    fun warmUp() {
        if (modelPtr == 0L && isModelDownloaded()) {
            worker.execute { runCatching { ensureModelLoaded() } }
        }
    }

    private fun ensureModelLoaded(): Boolean {
        // v0.9.27: wait for a previous engine's deferred model
        // free before loading a new copy. release() queues the
        // free on the old worker; reopening the voice panel
        // seconds later built a fresh engine whose load raced
        // that free, so TWO tinyasr models were resident at
        // once — the PSS=507MB spike at 07:13:35 in Armin's log
        // (171MB baseline + a second model), right after
        // releaseEngines at 07:13:19.
        awaitPendingModelFree()
        // Model is loaded ONCE and kept for the process lifetime —
        // unless the user switches the active pack in Settings, in
        // which case the old model is freed and the new one loaded.
        val activePath = ModelStore.activeModelFile(appContext).absolutePath
        if (modelPtr != 0L && loadedModelPath == activePath) return true
        if (modelPtr != 0L) {
            runCatching { TinyAsrNative.nativeFreeModel(modelPtr) }
            modelPtr = 0L
            loadedModelPath = null
        }
        if (pinnedBigCores == 0) {
            pinnedBigCores = runCatching { TinyAsrNative.nativePinToBigCores() }.getOrDefault(0)
        }
        val threads = when {
            pinnedBigCores in 1..4 -> pinnedBigCores
            pinnedBigCores > 4 -> 4
            else -> 2
        }
        val errOut = arrayOfNulls<String>(1)
        val ptr = TinyAsrNative.nativeLoadFromFiles(
            activePath,
            ModelStore.vadFile(appContext).absolutePath,
            threads, errOut
        )
        if (ptr == 0L) {
            fail(errOut[0] ?: "بارگذاری مدل فارسی ناموفق بود")
            return false
        }
        modelPtr = ptr
        loadedModelPath = activePath
        // v0.7 heartbeat: first load of this model in the process.
        ErrLog.log(
            appContext, "engine",
            "بارگذاری مدل tinyasr: ${ModelStore.activeModelFile(appContext).name}"
        )
        ExitInfo.logMemory(appContext, "بعد از بارگذاری tinyasr")
        return true
    }

    /** Applies one JSON event array; returns the new partial text. */
    private fun dispatch(bytes: ByteArray, committed: StringBuilder, prevPartial: String): String {
        var partial = prevPartial
        val json = String(bytes, StandardCharsets.UTF_8).trim()
        if (json.isEmpty() || json == "[]") return partial
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                when (obj.optString("type")) {
                    "commit" -> {
                        val text = joinWords(obj.optJSONArray("words"))
                        if (text.isNotEmpty()) {
                            if (committed.isNotEmpty() && !committed.endsWith(" ")) committed.append(' ')
                            committed.append(text)
                        }
                        partial = ""
                    }
                    "replace" -> {
                        val text = joinWords(obj.optJSONArray("words"))
                        committed.setLength(0)
                        committed.append(text)
                        partial = ""
                    }
                    "partial" -> {
                        val open = joinWords(obj.optJSONArray("open"))
                        val tail = joinWords(obj.optJSONArray("tail"))
                        partial = listOf(open, tail).filter { it.isNotEmpty() }.joinToString(" ")
                    }
                }
            }
        } catch (_: Exception) { /* malformed event chunk: ignore */ }
        return partial
    }

    private fun joinDisplay(committed: StringBuilder, partial: String): String {
        val c = committed.toString().trim()
        return when {
            c.isEmpty() -> partial
            partial.isEmpty() -> c
            else -> "$c $partial"
        }
    }

    private fun joinWords(words: JSONArray?): String {
        if (words == null || words.length() == 0) return ""
        val sb = StringBuilder()
        for (i in 0 until words.length()) {
            val w = words.optJSONObject(i)?.optString("text")?.trim().orEmpty()
            if (w.isEmpty()) continue
            if (sb.isNotEmpty() && !isLeadingPunct(w)) sb.append(' ')
            sb.append(w)
        }
        return sb.toString()
    }

    private fun isLeadingPunct(w: String): Boolean =
        w.length == 1 && w[0] in ".,!?؟،؛:;"

    private fun cleanupSession() {
        if (sessionPtr != 0L) {
            runCatching { TinyAsrNative.nativeSessionFree(sessionPtr) }
            sessionPtr = 0L
        }
    }

    private fun fail(message: String) {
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
        // Native frees are DEFERRED onto the owning worker queue: the
        // in-flight session drains first, then the session/model are
        // freed on the same thread that used them — never from the
        // caller's (main) thread (v0.4.1 hardening).
        // v0.9.27: publish a latch the NEXT engine's load waits
        // on (see ensureModelLoaded) so two models never sit
        // resident together. If the worker is already dead the
        // latch counts down immediately — never block a load.
        val latch = java.util.concurrent.CountDownLatch(1)
        synchronized(modelFreeLock) { pendingModelFree = latch }
        val queued = runCatching {
            worker.execute {
                try {
                    cleanupSession()
                    if (modelPtr != 0L) {
                        runCatching { TinyAsrNative.nativeFreeModel(modelPtr) }
                        modelPtr = 0L
                        loadedModelPath = null
                    }
                } finally {
                    latch.countDown()
                }
            }
        }.isSuccess
        if (!queued) latch.countDown()
        worker.shutdown()
    }

    companion object {
        // v0.9.27: process-wide tinyasr model free/load gate.
        private val modelFreeLock = Any()
        @Volatile private var pendingModelFree:
            java.util.concurrent.CountDownLatch? = null

        private fun awaitPendingModelFree() {
            val latch = synchronized(modelFreeLock) { pendingModelFree }
                ?: return
            // Bounded: a wedged old worker must not hang dictation.
            runCatching {
                latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            synchronized(modelFreeLock) {
                if (pendingModelFree === latch) pendingModelFree = null
            }
        }
    }
}

// =====================================================================
// Online engine — Android system SpeechRecognizer (fa-IR)
// =====================================================================

class OnlineSpeechEngine(context: Context) : SpeechEngine, SegmentRestartable {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    override var state: SpeechEngine.State =
        if (isAvailable()) SpeechEngine.State.READY else SpeechEngine.State.UNAVAILABLE
        private set
    override var lastError: String? = null
        private set

    private var recognizer: SpeechRecognizer? = null
    @Volatile private var listener: SpeechEngine.Listener? = null
    @Volatile private var guardHeld = false
    @Volatile private var guardToken = 0

    // ---- Continuous-session state (v0.9) -------------------------
    // The stock SpeechRecognizer stops after ONE utterance. Gboard
    // doesn't. So a session here is a chain of single-utterance
    // segments: each segment's final text is appended to
    // [accumulated] and recognition restarts automatically until
    // the user explicitly stops. onFinalResult is delivered ONCE,
    // at true stop, with the whole accumulated transcript.
    @Volatile private var sessionActive = false
    @Volatile private var stopRequested = false
    @Volatile private var segmentActive = false
    private val accumulated = StringBuilder()
    @Volatile private var currentPartial: String = ""
    private var segmentCount = 0
    private var restartCount = 0
    private var consecutiveInstantFails = 0
    private var segmentStartedAt = 0L
    private var pendingRestart: Runnable? = null
    private var stopFallback: Runnable? = null
    // v0.9.3: English sessions (en-US) + re-baseline support.
    // [swallowCallbacks] mutes the destroyed recognizer's straggler
    // callbacks between a re-baseline and the fresh segment's
    // onReadyForSpeech.
    @Volatile private var sessionEnglish = false
    @Volatile private var swallowCallbacks = false

    /**
     * Discard the current hypothesis and restart the segment chain
     * (v0.9.3): accumulated text and the live partial are dropped,
     * the recognizer is recreated, and NO final is delivered for
     * the discarded text. The guard stays held throughout. One
     * empty partial marks the fresh baseline for the IME.
     */
    override fun restartSegment() {
        mainHandler.post {
            if (!sessionActive || stopRequested) return@post
            swallowCallbacks = true
            cancelPendingRestart()
            destroyRecognizer()
            accumulated.setLength(0)
            currentPartial = ""
            segmentActive = false
            listener?.onPartialResult("")
            startSegment(recreate = true)
            // Stall safety: if the fresh recognizer dies BEFORE
            // onReadyForSpeech, its error is swallowed above and
            // the chain would hang. If we're still swallowing after
            // 1.5 s, force the chain forward.
            mainHandler.postDelayed({
                if (sessionActive && swallowCallbacks) {
                    swallowCallbacks = false
                    segmentActive = false
                    scheduleRestart(RESTART_DELAY_MS, recreate = true)
                }
            }, 1_500L)
        }
    }

    init {
        // Diagnostics (v0.9): which component actually serves
        // recognition on this device (Google TTS vs vendor) — the
        // single most useful fact when "online quality" is debated.
        runCatching {
            val comp = android.provider.Settings.Secure.getString(
                appContext.contentResolver, "voice_recognition_service"
            )
            ErrLog.log(appContext, "online", "سرویس تشخیص پیش‌فرض سیستم: ${comp ?: "نامشخص"}")
        }
    }

    private fun releaseGuard() {
        if (guardHeld) {
            guardHeld = false
            EngineSessionGuard.release(guardToken)
            guardToken = 0
        }
    }

    fun isAvailable(): Boolean =
        runCatching { SpeechRecognizer.isRecognitionAvailable(appContext) }.getOrDefault(false)

    override fun isModelDownloaded(): Boolean = ModelStore.isDownloaded(appContext)

    override fun startListening(listener: SpeechEngine.Listener, english: Boolean) {
        this.listener = listener
        // v0.9.28: dictation locked to Persian (fa-IR always).
        sessionEnglish = false
        swallowCallbacks = false
        if (!isAvailable()) {
            state = SpeechEngine.State.UNAVAILABLE
            listener.onStateChanged(state)
            listener.onError("تشخیص گفتار آنلاین سیستم روی این دستگاه در دسترس نیست")
            return
        }
        guardToken = EngineSessionGuard.tryAcquireToken()
        if (guardToken == 0) {
            fail(EngineSessionGuard.BUSY_MESSAGE)
            return
        }
        guardHeld = true
        sessionActive = true
        stopRequested = false
        segmentActive = false
        accumulated.setLength(0)
        currentPartial = ""
        segmentCount = 0
        restartCount = 0
        consecutiveInstantFails = 0
        state = SpeechEngine.State.LISTENING
        listener.onStateChanged(state)
        mainHandler.post { startSegment(recreate = true) }
    }

    /** Start one single-utterance segment. Main thread only. */
    private fun startSegment(recreate: Boolean) {
        if (!sessionActive || stopRequested) return
        cancelPendingRestart()
        try {
            if (recreate || recognizer == null) {
                destroyRecognizer()
                recognizer = SpeechRecognizer.createSpeechRecognizer(appContext).apply {
                    setRecognitionListener(recognitionListener)
                }
            }
            segmentStartedAt = System.currentTimeMillis()
            segmentActive = true
            recognizer?.startListening(recognizerIntent())
        } catch (e: Exception) {
            segmentActive = false
            ErrLog.log(appContext, "online", "startSegment: ${e.message}")
            scheduleRestart(RESTART_DELAY_MS, recreate = true)
        }
    }

    private fun scheduleRestart(delayMs: Long, recreate: Boolean) {
        if (!sessionActive || stopRequested) return
        cancelPendingRestart()
        restartCount++
        val r = Runnable { startSegment(recreate) }
        pendingRestart = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelPendingRestart() {
        pendingRestart?.let { mainHandler.removeCallbacks(it) }
        pendingRestart = null
    }

    private fun cancelStopFallback() {
        stopFallback?.let { mainHandler.removeCallbacks(it) }
        stopFallback = null
    }

    private fun appendSegment(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (accumulated.isNotEmpty() && !accumulated.endsWith(" ")) accumulated.append(' ')
        accumulated.append(t)
    }

    private fun displayText(): String {
        val p = currentPartial.trim()
        if (p.isEmpty()) return accumulated.toString()
        return if (accumulated.isEmpty()) p else "$accumulated $p"
    }

    /** Deliver the accumulated transcript exactly once and end the session. Main thread. */
    private fun finishSession() {
        if (!sessionActive) return
        sessionActive = false
        segmentActive = false
        cancelPendingRestart()
        cancelStopFallback()
        destroyRecognizer()
        releaseGuard()
        ErrLog.log(
            appContext, "online",
            "نشست آنلاین پایان یافت — $segmentCount بخش، $restartCount ری‌استارت"
        )
        state = SpeechEngine.State.READY
        listener?.onStateChanged(state)
        val text = accumulated.toString().trim()
        if (text.isEmpty()) {
            listener?.onError("صدایی تشخیص داده نشد — دوباره تلاش کنید")
        } else {
            listener?.onFinalResult(text)
        }
    }

    /** Fatal error: deliver accumulated text if we have any, else surface the error. Main thread. */
    private fun failSession(message: String) {
        if (!sessionActive) return
        val hasText = accumulated.toString().trim().isNotEmpty()
        sessionActive = false
        segmentActive = false
        cancelPendingRestart()
        cancelStopFallback()
        destroyRecognizer()
        releaseGuard()
        ErrLog.log(
            appContext, "online",
            "نشست آنلاین با خطا پایان یافت: $message — $segmentCount بخش، $restartCount ری‌استارت"
        )
        if (hasText) {
            state = SpeechEngine.State.READY
            listener?.onStateChanged(state)
            listener?.onFinalResult(accumulated.toString().trim())
        } else {
            lastError = message
            state = SpeechEngine.State.ERROR
            listener?.onStateChanged(state)
            listener?.onError(message)
        }
    }

    /**
     * Count a failure as "instant" if it arrived < 800 ms after the
     * segment started — that pattern means the recognizer is
     * rejecting us outright (busy loop / dead service), and endless
     * restarts would just spin. Cap at 5, then surface the error.
     * Returns true if the session was failed by the cap.
     */
    private fun noteFailureAndCheckCap(): Boolean {
        val elapsed = System.currentTimeMillis() - segmentStartedAt
        consecutiveInstantFails = if (elapsed < INSTANT_FAIL_WINDOW_MS) {
            consecutiveInstantFails + 1
        } else {
            0
        }
        if (consecutiveInstantFails >= MAX_INSTANT_FAILS) {
            failSession("سرویس گفتار پاسخ نمی‌دهد — چند لحظه دیگر تلاش کنید")
            return true
        }
        return false
    }

    private fun recognizerIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Best-effort segment lengthening; vendors may ignore.
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                1200L
            )
            // No EXTRA_PREFER_OFFLINE: Persian has no Google on-device
            // pack, and online quality is the whole point here.
        }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            // The fresh segment (post re-baseline) is live — stop
            // swallowing callbacks.
            swallowCallbacks = false
        }
        override fun onBeginningOfSpeech() {
            // Real speech started: any later failure is not "instant".
            consecutiveInstantFails = 0
        }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {
            if (swallowCallbacks) return // straggler from the pre-edit recognizer
            if (!sessionActive || stopRequested) return
            currentPartial = firstText(partialResults) ?: ""
            listener?.onPartialResult(displayText())
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onResults(results: Bundle?) {
            if (swallowCallbacks) return // discarded segment — its text stays dead
            if (!sessionActive) return
            segmentActive = false
            segmentCount++
            consecutiveInstantFails = 0
            firstText(results)?.let { appendSegment(it) }
            currentPartial = ""
            if (stopRequested) {
                finishSession()
            } else {
                // Next segment — the session continues until the
                // user explicitly stops.
                scheduleRestart(RESTART_DELAY_MS, recreate = false)
            }
        }
        override fun onError(error: Int) {
            if (swallowCallbacks) return // pre-edit recognizer dying — expected
            if (!sessionActive) return
            segmentActive = false
            currentPartial = ""
            if (stopRequested) {
                // We were flushing the last segment; whatever we
                // accumulated is the final transcript.
                finishSession()
                return
            }
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    // Normal segment end with no speech: keep going.
                    if (!noteFailureAndCheckCap()) {
                        scheduleRestart(RESTART_DELAY_MS, recreate = false)
                    }
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    // Service needs a beat and usually a fresh
                    // recognizer instance.
                    if (!noteFailureAndCheckCap()) {
                        scheduleRestart(BUSY_RESTART_DELAY_MS, recreate = true)
                    }
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    failSession("مجوز میکروفون داده نشده است")
                SpeechRecognizer.ERROR_CLIENT ->
                    failSession("خطای تشخیص گفتار سیستم (کد $error)")
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    failSession("خطای شبکه — اتصال اینترنت را بررسی کنید")
                SpeechRecognizer.ERROR_AUDIO -> failSession("خطای ضبط صدا")
                else -> failSession("خطای تشخیص گفتار سیستم (کد $error)")
            }
        }
    }

    private fun firstText(bundle: Bundle?): String? =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

    private fun fail(message: String) {
        lastError = message
        state = SpeechEngine.State.ERROR
        listener?.onStateChanged(state)
        listener?.onError(message)
    }

    private fun destroyRecognizer() {
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    override fun stopListening() {
        if (!sessionActive) return
        stopRequested = true
        mainHandler.post {
            cancelPendingRestart()
            if (segmentActive) {
                // Flush the in-flight segment; its onResults/onError
                // will call finishSession().
                try { recognizer?.stopListening() } catch (_: Exception) {}
                // Some vendor recognizers never call back after
                // stopListening — don't hang the UI (or the IME's
                // pending-send) forever.
                cancelStopFallback()
                val r = Runnable { if (sessionActive && stopRequested) finishSession() }
                stopFallback = r
                mainHandler.postDelayed(r, STOP_FALLBACK_MS)
            } else {
                finishSession()
            }
        }
    }

    override fun release() {
        sessionActive = false
        stopRequested = true
        cancelPendingRestart()
        cancelStopFallback()
        releaseGuard()
        mainHandler.post { destroyRecognizer() }
    }

    private companion object {
        const val RESTART_DELAY_MS = 150L
        const val BUSY_RESTART_DELAY_MS = 450L
        const val STOP_FALLBACK_MS = 2_500L
        const val INSTANT_FAIL_WINDOW_MS = 800L
        const val MAX_INSTANT_FAILS = 5
    }
}

// =====================================================================
// Mode-aware delegate — the only engine UI code talks to
// =====================================================================

class ModeSpeechEngine(context: Context) : SpeechEngine {

    private val appContext = context.applicationContext

    // Resettable delegates (v0.5): the old `by lazy` vals could never
    // be recreated after release() — a released TinyAsrSpeechEngine
    // has a shut-down worker, so voice input silently died for the
    // rest of the process. Delegates are now created on demand and
    // DROPPED by releaseEngines(), so the next session builds fresh
    // ones. Construction itself is light: native libraries and models
    // load only when a session actually starts.
    private var offlineField: TinyAsrSpeechEngine? = null
    private var onlineField: OnlineSpeechEngine? = null
    private var streamingVoskField: StreamingVoskEngine? = null
    private var hybridField: HybridShenavaEngine? = null
    private val streamingSherpaEngines = HashMap<String, StreamingSherpaEngine>()
    private val bufferedEngines = HashMap<String, RecordedBufferEngine>()

    private fun offline(): TinyAsrSpeechEngine =
        offlineField ?: TinyAsrSpeechEngine(appContext).also { offlineField = it }

    private fun online(): OnlineSpeechEngine =
        onlineField ?: OnlineSpeechEngine(appContext).also { onlineField = it }

    private fun streamingVosk(): StreamingVoskEngine =
        streamingVoskField ?: StreamingVoskEngine(appContext).also { streamingVoskField = it }

    /** v0.9.7: live tinyasr draft + Shenava offline final, sharing one capture. */
    private fun hybrid(): HybridShenavaEngine =
        hybridField ?: HybridShenavaEngine(appContext, offline()).also { hybridField = it }

    /** v0.9.7: the broken/invalid half of the v0.9.6 Shenava pre-flight, reused for routing. */
    private fun shenavaBrokenOrInvalid(): Boolean =
        SpeechSettings.isShenavaBroken(appContext) ||
            !Packs.strictReady(appContext, Packs.byId(Packs.ID_SHENAVA))

    @Volatile private var active: SpeechEngine? = null

    // v0.9.27: release deferral while the Shenava final pass
    // runs (see releaseEngines). sessionGen guards the deferred
    // release against a NEW session starting in between.
    @Volatile private var hybridProcessing = false
    @Volatile private var releasePendingGen = -1
    @Volatile private var sessionGen = 0

    override val state: SpeechEngine.State
        get() = active?.state ?: SpeechEngine.State.READY
    override val lastError: String?
        get() = active?.lastError

    private fun activePackReady(): Boolean =
        Packs.isReady(appContext, Packs.byId(SpeechSettings.getActivePack(appContext)))

    /**
     * The offline delegate for the current settings (v0.8 routing).
     * Everything streams live except the whisper.cpp packs, which
     * are architecturally record-then-process. (The v0.4 ROVER
     * ensemble was removed in v0.8 — far too slow for a keyboard.)
     */
    private fun offlineDelegate(): SpeechEngine {
        val packId = SpeechSettings.getActivePack(appContext)
        return when (Packs.byId(packId).kind) {
            PackKind.TINYASR_STOCK, PackKind.TINYASR_LOMBALO -> offline()
            // v0.9.6 ROOT-CAUSE FIX: Shenava-Koochik RNNT is an
            // OFFLINE (full-context, att_context [-1,-1]) transducer
            // per its author's README — it must run through
            // OfflineRecognizer (RecordedBufferEngine), NOT the
            // streaming OnlineRecognizer. Feeding it to
            // OnlineRecognizer made the native sherpa-onnx layer
            // abort and killed the IME process (force close on mic
            // tap). Only true streaming exports (Nemotron,
            // SHERPA_ONLINE) use StreamingSherpaEngine.
            PackKind.SHERPA_OFFLINE -> bufferedEngines.getOrPut(packId) {
                RecordedBufferEngine(appContext, packId)
            }
            PackKind.SHERPA_ONLINE ->
                streamingSherpaEngines.getOrPut(packId) {
                    StreamingSherpaEngine(appContext, packId)
                }
            PackKind.VOSK -> streamingVosk()
            PackKind.WHISPER -> bufferedEngines.getOrPut(packId) {
                RecordedBufferEngine(appContext, packId)
            }
            // The neural ZWNJ pack is a text pass, never an ASR
            // engine, and can never become the active pack (its
            // select button is hidden in the UI). Defensive
            // fallback so a corrupt setting cannot crash routing.
            PackKind.NEURAL_ZWNJ -> offline()
        }
    }

    /**
     * v0.9.6 Shenava pre-flight: exact-size validation of every pack
     * file BEFORE any native call, plus the broken flag from a
     * previous native load failure. Returns the tinyasr fallback
     * delegate when Shenava is unusable and tinyasr is downloaded;
     * returns null after reporting the error when there is no
     * fallback. Returns [offlineDelegate]'s result when Shenava is
     * healthy.
     */
    private fun shenavaAwareDelegate(listener: SpeechEngine.Listener): SpeechEngine? {
        val def = Packs.byId(Packs.ID_SHENAVA)
        val broken = SpeechSettings.isShenavaBroken(appContext) ||
            !Packs.strictReady(appContext, def)
        if (!broken) return offlineDelegate()
        SpeechSettings.setShenavaBroken(appContext, true)
        ErrLog.log(appContext, "engine", "شنوا قابل استفاده نیست (خرابی/حجم نادرست) — تلاش برای جایگزین")
        val tinyReady = Packs.isReady(appContext, Packs.byId(Packs.ID_TINYASR))
        return if (tinyReady) {
            runCatching {
                android.widget.Toast.makeText(
                    appContext, "شنوا بارگذاری نشد — از tinyasr استفاده شد",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
            offline()
        } else {
            listener.onError("پک شنوا مشکل دارد — از مدیر پک‌ها tinyasr را دانلود کنید")
            null
        }
    }

    /** The engine a new listening session would actually use right now. */
    fun effectiveMode(): SpeechMode = when (SpeechSettings.getMode(appContext)) {
        SpeechMode.OFFLINE -> SpeechMode.OFFLINE
        SpeechMode.ONLINE -> SpeechMode.ONLINE
        SpeechMode.AUTO -> when {
            activePackReady() -> SpeechMode.OFFLINE
            online().isAvailable() && isNetworkUp() -> SpeechMode.ONLINE
            else -> SpeechMode.OFFLINE
        }
    }

    fun effectiveModeLabel(): String = when (effectiveMode()) {
        SpeechMode.OFFLINE ->
            "آفلاین — ${Packs.byId(SpeechSettings.getActivePack(appContext)).nameFa}"
        SpeechMode.ONLINE -> "آنلاین — تشخیص گفتار سیستم"
        SpeechMode.AUTO -> "خودکار"
    }

    fun isOnlineAvailable(): Boolean = online().isAvailable()

    /**
     * Pre-loads the models in the background: tinyasr, the
     * lexicon, and (v0.9.38) the Shenava offline recognizer —
     * called when the keyboard shows and when the voice panel
     * opens, so the first pass is already warm (loadMs=0
     * cached=1) instead of reloading for 1.5–4.8 s. Shenava
     * preload only when it will actually be used (offline mode,
     * Shenava pack active + exact, correction not OFF); it runs
     * on its own thread because warmUpOffline serialises on the
     * transcribe lock. Repeat calls are near-free cache hits.
     */
    fun warmUp() {
        cancelIdleRelease()
        runCatching { offline().warmUp() }
        // v0.9.9: start the lexicon load early so finals rarely
        // have to wait for (or skip) it.
        LexiconCorrector.preload(appContext)
        val wantShenava = effectiveMode() == SpeechMode.OFFLINE &&
            SpeechSettings.getActivePack(appContext) == Packs.ID_SHENAVA &&
            !shenavaBrokenOrInvalid() &&
            KbSettings.getCorrectionLevel(appContext) != CorrectionLevel.OFF
        if (wantShenava) {
            val whisperOn = KbSettings.getWhisperSetting(appContext) ==
                WhisperSetting.ON
            Thread {
                runCatching {
                    PackTranscribers.warmUpOffline(
                        appContext, Packs.byId(Packs.ID_SHENAVA),
                        whisper = whisperOn, threads = 4
                    )
                }
            }.apply {
                name = "SedaType-WarmUp"
                isDaemon = true
                start()
            }
        }
    }

    // ---------------------------------------------------------------
    // v0.9.38 idle release: onFinishInputView used to tear every
    // engine down the moment the keyboard hid, so reopening it
    // reloaded tinyasr + Shenava from scratch. Now the IME
    // schedules release after a few idle minutes (cancelled by
    // warmUp / startListening / keyboard reopen); memory
    // pressure still evicts Shenava immediately via
    // PackTranscribers.onTrimMemory.
    // ---------------------------------------------------------------
    private val mainHandler = Handler(Looper.getMainLooper())
    private var idleReleaseRunnable: Runnable? = null

    fun scheduleIdleRelease(delayMs: Long = IDLE_RELEASE_MS) {
        cancelIdleRelease()
        val r = Runnable {
            idleReleaseRunnable = null
            ErrLog.log(
                appContext, "engine",
                "releaseEngines: idle timeout ${delayMs}ms"
            )
            releaseEngines()
        }
        idleReleaseRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    fun cancelIdleRelease() {
        idleReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
        idleReleaseRunnable = null
    }

    private fun isNetworkUp(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    override fun isModelDownloaded(): Boolean = activePackReady()

    override fun startListening(listener: SpeechEngine.Listener, english: Boolean) {
        sessionGen++
        releasePendingGen = -1
        cancelIdleRelease()
        // v0.9.38 busy fix: «موتور دیگری در حال استفاده است»
        // came back twice in Armin's 0.9.36 log (11:09:33 /
        // 11:09:43). Root cause: the previous session delivers
        // its final/error BEFORE its finally releases the
        // process guard, so a quick mic re-tap (or reopening
        // the panel right after stop) hit a guard that was
        // about to free and failed instantly. A start that
        // finds the guard held now WAITS (200 ms polls, up to
        // 6 s) for the finishing session instead of erroring;
        // only a genuinely busy other surface still errors.
        // stopListening / releaseEngines / a newer start cancel
        // the pending start via sessionGen.
        if (EngineSessionGuard.isBusy() &&
            EngineSessionGuard.heldMs() <= 30_000L
        ) {
            val gen = sessionGen
            val waitStart = android.os.SystemClock.elapsedRealtime()
            ErrLog.log(
                appContext, "engine",
                "busy-wait: guard heldMs=${EngineSessionGuard.heldMs()} " +
                    "— queueing start instead of erroring"
            )
            fun poll() {
                if (gen != sessionGen) return // superseded/stopped
                val waited =
                    android.os.SystemClock.elapsedRealtime() - waitStart
                if (!EngineSessionGuard.isBusy()) {
                    ErrLog.log(
                        appContext, "engine",
                        "busy-retry-ok waitedMs=$waited"
                    )
                    startListeningNow(listener, english)
                } else if (waited >= BUSY_WAIT_MAX_MS) {
                    ErrLog.log(
                        appContext, "engine",
                        "busy-wait timeout waitedMs=$waited — starting anyway"
                    )
                    startListeningNow(listener, english)
                } else {
                    mainHandler.postDelayed({ poll() }, 200L)
                }
            }
            mainHandler.postDelayed({ poll() }, 200L)
            return
        }
        startListeningNow(listener, english)
    }

    private fun startListeningNow(
        listener: SpeechEngine.Listener, english: Boolean
    ) {
        // v0.9.28 LANGUAGE LOCK (Armin's order): voice typing
        // is always and only Persian, independent of the manual
        // keyboard layout. Manual English typing (EN layout +
        // Latin digits) is untouched; English dictation output
        // is forbidden. The flag is forced off here, at the one
        // seam every surface goes through.
        if (english) {
            ErrLog.log(
                appContext, "engine",
                "langLock=fa (english dictation request overridden)"
            )
        }
        val mode = effectiveMode()
        val delegate: SpeechEngine = when {
            // v0.9.7 hybrid: healthy Shenava + tinyasr present →
            // live tinyasr draft while speaking, Shenava offline
            // final after stop (same single capture).
            mode == SpeechMode.OFFLINE &&
                SpeechSettings.getActivePack(appContext) == Packs.ID_SHENAVA &&
                !shenavaBrokenOrInvalid() &&
                Packs.isReady(appContext, Packs.byId(Packs.ID_TINYASR)) ->
                hybrid()
            mode == SpeechMode.OFFLINE &&
                SpeechSettings.getActivePack(appContext) == Packs.ID_SHENAVA ->
                shenavaAwareDelegate(listener) ?: return
            mode == SpeechMode.OFFLINE -> offlineDelegate()
            else -> online()
        }
        active = delegate
        // Central post-processing: the FINAL transcript from either
        // engine is Persian-cleaned (normalization, punctuation
        // spacing, ZWNJ rules) before any UI surface sees it. Errors
        // are also recorded centrally (v0.5 diagnostics).
        //
        // v0.9: OFFLINE finals additionally go through the optional
        // cloud polish (Gemini text correction, user's own key)
        // BEFORE delivery — the IME must never have text replaced
        // after commit, so polishing happens here, upstream of every
        // surface. Online finals are already Google's; polishing
        // them again would be waste.
        // v0.9.28: Latin tokens dropped by the language lock in
        // this session (partials + final), logged at the final.
        var droppedLatin = 0
        val cleaning = object : SpeechEngine.Listener by listener {
            override fun onPartialResult(text: String) {
                // Language lock on the LIVE draft too: English
                // text must never even flash in the editor.
                val locked = LangLock.filter(text)
                droppedLatin += locked.droppedTokens
                listener.onPartialResult(locked.text)
            }
            override fun onFinalResult(text: String) {
                val locked = LangLock.filter(text)
                droppedLatin += locked.droppedTokens
                ErrLog.log(
                    appContext, "engine",
                    "langLock=fa droppedLatin=$droppedLatin"
                )
                // v0.9.31 «سطح تصحیح دیکته» OFF: raw ASR text
                // lands exactly as heard — no cleaner, no
                // neural ZWNJ, no lexicon/personal, no cloud
                // polish. Only the language lock above applied.
                // (The old speech-correct switch skipped only
                // the lexicon; cleaner+neural still touched the
                // text — Armin's over-correction complaint.)
                val level = KbSettings.getCorrectionLevel(appContext)
                if (level == CorrectionLevel.OFF) {
                    ErrLog.log(
                        appContext, "engine",
                        "correction: level=off raw=1"
                    )
                    listener.onFinalResult(locked.text)
                    return
                }
                val cleaned = PersianTextCleaner.clean(locked.text)
                // v0.9.2: punctuation-pass accounting (same thread
                // as clean() → the stats read is exact).
                val punct = PersianTextCleaner.lastPunctStats
                if (punct.any()) {
                    ErrLog.log(appContext, "punct", "punct fixes: $punct")
                }
                // v0.9.9: internal-lexicon spelling pass on OFFLINE
                // finals — after the cleaner, before commit (and
                // before the optional cloud polish, so Gemini sees
                // the corrected text). Finals arrive on ASR worker
                // threads; the corrector is time-boxed regardless.
                // v0.9.19: the whole offline post-lexicon chain now
                // lives in FinalTextPipeline (neural ZWNJ → re-glue
                // → lexicon → punctuation slot).
                val lexed = if (mode == SpeechMode.OFFLINE) {
                    FinalTextPipeline.processFromCleaned(appContext, cleaned)
                } else {
                    cleaned
                }
                if (mode == SpeechMode.OFFLINE && level != CorrectionLevel.OFF &&
                    TextPolisher.shouldPolish(appContext, lexed)) {
                    listener.onPolishingChanged(true, false)
                    TextPolisher.polish(appContext, lexed) { result, applied ->
                        listener.onPolishingChanged(false, applied)
                        listener.onFinalResult(result)
                    }
                } else {
                    listener.onFinalResult(lexed)
                }
            }
            override fun onError(message: String) {
                ErrLog.log(appContext, "engine", message)
                listener.onError(message)
            }
            override fun onHybridProcessingChanged(processing: Boolean) {
                hybridProcessing = processing
                listener.onHybridProcessingChanged(processing)
                // v0.9.27: a release deferred during the pass
                // runs now — unless a new session already began.
                if (!processing && releasePendingGen == sessionGen) {
                    releasePendingGen = -1
                    releaseEngines()
                }
            }
        }
        try {
            delegate.startListening(cleaning, false)
        } catch (e: Exception) {
            ErrLog.log(appContext, "engine", "startListening: ${e.message}")
            listener.onError(e.message ?: "خطای موتور گفتار")
        }
    }

    override fun stopListening() {
        // v0.9.38: a stop also cancels any busy-queued start.
        sessionGen++
        active?.stopListening()
    }

    /**
     * v0.9.3: forward a mid-session re-baseline to the active
     * delegate when it supports one. The whisper (buffered) engine
     * has no live hypothesis to resurrect text with — its finals
     * are append-only commits — so it silently no-ops.
     */
    fun restartSegment() {
        (active as? SegmentRestartable)?.restartSegment()
    }

    /**
     * Release every created delegate and FORGET it (v0.5). Safe to
     * call at any time — e.g. the IME calls this when the input view
     * finishes, so the process does not sit on hundreds of MB of
     * native recognizer memory while the user is just typing (that
     * memory pressure is what gets IME processes killed by Android's
     * low-memory killer). The next voice session recreates delegates
     * on demand. Also fixes the old release() bug: it forced the
     * lazy delegates into existence just to release them.
     */
    fun releaseEngines() {
        // v0.9.27: never tear the engines down under a running
        // Shenava final pass. onFinishInputView calls this when
        // the keyboard hides; at 07:33:44 in Armin's log that
        // raced the pass, closed the neural ZWNJ session under
        // it (recreated mid-pass) and the correction was lost.
        // Defer to onHybridProcessingChanged(false) instead —
        // a few seconds of residency, then the normal release.
        cancelIdleRelease()
        // v0.9.38: releasing also cancels any busy-queued start.
        sessionGen++
        if (hybridProcessing) {
            releasePendingGen = sessionGen
            ErrLog.log(
                appContext, "engine",
                "releaseEngines: deferred (hybrid pass running)"
            )
            return
        }
        releasePendingGen = -1
        val hadAny = offlineField != null || onlineField != null ||
            streamingVoskField != null || streamingSherpaEngines.isNotEmpty() ||
            bufferedEngines.isNotEmpty() || hybridField != null
        active = null
        hybridField?.let { runCatching { it.release() } }
        hybridField = null
        offlineField?.let { runCatching { it.release() } }
        offlineField = null
        onlineField?.let { runCatching { it.release() } }
        onlineField = null
        streamingVoskField?.let { runCatching { it.release() } }
        streamingVoskField = null
        streamingSherpaEngines.values.forEach { runCatching { it.release() } }
        streamingSherpaEngines.clear()
        bufferedEngines.values.forEach { runCatching { it.release() } }
        bufferedEngines.clear()
        // v0.9.19: the neural ZWNJ session (~110 MB of weights)
        // is released with the engines — it must not sit resident
        // in the IME process between voice sessions.
        runCatching { NeuralTextPasses.close() }
        // v0.7 heartbeat — logged only when something was actually
        // released, so the log is not flooded on every keystroke.
        if (hadAny) ErrLog.log(appContext, "engine", "releaseEngines: موتورها آزاد شدند")
    }

    override fun release() = releaseEngines()

    private companion object {
        const val BUSY_WAIT_MAX_MS = 6_000L
        const val IDLE_RELEASE_MS = 3 * 60_000L
    }
}
