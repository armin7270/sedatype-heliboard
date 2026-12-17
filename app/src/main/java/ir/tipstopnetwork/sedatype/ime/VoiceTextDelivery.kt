// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.ime

import ir.tipstopnetwork.sedatype.speech.PersianTextCleaner

/**
 * Pure delivery state machine for cumulative dictation hypotheses.
 *
 * The speech engines always emit the WHOLE current hypothesis, never a
 * delta. HeliBoard's suggestion machinery may finish/shrink the editor's
 * composing span between two partials (restartSuggestions sets the
 * composing region to only the word at the cursor), so relying on
 * setComposingText alone accumulates every partial in the editor.
 * Therefore every delivery is planned as an exact replacement of the
 * previously displayed text: the surface verifies that exact text is
 * still right before the cursor, deletes it, and only then writes the
 * new hypothesis. If verification fails (user edited/moved), nothing
 * is appended — cumulative text is never blindly committed.
 *
 * Step 2: there is no post-final replacement kind anymore — the final
 * is committed exactly once and never rewritten afterwards.
 */
class VoiceTextDelivery {

    enum class Kind { PARTIAL, FINAL, CLEAR }

    data class Plan(
        val oldText: String,
        val newText: String,
        val commit: Boolean,
        val kind: Kind,
        /** True when the user themselves edited (word delete). */
        val userEdit: Boolean = false,
        /**
         * True when the engine final was SHORTER than the displayed
         * text and the fuller displayed text was kept instead
         * (0.3.4 device log: partials showed 98 chars, the engine
         * final carried only the 61-char committed prefix — the
         * open tail was missing — and append_final re-inserted it).
         */
        val keptDisplayedOverShorterFinal: Boolean = false,
        /** Engine-final char count before the keep rule (-1 = n/a). */
        val engineFinalChars: Int = -1,
    )

    /** Text currently shown in the editor for this dictation session. */
    var displayedText: String = ""
        private set

    /**
     * Last non-empty text actually shown this session (0.3.2 device
     * log): the engine revised a 21-char Persian partial down to a
     * Latin-only hypothesis, LangLock filtered it to "", the empty
     * partial cleared the editor, and the empty final then committed
     * chars=0 — the spoken text vanished on app switch. Hard rule:
     * an empty partial/final NEVER erases non-empty displayed text;
     * this snapshot is what an empty final commits instead.
     */
    var lastNonEmptySnapshot: String = ""
        private set

    var finalDelivered: Boolean = false
        private set

    /**
     * 0.3.4: the user sent the message while dictation was still
     * active (field cleared under us). The session is closed for
     * good: a late partial/final of THIS session must never put
     * the sent text back into the field. Only reset() (a fresh
     * session) reopens delivery.
     */
    var closedAfterSend: Boolean = false
        private set

    fun reset() {
        displayedText = ""
        lastNonEmptySnapshot = ""
        finalDelivered = false
        closedAfterSend = false
    }

    /** Send-while-dictating: close this session, commit nothing more. */
    fun closeAfterSend() {
        closedAfterSend = true
    }

    /**
     * Cumulative partial -> replace previous partial in composing.
     * An empty partial never clears non-empty displayed text (see
     * [lastNonEmptySnapshot]); it is dropped and the snapshot stays.
     */
    fun planPartial(text: String): Plan? {
        if (finalDelivered || closedAfterSend) return null
        if (text.isEmpty() && displayedText.isNotEmpty()) return null
        // 0.3.6 branch-3 device fix: the live partial IS what gets
        // sent when the user sends mid-dictation (17 Dec: «نمی‌روم
        // خانه‌ها نقطه.» / «حالت چطوره علامت سوال.» arrived raw
        // because cleanup ran only on the final, which the send
        // then dropped). Clean the displayed hypothesis too —
        // deterministic and idempotent, so final == displayed.
        val effective = if (text.isEmpty()) text
            else PersianTextCleaner.clean(text)
        if (effective == displayedText) return null
        return Plan(displayedText, effective, commit = false, kind = Kind.PARTIAL)
    }

    /**
     * The user's own edit of the live text (panel word-delete). This
     * is the only partial-shaped path allowed to shrink to "" — and
     * it moves the snapshot with it, so a later empty final cannot
     * resurrect a word the user deleted.
     */
    fun planUserEdit(text: String): Plan? {
        if (finalDelivered || closedAfterSend) return null
        if (text == displayedText) return null
        return Plan(displayedText, text, commit = false, kind = Kind.PARTIAL,
            userEdit = true)
    }

