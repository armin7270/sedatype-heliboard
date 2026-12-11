package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import ir.tipstopnetwork.sedatype.ime.CorrectionLevel
import ir.tipstopnetwork.sedatype.ime.KbSettings

/**
 * The single final-text pipeline for offline dictation
 * (v0.9.19). Every offline final — tinyasr-only, buffered
 * Shenava, and the hybrid's segment + whole-session Shenava
 * passes — is produced through here so the stages can never
 * drift apart between call sites:
 *
 *   ASR text
 *     → [PersianTextCleaner.clean]   (normalization, deterministic
 *                                     ZWNJ rules, end punctuation)
 *     → [NeuralTextPasses.applyZwnj] (PerSpaCor neural space/ZWNJ,
 *                                     optional downloadable pack;
 *                                     no-op when absent)
 *     → [PersianTextCleaner.clean]   (re-glue: undo any spacing
 *                                     damage around punctuation —
 *                                     the cleaner is idempotent)
 *     → [LexiconCorrector.correct]   (personal pairs → form fix →
 *                                     confusion → typo, all behind
 *                                     the v0.9.18 protection guards)
 *     → [NeuralTextPasses.applyPunctuation] (reserved slot;
 *                                     PersianPunc is gated, no-op)
 *
 * v0.9.31 «سطح تصحیح دیکته» (مرکز کنترل): the pipeline is
 * level-aware. OFF returns the raw ASR text byte-for-byte —
 * no cleaner, no neural ZWNJ, no lexicon/personal pass (the
 * old «تصحیح املایی گفتار» switch only skipped the lexicon,
 * so the cleaner + neural pass still touched the text and
 * Armin rightly called it over-correction). LOW is the
 * strictest lexicon mode; HIGH is the fuller v0.9.25 mode.
 * Every stage that changes the text is named in the log
 * (`pipeline: level=… cleaner=1 neural=0 lexicon=1`) so the
 * next device log shows exactly which path touched a word.
 */
object FinalTextPipeline {

    /** Full pipeline from a raw ASR transcript. */
    fun process(context: Context, raw: String): String {
        val level = KbSettings.getCorrectionLevel(context)
        if (level == CorrectionLevel.OFF) {
            ErrLog.log(context, "pipeline", "pipeline: level=off raw=1")
            return raw
        }
        val cleaned = PersianTextCleaner.clean(raw)
        return processFromCleaned(
            context, cleaned, level,
            cleanerChanged = cleaned != raw
        )
    }

    /** Pipeline from already-cleaned text (the central listener
     *  cleans first so it can log the punctuation stats). */
    fun processFromCleaned(context: Context, cleaned: String): String =
        processFromCleaned(
            context, cleaned, KbSettings.getCorrectionLevel(context),
            cleanerChanged = false
        )

    private fun processFromCleaned(
        context: Context,
        cleaned: String,
        level: CorrectionLevel,
        cleanerChanged: Boolean
    ): String {
        if (level == CorrectionLevel.OFF) {
            // Defensive: callers that pre-cleaned must not sneak
            // a correction past OFF. The central listener and
            // HybridEngine gate before cleaning, so reaching
            // here with OFF means `cleaned` is already raw.
            ErrLog.log(context, "pipeline", "pipeline: level=off raw=1")
            return cleaned
        }
        // The neural protection spans consult the lexicon; make
        // sure its bounded load has run before the neural stage,
        // not just inside correct() afterwards.
        LexiconCorrector.ensureLoaded(context)
        val neural = NeuralTextPasses.applyZwnj(context, cleaned)
        val reglued = if (neural != cleaned) {
            PersianTextCleaner.clean(neural)
        } else {
            cleaned
        }
        val lexed = LexiconCorrector.correct(context, reglued, level)
        ErrLog.log(
            context, "pipeline",
            "pipeline: level=${level.id} " +
                "cleaner=${if (cleanerChanged) 1 else 0} " +
                "neural=${if (neural != cleaned) 1 else 0} " +
                "lexicon=${if (lexed != reglued) 1 else 0}"
        )
        return NeuralTextPasses.applyPunctuation(context, lexed)
    }
}
