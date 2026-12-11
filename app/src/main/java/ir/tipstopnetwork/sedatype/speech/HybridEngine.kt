package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import ir.tipstopnetwork.sedatype.ime.CorrectionLevel
import ir.tipstopnetwork.sedatype.ime.KbSettings
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hybrid Shenava dictation (v0.9.7) — «پیش‌نویس زنده + متن نهایی شنوا».
 *
 * Armin's complaint: with Shenava active, NOTHING is written while
 * he speaks (v0.9.6 routes Shenava to the offline recognizer, which
 * needs the whole utterance). The hybrid keeps ONE audio capture —
 * the tinyasr engine's — and uses it twice:
 *
 *  (a) LIVE: the tinyasr streaming session runs as usual; its
 *      partials and final are the visible draft (all existing
 *      behaviours apply: edit-rebaseline, word delete, ZWNJ pass).
 *  (b) FINAL: every captured chunk is ALSO accumulated here via
 *      [TinyAsrSpeechEngine.chunkTap]. When the tinyasr final
 *      lands, the buffer goes to Shenava's OfflineRecognizer
 *      ([PackTranscribers.transcribe]); that recognizer is created
 *      lazily inside the finalise call and released immediately
 *      after (v0.9.10 memory diet — during recording the ONLY
 *      resident model is tinyasr); a non-empty result is
 *      Persian-cleaned and offered to the surface via
 *      [SpeechEngine.Listener.onSegmentReplacement]. The surface
 *      applies it only if the user has not edited since (its own
 *      epoch + exact-text guard), so user edits are never
 *      overwritten. Empty/failed Shenava results silently keep
 *      the tinyasr text (hard native failures still flow through
 *      the v0.9.6 shenava_broken handling inside PackTranscribers).
 *
 * The [EngineSessionGuard] is held by the tinyasr engine alone —
 * this wrapper never acquires it separately.
 */
