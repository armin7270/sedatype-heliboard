// SPDX-License-Identifier: GPL-3.0-only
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
import android.os.Handler
import android.os.Looper
import ir.tipstopnetwork.sedatype.ime.KbSettings
import ir.tipstopnetwork.sedatype.ime.WhisperSetting
import org.json.JSONArray
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * SedaType dictation — root path only (step 2, 2026-12-16).
 *
 * Exactly one recognizer exists: [TinyAsrSpeechEngine] (tinyasr en-fa,
 * GPL-3.0, fully offline on-device; Silero VAD runs inside tinyasr).
 * Shenava, voting, the extra packs, the online system recognizer and
 * the heavy final-text passes were removed from the main path; the
 * surfaces talk to [DictationEngine] and receive [DictationEvent]s of
 * the single dictation contract (see DictationContract.kt).
 */

/** Persisted dictation settings: only the tinyasr model choice remains. */
object SpeechSettings {
    private const val PREFS = "sedatype_speech"
    private const val KEY_FA_MODEL = "fa_model"

    const val FA_MODEL_STOCK = "stock"
    const val FA_MODEL_LOMBALO = "lombalo"

    /**
     * Which tinyasr TZF model is active: the stock en-fa pack, or the
     * lombalo fine-tune as a separate opt-in option (same engine, same
     * contract — never a second pass over the text).
     */
    fun getFaModel(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_FA_MODEL, FA_MODEL_STOCK) ?: FA_MODEL_STOCK

    fun setFaModel(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_FA_MODEL, id).apply()
    }
}

/**
 * Seam between the UI surfaces (IME voice panel, control-center test)
 * and dictation. Implementations deliver contract events only.
 */
interface SpeechEngine {

    enum class State { MODEL_MISSING, READY, LISTENING, ERROR, UNAVAILABLE }

    val state: State
    val lastError: String?

    /** True once the Persian offline model is present on device. */
    fun isModelDownloaded(): Boolean

    /**
     * Start one dictation session (Persian-only, offline). Returns the
     * session id upfront — even when the start is busy-queued — so the
     * surface can drop late events from a previous session.
     */
    fun startListening(listener: Listener): Long

    /**
     * Stop the running session. BUTTON/SILENCE/APP_SWITCH deliver the
     * final text exactly once (0.3.1: closing the panel or switching
     * apps must not swallow spoken text); only an explicit CANCEL
     * closes without a final. Either way the session closes cleanly
     * and can never emit again.
     */
    fun stopListening(reason: DictationStopReason = DictationStopReason.BUTTON)

    fun release()

    interface Listener {
        /** One contract event; ignore ids that are not your session. */
        fun onEvent(event: DictationEvent)
        fun onStateChanged(state: State)

        /** «حالت نجوا» became active/inactive in this session. */
        fun onWhisperModeChanged(active: Boolean) {}
    }
}