    /**
     * Final -> replace the live partial and commit exactly once. An
     * empty final with a non-empty snapshot commits the snapshot
     * instead of erasing what the user already saw.
     *
     * 0.3.4 hard rule (device log 18:20): the engine final is only
     * the committed prefix (SpeechEngine finalText = committed,
     * open tail excluded), so it can be SHORTER than the displayed
     * committed+tail text. A shorter final — prefix, tail segment,
     * or any shorter revision without a contractual confidence
     * signal, which the contract does not carry — NEVER cuts the
     * fuller displayed text and never re-appends a segment of it:
     * the displayed text commits exactly once instead. A final at
     * least as long as the displayed text is a genuine full
     * revision/extension and replaces it as before.
     *
     * 0.3.5 branch-3 device fixes: EVERY commit path goes through
     * here — engine final, panel-hide/APP_SWITCH, error close,
     * empty-final snapshot, keep-displayed — so the branch-3
     * cleanup (ZWNJ, spoken punctuation, Persian digits) is applied
     * to the effective text right here, exactly once. Before, only
     * the engine final was cleaned in DictationEngine, so a
     * panel-hide commit kept the raw partial («نمیرم خانه‌ها نقطه»,
     * «حالت چطوره؟ سوال»). The cleaner is idempotent, so an
     * already-cleaned engine final passes through unchanged.
     */
    fun planFinal(text: String): Plan? {
        if (finalDelivered || closedAfterSend) return null
        val shown = displayedText.ifEmpty { lastNonEmptySnapshot }
        val shorter = text.isNotEmpty() && shown.isNotEmpty() &&
            text.length < shown.length
        val raw = when {
            text.isEmpty() -> lastNonEmptySnapshot
            shorter -> shown
            else -> text
        }
        val effective = if (raw.isEmpty()) raw
            else PersianTextCleaner.clean(raw)
        return Plan(
            displayedText, effective, commit = true, kind = Kind.FINAL,
            keptDisplayedOverShorterFinal = shorter,
            engineFinalChars = text.length,
        )
    }

    /** Cancel/error -> remove the live partial, commit nothing. */
    fun planClear(): Plan? {
        if (finalDelivered || closedAfterSend || displayedText.isEmpty()) return null
        return Plan(displayedText, "", commit = false, kind = Kind.CLEAR)
    }

    /** Call only after the editor accepted [plan] (exact-old verified). */
    fun confirm(plan: Plan) {
        displayedText = plan.newText
        when {
            // User's own edit defines the snapshot, even down to "".
            plan.userEdit -> lastNonEmptySnapshot = plan.newText
            plan.newText.isNotEmpty() -> lastNonEmptySnapshot = plan.newText
        }
        if (plan.kind == Kind.FINAL) finalDelivered = true
    }
}

/**
 * Pure auto-start decision for the keyboard mic key (0.3.2, Armin's
 * request): tapping the mic icon opens the panel AND starts dictation
 * immediately — no separate start button. Sensitive fields stay
 * locked; missing permission/model shows the existing guidance and
 * never starts a fake recording.
 */
object VoiceAutoStart {

    enum class Decision { START, SHOW_GUIDANCE, ALREADY_LISTENING }

    fun decide(
        sensitiveField: Boolean,
        micPermission: Boolean,
        modelsReady: Boolean,
        alreadyListening: Boolean,
        finalInFlight: Boolean,
    ): Decision = when {
        alreadyListening || finalInFlight -> Decision.ALREADY_LISTENING
        sensitiveField || !micPermission || !modelsReady ->
            Decision.SHOW_GUIDANCE
        else -> Decision.START
    }
}

/**
 * Pure guard decision for one delivery plan (0.3.1 device-log fix).
 *
 * Session 2 of the 0.3.0 log: partials were shown, then the editor
 * reported nothing before the cursor (composing finished/cleared by
 * the app switch) and the old guard skipped the write, losing the
 * spoken text. Rules now:
 *  - exact old text before cursor -> replace it (the normal path);
 *  - FINAL + same field + nothing before cursor + old/final text not
 *    sitting after the cursor -> append-commit the final once;
 *  - FINAL into a different field, or any write into a sensitive
 *    field, or a partial whose old text is gone -> drop, with a
 *    distinct reason the surface logs. Never blind-append partials.
 */
object DeliveryGuard {

    enum class Action {
        EXACT_REPLACE, APPEND_FINAL, DROP_FIELD_CHANGED,
        DROP_SENSITIVE, DROP_MISMATCH, DROP_SENT_OR_CLEARED,
    }