class HybridShenavaEngine(
    context: Context,
    private val tiny: TinyAsrSpeechEngine
) : SpeechEngine, SegmentRestartable {

    private val appContext: Context = context.applicationContext

    // v0.9.31 workerReleased fix: the worker used to be a
    // one-shot val shut down by release(). When the keyboard
    // hid after stopListening but BEFORE the tinyasr final
    // landed, releaseEngines shut this worker down (the
    // deferral only covers a pass already running), so the
    // final's Shenava pass died with
    // `delivered=0 reason=workerReleased` (Armin's 08:39:57
    // log) and the correction was silently lost. The worker
    // is now recreatable: queueing a pass revives it, and the
    // surface's epoch + exact-text guard still decides
    // whether the result may land.
    @Volatile private var workerRef: ExecutorService? = null

    private fun worker(): ExecutorService {
        val w = workerRef
        if (w != null && !w.isShutdown) return w
        return Executors.newSingleThreadExecutor { r ->
            Thread(r, "SedaType-HybridASR")
        }.also { workerRef = it }
    }

    /**
     * v0.9.33: queue a Shenava pass, reviving the worker once
     * if release() shut it down between [worker] and execute
     * (Armin's 0.9.31 log still had several
     * `delivered=0 reason=workerReleased` — the recreatable
     * worker narrowed the race but did not close it). Returns
     * false only when even the revived worker rejects.
     */
    private fun executePass(block: () -> Unit): Boolean {
        return try {
            worker().execute(block)
            true
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            workerRef = null
            try {
                worker().execute(block)
                ErrLog.log(
                    appContext, "hybrid",
                    "hybrid: worker revived after release race"
                )
                true
            } catch (e2: Exception) {
                false
            }
        }
    }

    private val chunks = ArrayList<FloatArray>()
    private var bufferedSamples = 0
    private val sessionSeq = AtomicInteger(0)
    @Volatile private var replaceInvalidated = false
    @Volatile private var outer: SpeechEngine.Listener? = null
    // v0.9.14 (FIX A): the CLEANED tinyasr draft of the current
    // segment — exactly the string the surface commits and
    // stores as its replacement-guard baseline (lastFinalText).
    // The raw draft is never forwarded anymore: cleanup used to
    // happen only downstream of this forward, so the committed
    // text and the text this engine accounted for could diverge
    // (lexicon/ZWNJ mutations) around the guard comparison.
    // v0.9.18: a segment pass landing after the final rewrites
    // this draft in place and pushes it to the surface via
    // onGuardRebaseline, keeping the two in sync.
    @Volatile private var baselineDraft = ""

    // ---------------------------------------------------------------
    // v0.9.17: segment-wise Shenava correction.
    //
    // Armin's complaint: dictation corrected only at the END of
    // a session is useless when he sends mid-dictation with an
    // app's own send button (the IME never sees that send — an
    // Android limitation). So at every tinyasr segment rotation
    // (~8 s) the just-CLOSED segment immediately gets the full
    // offline Shenava pass on its own audio slice; the corrected
    // text replaces the segment's prefix in every partial this
    // engine forwards from then on, so everything except the
    // still-open tail is already corrected in the editor.
    // ---------------------------------------------------------------
    private val segLock = Any()
    private val segChunks = ArrayList<FloatArray>()
    private var segBufferedSamples = 0
    private val closedOriginal = StringBuilder()
    // v0.9.18: corrected text is kept PER SEGMENT (slot i =
    // segment i's corrected text, initialised to its original
    // delta). Segments register synchronously at tap time, so
    // [closedOriginal] is always complete; a slot is swapped
    // when its async Shenava pass lands.
    private val segSlots = ArrayList<String>()
    @Volatile private var segEpoch = 0
    private var lastTinyDisplay = ""

    /** Concatenated corrected closed-segment prefix. Caller holds [segLock]. */
    private fun closedCorrectedText(): String {
        val sb = StringBuilder()
        for (s in segSlots) sb.append(s)
        return sb.toString()
    }

    override val state: SpeechEngine.State get() = tiny.state
    override val lastError: String? get() = tiny.lastError

    override fun isModelDownloaded(): Boolean =
        Packs.isReady(appContext, Packs.byId(Packs.ID_SHENAVA)) &&
            tiny.isModelDownloaded()

    private val tap: (FloatArray, Int) -> Unit = { samples, count ->
        val copy = if (count == samples.size) samples else samples.copyOf(count)
        synchronized(chunks) {
            if (bufferedSamples < MAX_SAMPLES) {
                chunks.add(copy)
                bufferedSamples += count
            }
        }
        // v0.9.17: the same chunk also feeds the current
        // segment's slice (rotations cut it into segments).
        synchronized(segLock) {
            if (segBufferedSamples < MAX_SAMPLES) {
                segChunks.add(copy)
                segBufferedSamples += count
            }
        }
    }

    /** v0.9.17: drain the current segment's audio slice. */
    private fun takeSegBuffer(): FloatArray {
        synchronized(segLock) {
            val out = FloatArray(segBufferedSamples)
            var pos = 0
            for (c in segChunks) {
                c.copyInto(out, pos)
                pos += c.size
            }
            segChunks.clear()
            segBufferedSamples = 0
            return out
        }
    }

    /** v0.9.17: reset all segment-correction state (new session / user edit). */
    private fun resetSegments() {
        synchronized(segLock) {
            segChunks.clear()
            segBufferedSamples = 0
            closedOriginal.setLength(0)
            segSlots.clear()
            lastTinyDisplay = ""
        }
    }

    /**
     * v0.9.17: swap the corrected closed-segment prefix into a
     * tinyasr display string. Caller must hold [segLock]. Falls
     * back to the untouched display when the prefix no longer
     * matches (safe no-op).
     */
    private fun rewriteLocked(display: String): String {
        if (closedOriginal.isEmpty() || display.isEmpty()) return display
        val orig = closedOriginal.toString()
        return if (display.startsWith(orig)) {
            closedCorrectedText() + display.substring(orig.length)
        } else {
            display
        }
    }

    /**
     * v0.9.17: tinyasr closed a segment (rotation). Snapshot
     * its audio slice and queue the Shenava pass on the hybrid
     * worker (single thread → segments register in order). The
     * pass result replaces the segment in the closed-prefix
     * bookkeeping; the next forwarded partial — and an immediate
     * re-emit when the display changes — carry the correction.
     */
    private val segTap: (String) -> Unit = { delta ->
        val audio = takeSegBuffer()
        val epoch = segEpoch
        // v0.9.18: register the segment SYNCHRONOUSLY (its slot
        // holds the original delta until the pass lands). The
        // 0.9.17 code registered inside the async worker task —
        // a final arriving in between (Enter pressed right
        // after a rotation) rewrote against an INCOMPLETE
        // closed prefix, so the committed final and the
        // surface's guard baseline diverged from the corrected
        // text and the Shenava final pass was dropped.
        val slot = synchronized(segLock) {
            closedOriginal.append(delta)
            segSlots.add(delta)
            segSlots.size - 1
        }
        // v0.9.33: executePass revives a release-raced worker
        // once; the slot already holds the original delta, so
        // even a total queue failure keeps prefix bookkeeping
        // consistent.
        executePass {
                var correctedDelta = delta
                var combineInfo = ""
                // v0.9.31: correction OFF = no Shenava segment
                // replacement either (the corrected=1 segments
                // in Armin's 08:39 log were this pass). The raw
                // tinyasr delta stands exactly as heard.
                val level = KbSettings.getCorrectionLevel(appContext)
                if (level != CorrectionLevel.OFF &&
                    epoch == segEpoch && audio.size >= 1600 && delta.isNotBlank()
                ) {
                    try {
                        val raw = PackTranscribers.transcribe(
                            appContext, Packs.byId(Packs.ID_SHENAVA), audio,
                            whisper = tiny.whisperActive,
                            // v0.9.37: same 4-thread config as
                            // the final pass so both reuse the
                            // ONE cached recognizer (no reload
                            // between segment and final).
                            threads = 4
                        )?.let { LangLock.filter(it).text }
                        if (!raw.isNullOrBlank()) {
                            val c = FinalTextPipeline.process(
                                appContext, raw
                            ).trim()
                            if (c.isNotEmpty()) {
                                // v0.9.33 ROVER-lite: vote tinyasr
                                // delta vs Shenava instead of
                                // wholesale replacement (the
                                // sanity gate lives inside).
                                val combined = EngineCombine.combine(
                                    delta.trim(), c, level
                                ) { w ->
                                    LexiconCorrector.isProtectedToken(
                                        appContext, w
                                    )
                                }
                                combineInfo =
                                    " agree=${combined.agree}" +
                                        " disagree=${combined.disagree}" +
                                        " choseTiny=${combined.choseTiny}" +
                                        " choseShenava=${combined.choseShenava}" +
                                        " combineRejected=" +
                                        if (combined.rejected) 1 else 0
                                if (!combined.rejected &&
                                    combined.text.isNotEmpty()
                                ) {
                                    correctedDelta =
                                        (if (delta.startsWith(" ")) " " else "") +
                                            combined.text
                                }
                            }
                        }
                    } catch (e: Exception) {
                        ErrLog.log(appContext, "hybrid", "segment pass: ${e.message}")
                    }
                }
                var emit: String? = null
                var rebase: String? = null
                synchronized(segLock) {
                    if (epoch == segEpoch && slot in segSlots.indices) {
                        segSlots[slot] = correctedDelta
                        if (correctedDelta != delta) {
                            val rewritten = rewriteLocked(lastTinyDisplay)
                            if (rewritten != lastTinyDisplay) emit = rewritten
                            // v0.9.18: the final may already
                            // have been delivered with this
                            // segment uncorrected — rebaseline
                            // the guard baseline to the
                            // corrected text so the pending
                            // Shenava final pass stays
                            // applicable (notably at Enter).
                            if (baselineDraft.isNotEmpty()) {
                                val rb = rewriteLocked(baselineDraft)
                                if (rb != baselineDraft) {
                                    baselineDraft = rb
                                    rebase = rb
                                }
                            }
                        }
                    }
                }
                ErrLog.log(
                    appContext, "hybrid",
                    "segment: source=shenavaSegment level=${level.id} " +
                        "chars=${delta.length} " +
                        "corrected=${if (correctedDelta != delta) 1 else 0}" +
                        combineInfo
                )
                emit?.let { outer?.onPartialResult(it) }
                rebase?.let {
                    ErrLog.log(appContext, "hybrid", "hybrid: guard rebaselined")
                    outer?.onGuardRebaseline(it)
                }
        }
    }

    private fun takeBuffer(): FloatArray {
        synchronized(chunks) {
            val out = FloatArray(bufferedSamples)
            var pos = 0
            for (c in chunks) {
                c.copyInto(out, pos)
                pos += c.size
            }
            chunks.clear()
            bufferedSamples = 0
            return out
        }
    }

    private fun clearBuffer() {
        synchronized(chunks) {
            chunks.clear()
            bufferedSamples = 0
        }
    }

    private val tinyListener = object : SpeechEngine.Listener {
        override fun onPartialResult(text: String) {
            // v0.9.17: forward with the corrected closed-segment
            // prefix swapped in (tinyasr itself keeps emitting
            // its original committed text).
            val out = synchronized(segLock) {
                lastTinyDisplay = text
                rewriteLocked(text)
            }
            outer?.onPartialResult(out)
        }

        override fun onStateChanged(state: SpeechEngine.State) {
            outer?.onStateChanged(state)
        }

        override fun onWhisperModeChanged(active: Boolean) {
            outer?.onWhisperModeChanged(active)
        }

        override fun onError(message: String) {
            // v0.9.38 Shenava rescue: tinyasr heard nothing
            // («صدایی تشخیص داده نشد», avgRmsDb≈-50 in Armin's
            // 0.9.36 log — quiet speech its VAD/silence-skipper
            // dropped) but the hybrid tap captured the WHOLE
            // utterance and Shenava is warm. If the buffer
            // actually carries speech energy, run Shenava on it
            // and deliver THAT as the final instead of the
            // error. True silence (low RMS/peak) forwards the
            // error immediately, exactly as before.
            if (!message.startsWith("صدایی تشخیص داده نشد")) {
                outer?.onError(message)
                return
            }
            val samples = takeBuffer()
            var sumSq = 0.0
            var peak = 0.0
            for (v in samples) {
                sumSq += v.toDouble() * v.toDouble()
                val a = if (v < 0) -v.toDouble() else v.toDouble()
                if (a > peak) peak = a
            }
            val rms = if (samples.isNotEmpty()) {
                kotlin.math.sqrt(sumSq / samples.size)
            } else 0.0
            // -55 dBFS RMS / -42 dBFS peak: below this it really
            // is room silence, not quiet speech.
            if (samples.size < 8000 || rms < 0.0018 || peak < 0.008) {
                ErrLog.log(
                    appContext, "hybrid",
                    "hybrid: rescue=0 reason=silence " +
                        "samples=${samples.size} rms=$rms peak=$peak"
                )
                outer?.onError(message)
                return
            }
            val target = outer
            if (target == null) return
            val seq = sessionSeq.get()
            val level = KbSettings.getCorrectionLevel(appContext)
            target.onHybridProcessingChanged(true)
            val queued = executePass {
                var delivered = false
                try {
                    val raw = PackTranscribers.transcribe(
                        appContext, Packs.byId(Packs.ID_SHENAVA),
                        samples, whisper = tiny.whisperActive,
                        threads = 4
                    )?.let { LangLock.filter(it).text }
                    if (!raw.isNullOrBlank() &&
                        seq == sessionSeq.get() && !replaceInvalidated
                    ) {
                        // Correction OFF: Shenava is the ASR of
                        // last resort here, not a corrector —
                        // its raw text lands untouched (only
                        // the language lock above applied).
                        val text = if (level == CorrectionLevel.OFF) {
                            raw.trim()
                        } else {
                            FinalTextPipeline.process(appContext, raw)
                                .trim()
                        }
                        if (text.isNotEmpty()) {
                            baselineDraft = text
                            target.onFinalResult(text)
                            delivered = true
                        }
                    }
                } catch (e: Exception) {
                    ErrLog.log(
                        appContext, "hybrid",
                        "rescue pass: ${e.message}"
                    )
                } finally {
                    ErrLog.log(
                        appContext, "hybrid",
                        "hybrid: rescue=${if (delivered) 1 else 0} " +
                            "level=${level.id} rms=$rms peak=$peak"
                    )
                    target.onHybridProcessingChanged(false)
                    if (!delivered && seq == sessionSeq.get()) {
                        target.onError(message)
                    }
                }
            }
            if (!queued) {
                target.onHybridProcessingChanged(false)
                target.onError(message)
            }
        }

        override fun onFinalResult(text: String) {
            // The final is the new reference point: edits made
            // BEFORE it belong to the discarded segment and must
            // not block this segment's replacement; edits after
            // it (restartSegment during the Shenava pass) do.
            replaceInvalidated = false
            val target = outer
            // v0.9.17: the final text first gets the corrected
            // closed-segment prefix (the still-open tail is the
            // only part the whole-session pass below still owns).
            val segRewritten = synchronized(segLock) { rewriteLocked(text) }
            // v0.9.14 (FIX A): clean the draft FIRST (same
            // cleaner + lexicon pipeline the surface expects),
            // keep it as the segment baseline, and deliver the
            // CLEANED text — the surface's guard baseline
            // (lastFinalText) and the editor content are then
            // this exact string by construction. (The central
            // listener in ModeSpeechEngine re-runs the same
            // deterministic passes on it; they are idempotent.)
            val cleanedDraft = FinalTextPipeline.process(
                appContext, segRewritten
            )
            baselineDraft = cleanedDraft
            // The tinyasr final is delivered FIRST — it is the
            // visible fallback text, committed by the surface.
            target?.onFinalResult(cleanedDraft)
            val samples = takeBuffer()
            // v0.9.31: correction OFF keeps the raw tinyasr
            // final — no whole-session Shenava replacement.
            if (KbSettings.getCorrectionLevel(appContext) ==
                CorrectionLevel.OFF
            ) {
                ErrLog.log(
                    appContext, "hybrid",
                    "hybrid: source=shenavaFinal level=off " +
                        "tinyasrChars=${cleanedDraft.length} " +
                        "shenavaChars=0 replaced=0 reason=correctionOff"
                )
                return
            }
            if (target == null || samples.size < 1600) {
                ErrLog.log(
                    appContext, "hybrid",
                    "hybrid: tinyasrChars=${cleanedDraft.length} shenavaChars=0 replaced=0"
                )
                return
            }
            val seq = sessionSeq.get()
            val level = KbSettings.getCorrectionLevel(appContext)
            target.onHybridProcessingChanged(true)
            val queued = executePass {
                    var replaced = 0
                    var shenavaChars = 0
                    var combineInfo = ""
                    var beforePss = -1
                    var afterPss = -1
                    try {
                        // v0.9.10 memory diet: the Shenava
                        // OfflineRecognizer does NOT exist yet at
                        // this point — PackTranscribers creates it
                        // inside the transcribe call (finalise time)
                        // and releases it before returning. During
                        // recording only tinyasr was resident.
                        beforePss = ExitInfo.pssMb(appContext)
                        val raw = PackTranscribers.transcribe(
                            appContext, Packs.byId(Packs.ID_SHENAVA), samples,
                            whisper = tiny.whisperActive,
                            threads = 4
                        )?.let { LangLock.filter(it).text }
                        afterPss = ExitInfo.pssMb(appContext)
                        if (!raw.isNullOrBlank()) {
                            // v0.9.9: lexicon pass on the Shenava
                            // replacement too (same pipeline as a
                            // normal offline final).
                            val cleaned = FinalTextPipeline.process(
                                appContext, raw
                            )
                            shenavaChars = cleaned.length
                            // v0.9.33 ROVER-lite: the delivered
                            // text is the VOTE of tinyasr draft
                            // and Shenava, not Shenava wholesale.
                            // Agreement keeps the word, lexicon
                            // arbitrates disagreements, LOW
                            // never touches a healthy word.
                            val combined = if (cleaned.isNotEmpty()) {
                                EngineCombine.combine(
                                    cleanedDraft, cleaned, level
                                ) { w ->
                                    LexiconCorrector.isProtectedToken(
                                        appContext, w
                                    )
                                }
                            } else null
                            if (combined != null) {
                                combineInfo =
                                    " agree=${combined.agree}" +
                                        " disagree=${combined.disagree}" +
                                        " choseTiny=${combined.choseTiny}" +
                                        " choseShenava=${combined.choseShenava}" +
                                        " combineRejected=" +
                                        if (combined.rejected) 1 else 0
                            }
                            val deliver = combined?.text?.takeIf {
                                it.isNotEmpty() && it != cleanedDraft
                            }
                            if (deliver != null &&
                                seq == sessionSeq.get() && !replaceInvalidated
                            ) {
                                target.onSegmentReplacement(deliver)
                                replaced = 1
                            } else if (cleaned.isNotEmpty() &&
                                deliver == null
                            ) {
                                // Engines agree (or the sanity
                                // gate rejected Shenava): the
                                // committed draft already IS the
                                // combined text — name it, so
                                // replaced=0 is not read as a
                                // lost pass.
                                ErrLog.log(
                                    appContext, "hybrid",
                                    "hybrid-guard: delivered=0 reason=" +
                                        if (combined?.rejected == true) {
                                            "combineRejected"
                                        } else "enginesAgree"
                                )
                            } else if (cleaned.isNotEmpty()) {
                                // v0.9.27: name the drop reason —
                                // a silent replaced=0 (07:33:45 in
                                // Armin's log, releaseEngines raced
                                // the pass) was indistinguishable
                                // from Shenava returning nothing.
                                ErrLog.log(
                                    appContext, "hybrid",
                                    "hybrid-guard: delivered=0 reason=" +
                                        if (replaceInvalidated) "invalidated"
                                        else "staleSession"
                                )
                            }
                        }
                    } catch (e: Exception) {
                        ErrLog.log(appContext, "hybrid", "hybrid pass: ${e.message}")
                    } finally {
                        ErrLog.log(
                            appContext, "hybrid",
                            "hybrid: tinyasrChars=${cleanedDraft.length} " +
                                "shenavaChars=$shenavaChars replaced=$replaced" +
                                combineInfo
                        )
                        if (beforePss >= 0) {
                            ErrLog.log(
                                appContext, "mem",
                                "mem hybrid: beforeShenavaPass PSS=${beforePss}MB " +
                                    "afterRelease PSS=${afterPss}MB"
                            )
                        }
                        target.onHybridProcessingChanged(false)
                    }
            }
            if (!queued) {
                // v0.9.17 (ج): log the dropped replacement on
                // EVERY finalisation path, not just enter-finalise.
                ErrLog.log(
                    appContext, "hybrid",
                    "hybrid-guard: delivered=0 reason=workerReleased"
                )
                target.onHybridProcessingChanged(false)
            }
        }
    }

    override fun startListening(listener: SpeechEngine.Listener, english: Boolean) {
        // v0.9.37: warm the Shenava recognizer up on the hybrid
        // worker NOW, in parallel with his speech — the 0.9.35
        // log's loadMs up to 4788 / rtf 2.12 meant every pass
        // reloaded the model and replacements landed seconds
        // late. Correction OFF needs no Shenava at all.
        if (KbSettings.getCorrectionLevel(appContext) !=
            CorrectionLevel.OFF
        ) {
            val whisperOn = KbSettings.getWhisperSetting(appContext) ==
                ir.tipstopnetwork.sedatype.ime.WhisperSetting.ON
            executePass {
                PackTranscribers.warmUpOffline(
                    appContext, Packs.byId(Packs.ID_SHENAVA),
                    whisper = whisperOn, threads = 4
                )
            }
        }
        outer = listener
        replaceInvalidated = false
        baselineDraft = ""
        sessionSeq.incrementAndGet()
        segEpoch++
        resetSegments()
        clearBuffer()
        tiny.chunkTap = tap
        tiny.segmentTap = segTap
        // v0.9.28: dictation locked to Persian.
        tiny.startListening(tinyListener, false)
    }

    override fun stopListening() {
        tiny.stopListening()
    }

    /**
     * Mid-session user edit: the tinyasr segment restarts as usual,
     * and the recorded audio for the discarded segment is dropped
     * too — the Shenava final must only cover post-edit speech.
     * An edit after the final invalidates the pending replacement.
     */
    override fun restartSegment() {
        replaceInvalidated = true
        // v0.9.17: pending segment passes belong to the
        // discarded pre-edit text — invalidate + reset.
        segEpoch++
        resetSegments()
        clearBuffer()
        tiny.restartSegment()
    }

    override fun release() {
        // v0.9.27: do NOT invalidate an in-flight final pass.
        // The old release() bumped sessionSeq, so when
        // onFinishInputView -> releaseEngines raced the Shenava
        // pass (user hid the keyboard / sent with the app's own
        // button while it ran), the finished correction was
        // dropped by the seq check (07:33:44-45: releaseEngines,
        // then hybrid replaced=0). worker.shutdown() still runs
        // the queued pass to completion, and the surface's
        // epoch + exact-text guard decides whether the result
        // may land — a new session's text can never match the
        // old final verbatim, so this stays safe. New sessions
        // bump the seq in startListening; user edits invalidate
        // via restartSegment.
        segEpoch++
        tiny.chunkTap = null
        tiny.segmentTap = null
        runCatching { tiny.release() }
        // v0.9.38: do NOT evict Shenava here. The recognizer
        // stays warm across sessions (preloaded on panel open,
        // loadMs=0 cached=1 on every later pass) and is evicted
        // only on memory pressure / 10 min idle / explicit
        // closePack — see PackTranscribers class doc. Evicting
        // at every release was the 1464–4788 ms reload in
        // Armin's 0.9.36 log.
        ErrLog.log(
            appContext, "hybrid",
            "hybrid: shenava keepWarm=1 warm=" +
                if (PackTranscribers.isOfflineWarm(Packs.ID_SHENAVA)) 1 else 0
        )
        workerRef?.shutdown()
    }

    private companion object {
        const val MAX_SAMPLES = 16000 * 180 // same 180 s cap as AudioBufferRecorder
    }
}