/**
 * Process-wide single-session guard (v0.4.1).
 *
 * The IME panel and the control-center test each own a separate
 * DictationEngine. Without this guard two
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
// Offline engine — tinyasr (the only recognizer)
// =====================================================================

class TinyAsrSpeechEngine(context: Context) : SegmentRestartable {

    /** Raw engine callbacks; [DictationEngine] wraps them in the contract. */
    interface RawListener {
        /** Live update: frozen [committed] prefix + open/tail [tail]. */
        fun onText(committed: String, tail: String)
        fun onFinal(text: String, reason: DictationStopReason)
        fun onError(message: String, reason: DictationStopReason)
        fun onStateChanged(state: SpeechEngine.State)
        fun onWhisperModeChanged(active: Boolean) {}
    }

    private val appContext = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SedaType-ASR").apply { priority = Thread.MAX_PRIORITY }
    }

    @Volatile var state: SpeechEngine.State =
        if (ModelStore.isDownloaded(appContext)) SpeechEngine.State.READY
        else SpeechEngine.State.MODEL_MISSING
        private set
    @Volatile var lastError: String? = null
        private set

    @Volatile private var modelPtr: Long = 0L
    @Volatile private var loadedModelPath: String? = null
    @Volatile private var sessionPtr: Long = 0L
    private val audioEffects = ArrayList<android.media.audiofx.AudioEffect>(3)
    private val listening = AtomicBoolean(false)
    @Volatile private var guardToken = 0
    @Volatile private var listener: RawListener? = null
    @Volatile private var pinnedBigCores = 0
    // v0.9.3: session language (English layout → English-first
    // session) + the re-baseline request flag (see SegmentRestartable).
    @Volatile private var stopReason = DictationStopReason.BUTTON
    private val rebaselineRequested = AtomicBoolean(false)
    // Text to keep as the frozen prefix across a re-baseline
    // (panel word-delete): null = forget everything (user edit).
    @Volatile private var rebaselineKeepText: String? = null

    // v0.9.28 «حالت نجوا»: quiet-voice state for the running session.
    @Volatile var whisperActive = false
        private set
    @Volatile private var whisperSetting = WhisperSetting.OFF



    /**
     * Discard the current segment's hypothesis and start a fresh
     * native session mid-stream (v0.9.3). Only sets a flag — the
     * worker loop performs the recycle on its own thread, between
     * chunks, with the recorder and the session guard untouched.
     */
    override fun restartSegment() {
        if (listening.get()) {
            rebaselineKeepText = null
            rebaselineRequested.set(true)
        }
    }

    /**
     * Re-baseline keeping [text] as the frozen prefix (the panel's
     * word-delete already trimmed the editor to exactly this text):
     * the native session recycles, new speech appends after [text],
     * and the deleted word can never resurrect in the next partial.
     */
    fun restartSegmentKeeping(text: String) {
        if (listening.get()) {
            rebaselineKeepText = text
            rebaselineRequested.set(true)
        }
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

    fun isModelDownloaded(): Boolean =
        ModelStore.isDownloaded(appContext) ||
            (SpeechSettings.getFaModel(appContext) == SpeechSettings.FA_MODEL_LOMBALO &&
                ModelStore.isLombaloDownloaded(appContext))

    fun startListening(listener: RawListener) {
        this.listener = listener
        // Dictation language is locked to Persian (LangLock in
        // DictationEngine); manual English typing is unaffected.
        stopReason = DictationStopReason.BUTTON
        whisperSetting = KbSettings.getWhisperSetting(appContext)
        whisperActive = whisperSetting == WhisperSetting.ON
        rebaselineRequested.set(false)
        if (!isModelDownloaded()) {
            state = SpeechEngine.State.MODEL_MISSING
            listener.onStateChanged(state)
            listener.onError("پکیج زبان فارسی دانلود نشده است", DictationStopReason.ERROR)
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

            // «حالت نجوا»: level measurement + AGC in front of tinyasr.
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
                // Contract feed: frozen prefix and open/tail separately.
                listener?.onText(committed.toString().trim(), lastPartial.trim())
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
                return true
            }

            // Silence stop (contract): after real speech, 5 s of
            // continuous quiet closes the session cleanly with a
            // final; 15 s with no speech at all closes with the
            // no-speech error. Mid-sentence pauses under 5 s are
            // untouched (silence skipping already covers decode cost).
            var speechSeen = false
            var lastSpeechAtMs = android.os.SystemClock.elapsedRealtime()
            var micLost = false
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
                    rebaselineKeepText?.trim()?.takeIf { it.isNotEmpty() }
                        ?.let { committed.append(it) }
                    rebaselineKeepText = null
                    lastPartial = ""
                    fedSinceCommit = 0
                    pushedSilenceMs = 0
                    val nsp = newNativeSession()
                    if (nsp == 0L) break // finish with what little we have
                    sp = nsp
                    sessionPtr = nsp
                    // Fresh baseline: "" after a user edit, or the
                    // kept prefix after panel word-delete (display
                    // unchanged, deleted word cannot resurrect).
                    postPartial(force = true)
                }
                val read = rec.read(shortBuf, 0, shortBuf.size)
                if (read > 0) {
                    // QuietVoice converts PCM→float and, in whisper
                    // mode, lifts quiet speech before tinyasr sees it.
                    // Inactive/OFF is byte-identical to plain conversion.
                    val peak = quietVoice.process(shortBuf, read, floatBuf)
                    whisperActive = quietVoice.active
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
                        // 0.3.8 audit: check the silence-stop BEFORE
                        // skipping, else deep silence never reaches
                        // the 5 s / 15 s stop below and the mic can
                        // stay open until the 5-minute cap.
                        val quietForMs =
                            android.os.SystemClock.elapsedRealtime() - lastSpeechAtMs
                        if ((speechSeen && quietForMs >= SILENCE_STOP_MS) ||
                            (!speechSeen && quietForMs >= NO_SPEECH_STOP_MS)
                        ) {
                            stopReason = DictationStopReason.SILENCE
                            ErrLog.log(
                                appContext, "stream",
                                "silence-stop speechSeen=$speechSeen quietMs=$quietForMs"
                            )
                            break
                        }
                        // Deep silence: drain the recorder, skip the decode.
                        skippedSilenceMs += read * 1000L / sampleRate
                        continue
                    }
                    if (quiet) pushedSilenceMs += read * 1000L / sampleRate else pushedSilenceMs = 0
                    if (!quiet) {
                        speechSeen = true
                        lastSpeechAtMs = android.os.SystemClock.elapsedRealtime()
                    } else {
                        val quietForMs =
                            android.os.SystemClock.elapsedRealtime() - lastSpeechAtMs
                        if ((speechSeen && quietForMs >= SILENCE_STOP_MS) ||
                            (!speechSeen && quietForMs >= NO_SPEECH_STOP_MS)
                        ) {
                            stopReason = DictationStopReason.SILENCE
                            ErrLog.log(
                                appContext, "stream",
                                "silence-stop speechSeen=$speechSeen quietMs=$quietForMs"
                            )
                            break
                        }
                    }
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
                    // Microphone cut / recorder error: close cleanly.
                    micLost = true
                    stopReason = DictationStopReason.MIC_LOST
                    ErrLog.log(appContext, "stream", "mic-lost read=$read")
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

            // 0.3.8 audit: keep the uncommitted tail when the last
            // partial extends the committed prefix (coalescing can
            // leave it undisplayed, so keep-displayed cannot save it).
            val committedText = committed.toString().trim()
            val partialText = lastPartial.trim()
            val finalText = when {
                committedText.isEmpty() -> partialText
                partialText.length > committedText.length &&
                    partialText.startsWith(committedText) -> partialText
                else -> committedText
            }
            state = SpeechEngine.State.READY
            listener?.onStateChanged(state)
            when {
                finalText.isNotEmpty() ->
                    listener?.onFinal(finalText, stopReason)
                micLost ->
                    listener?.onError(
                        "میکروفون قطع شد — دوباره تلاش کنید",
                        DictationStopReason.MIC_LOST
                    )
                else ->
                    listener?.onError(
                        "صدایی تشخیص داده نشد — دوباره تلاش کنید",
                        stopReason
                    )
            }
        } catch (e: SecurityException) {
            fail("مجوز میکروفون داده نشده است", DictationStopReason.MIC_LOST)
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

    private fun fail(
        message: String,
        reason: DictationStopReason = DictationStopReason.ERROR,
    ) {
        lastError = message
        state = SpeechEngine.State.ERROR
        listener?.onStateChanged(state)
        listener?.onError(message, reason)
    }

    fun stopListening(reason: DictationStopReason = DictationStopReason.BUTTON) {
        stopReason = reason
        listening.set(false)
    }

    fun release() {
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
        private const val SILENCE_STOP_MS = 5_000L
        private const val NO_SPEECH_STOP_MS = 15_000L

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
// Dictation engine — the single contract over tinyasr
// =====================================================================

/**
 * Owns the one [TinyAsrSpeechEngine], wraps its raw (committed, tail)
 * updates in a [DictationSession] and applies exactly two light,
 * deterministic text steps — nothing else ever touches the text:
 *  - [LangLock] on partials and final (Persian-only dictation);
 *  - [PersianTextCleaner] on the final only (normalization, definite
 *    ZWNJ rules, basic punctuation — no lexicon guessing).
 * There is no correction level, no second pass and no replacement
 * after the final: the final is delivered once and the session is dead.
 */
class DictationEngine(context: Context) : SpeechEngine {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    // Resettable delegate: a released TinyAsrSpeechEngine has a
    // shut-down worker, so releaseEngines() drops it and the next
    // session builds a fresh one. Construction is light; the native
    // model loads only when a session actually starts (or warmUp).
    private var offlineField: TinyAsrSpeechEngine? = null

    private fun offline(): TinyAsrSpeechEngine =
        offlineField ?: TinyAsrSpeechEngine(appContext).also { offlineField = it }

    @Volatile private var session: DictationSession? = null
    @Volatile private var sessionGen = 0
    // 0.3.8 audit: a busy-queued start must still deliver a
    // terminal event when stopped, else the panel wedges forever.
    @Volatile private var pendingStart:
        Pair<SpeechEngine.Listener, Long>? = null

    override val state: SpeechEngine.State
        get() = offlineField?.state ?: SpeechEngine.State.READY
    override val lastError: String?
        get() = offlineField?.lastError

    /** Pre-loads the tinyasr model so the first dictation is instant. */
    fun warmUp() {
        cancelIdleRelease()
        runCatching { offline().warmUp() }
    }

    // Idle release: hiding the keyboard schedules engine release after
    // a few idle minutes (cancelled by warmUp/start/reopen) instead of
    // reloading the model on every open.
    private var idleReleaseRunnable: Runnable? = null

    fun scheduleIdleRelease(delayMs: Long = IDLE_RELEASE_MS) {
        cancelIdleRelease()
        val r = Runnable {
            idleReleaseRunnable = null
            ErrLog.log(appContext, "engine", "releaseEngines: idle timeout ${delayMs}ms")
            releaseEngines()
        }
        idleReleaseRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    fun cancelIdleRelease() {
        idleReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
        idleReleaseRunnable = null
    }

    override fun isModelDownloaded(): Boolean = offline().isModelDownloaded()

    override fun startListening(listener: SpeechEngine.Listener): Long {
        val sessionId = DictationSessionIds.next()
        sessionGen++
        cancelIdleRelease()
        // Busy fix: the previous session delivers its final/error
        // BEFORE its finally releases the process guard, so a quick
        // mic re-tap used to fail instantly with «موتور دیگری در حال
        // استفاده است». A start that finds the guard held waits
        // (200 ms polls, up to 6 s) for the finishing session;
        // stop/release/a newer start cancel the pending start.
        if (EngineSessionGuard.isBusy() && EngineSessionGuard.heldMs() <= 30_000L) {
            val gen = sessionGen
            val waitStart = android.os.SystemClock.elapsedRealtime()
            ErrLog.log(
                appContext, "engine",
                "busy-wait: guard heldMs=${EngineSessionGuard.heldMs()} — queueing start"
            )
            pendingStart = listener to sessionId
            fun poll() {
                if (gen != sessionGen) return // superseded/stopped
                pendingStart = null
                val waited = android.os.SystemClock.elapsedRealtime() - waitStart
                if (!EngineSessionGuard.isBusy() || waited >= BUSY_WAIT_MAX_MS) {
                    ErrLog.log(appContext, "engine", "busy-retry waitedMs=$waited")
                    startListeningNow(listener, sessionId)
                } else {
                    mainHandler.postDelayed({ poll() }, 200L)
                }
            }
            mainHandler.postDelayed({ poll() }, 200L)
            return sessionId
        }
        startListeningNow(listener, sessionId)
        return sessionId
    }

    private fun startListeningNow(listener: SpeechEngine.Listener, sessionId: Long) {
        val contract = DictationSession(sessionId)
        contract.start()
        session = contract
        var droppedLatin = 0
        val raw = object : TinyAsrSpeechEngine.RawListener {
            override fun onText(committed: String, tail: String) {
                // Language lock on the LIVE draft too: Latin text must
                // never even flash in the editor.
                val lockedCommitted = LangLock.filter(committed)
                val lockedTail = LangLock.filter(tail)
                droppedLatin += lockedCommitted.droppedTokens + lockedTail.droppedTokens
                val events = contract.onEngineText(
                    lockedCommitted.text.trim(), lockedTail.text.trim()
                )
                for (event in events) listener.onEvent(event)
            }

            override fun onFinal(text: String, reason: DictationStopReason) {
                if (!reason.deliversFinal()) {
                    // Explicit cancel (e.g. panel hide already
                    // committed the displayed text synchronously):
                    // never emit a second final for this session.
                    ErrLog.log(
                        appContext, "engine",
                        "final session=${contract.sessionId} reason=$reason " +
                            "committed=false source=cancelled"
                    )
                    contract.onError("", reason)?.let { listener.onEvent(it) }
                    return
                }
                val locked = LangLock.filter(text)
                droppedLatin += locked.droppedTokens
                // Light deterministic normalization only — no lexicon,
                // no neural pass, no cloud. The engine text, cleaned
                // of definite ZWNJ/punctuation issues, is the final.
                val cleaned = PersianTextCleaner.clean(locked.text)
                ErrLog.log(
                    appContext, "engine",
                    "final session=${contract.sessionId} reason=$reason " +
                        "langLock=fa droppedLatin=$droppedLatin chars=${cleaned.length}"
                )
                // Exactly once: a second final returns null here.
                contract.onFinal(cleaned, reason)?.let { listener.onEvent(it) }
            }

            override fun onError(message: String, reason: DictationStopReason) {
                ErrLog.log(appContext, "engine", message)
                contract.onError(message, reason)?.let { listener.onEvent(it) }
            }

            override fun onStateChanged(state: SpeechEngine.State) =
                listener.onStateChanged(state)

            override fun onWhisperModeChanged(active: Boolean) =
                listener.onWhisperModeChanged(active)
        }
        try {
            offline().startListening(raw)
        } catch (e: Exception) {
            ErrLog.log(appContext, "engine", "startListening: ${e.message}")
            contract.onError(
                e.message ?: "خطای موتور گفتار", DictationStopReason.ERROR
            )?.let { listener.onEvent(it) }
        }
    }

    override fun stopListening(reason: DictationStopReason) {
        // A stop also cancels any busy-queued start — and delivers
        // its terminal error so the panel never wedges (0.3.8).
        sessionGen++
        pendingStart?.let { (listener, sessionId) ->
            pendingStart = null
            val contract = DictationSession(sessionId)
            contract.start()
            contract.onError("", reason)?.let { listener.onEvent(it) }
        }
        offlineField?.stopListening(reason)
    }

    /**
     * Mid-session re-baseline (user edited the composing text): the
     * engine discards the current hypothesis and starts a fresh
     * segment without ending the session; the contract sees a Revised
     * to "" and then only newly-spoken words.
     */
    fun restartSegment() {
        offlineField?.restartSegment()
    }

    /** Panel word-delete: keep [text], recycle, never resurrect. */
    fun restartSegmentKeeping(text: String) {
        offlineField?.restartSegmentKeeping(text)
    }

    /**
     * Release the engine and FORGET it; the next session recreates it
     * on demand. Safe at any time (keyboard hidden, memory pressure).
     */
    fun releaseEngines() {
        cancelIdleRelease()
        sessionGen++
        val had = offlineField != null
        offlineField?.let { runCatching { it.release() } }
        offlineField = null
        session = null
        if (had) ErrLog.log(appContext, "engine", "releaseEngines: موتور آزاد شد")
    }

    override fun release() = releaseEngines()

    private companion object {
        const val BUSY_WAIT_MAX_MS = 6_000L
        const val IDLE_RELEASE_MS = 3 * 60_000L
    }
}