    fun decide(
        kind: VoiceTextDelivery.Kind,
        oldText: String,
        newText: String,
        before: String?,
        after: String?,
        sameField: Boolean,
        sensitive: Boolean,
        /**
         * Kept for call-site compatibility; since 0.3.5 it no
         * longer enables append-rescue (see below).
         */
        appendFinalAllowed: Boolean = true,
    ): Action {
        if (sensitive && kind != VoiceTextDelivery.Kind.CLEAR) {
            return Action.DROP_SENSITIVE
        }
        // 0.3.8 audit: a field change mid-dictation must never
        // receive the text, even before the first partial.
        if (!sameField && kind != VoiceTextDelivery.Kind.CLEAR) {
            return Action.DROP_FIELD_CHANGED
        }
        if (oldText.isEmpty()) return Action.EXACT_REPLACE
        if (before != null && before.length == oldText.length &&
            fold(before) == fold(oldText)
        ) {
            return Action.EXACT_REPLACE
        }
        if (kind == VoiceTextDelivery.Kind.FINAL) {
            if (!sameField) return Action.DROP_FIELD_CHANGED
            val afterText = after.orEmpty()
            val oldAfterCursor = afterText.isNotEmpty() &&
                (fold(afterText).startsWith(fold(oldText)) ||
                    (newText.isNotEmpty() && fold(afterText).startsWith(fold(newText))))
            if (before.isNullOrEmpty() && !oldAfterCursor) {
                // 0.3.5 device log 20:35: the user sent mid-recording,
                // the field cleared, then panel-hide committed the
                // displayed 47 chars with append_final straight back
                // into the empty field («دوباره برگشت»). An empty
                // before-cursor cannot distinguish "app switch ate
                // the composing span" from "message sent / field
                // cleared", and Armin's hard rule is sent text never
                // returns. So append-rescue is gone: a final may
                // only write when the displayed text is proven still
                // in this field (exact replace above). The drop is
                // logged with its reason by the surface.
                return Action.DROP_SENT_OR_CLEARED
            }
        }
        return Action.DROP_MISMATCH
    }

    /** Same folding the panel used: ZWNJ/NBSP and Arabic letter forms. */
    fun fold(s: String): String = buildString(s.length) {
        for (ch in s) append(
            when (ch) {
                '‌', ' ' -> ' '
                'ي' -> 'ی'
                'ك' -> 'ک'
                'ة' -> 'ه'
                'ؤ' -> 'و'
                else -> ch
            }
        )
    }
}

/**
 * Pure send-while-dictating detection (0.3.4, Armin's report:
 * «پیام رو فرستادم، پایان ضبط رو زدم، دوباره پیام نمایان شد»).
 * Sending from the app's own send button clears the field under
 * the still-listening session: selection collapses to 0 and the
 * composing span disappears. Our own partial writes keep a
 * composing span and the cursor at its end, and an app finishing
 * composing leaves the cursor after the text — neither matches.
 * Only a session that actually showed text can be send-closed.
 */
object SendClose {
    fun isSendClear(
        displayedChars: Int,
        newSelStart: Int,
        newSelEnd: Int,
        composingSpanStart: Int,
        composingSpanEnd: Int,
    ): Boolean =
        displayedChars > 0 &&
            newSelStart == 0 && newSelEnd == 0 &&
            // No composing text left: span absent (-1,-1) or empty
            // (0,0) — apps differ in what a cleared field reports,
            // and the strict (-1,-1) check missed the real send on
            // device (0.3.4 log 20:35, no send-close line).
            (composingSpanStart < 0 || composingSpanStart == composingSpanEnd)
}

/**
 * Pure manual-typing separation rules (0.3.6).
 *
 * Device evidence 17 Dec: after an APP_SWITCH error the reset was
 * logged (manual-typing-reset composing=clean, manual-key-after-voice)
 * yet manual typing still lost spaces («قاطیدمیکنه احساسذمیکنم»).
 * Root cause in code: the voice panel is an overlay added to the
 * decor view at Gravity.BOTTOM, MATCH_PARENT wide — it covers the
 * keyboard's bottom row (space / language / period / action) — and
 * it stayed open after final/error, so space taps hit the panel or
 * the letter row above it (د/ذ) instead of the space bar. The panel
 * must close when a session ends, and any manual key while it is
 * idle-open must close it before the key is processed.
 */
object ManualTypingGuard {

    /** Close the overlay when a dictation session ends. */
    fun closePanelOnSessionEnd(): Boolean = true

    /** A manual key while the panel is idle-open closes it first. */
    fun closePanelOnManualKey(panelOpen: Boolean, dictating: Boolean): Boolean =
        panelOpen && !dictating

    /** Diagnostic kind only — never the user's text. */
    fun keyKind(codePoint: Int, keyCode: Int): String = when {
        codePoint == ' '.code -> "space"
        codePoint == 0x200C -> "zwnj"
        codePoint == '\n'.code -> "enter"
        keyCode == -7 -> "delete"
        keyCode == -8 -> "delete-word"
        keyCode in -28..-21 -> "cursor"
        codePoint > 0 -> "char"
        else -> "function"
    }
}
