// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.ime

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

    fun reset() {
        displayedText = ""
        lastNonEmptySnapshot = ""
        finalDelivered = false
    }

    /**
     * Cumulative partial -> replace previous partial in composing.
     * An empty partial never clears non-empty displayed text (see
     * [lastNonEmptySnapshot]); it is dropped and the snapshot stays.
     */
    fun planPartial(text: String): Plan? {
        if (finalDelivered) return null
        if (text.isEmpty() && displayedText.isNotEmpty()) return null
        if (text == displayedText) return null
        return Plan(displayedText, text, commit = false, kind = Kind.PARTIAL)
    }

    /**
     * The user's own edit of the live text (panel word-delete). This
     * is the only partial-shaped path allowed to shrink to "" — and
     * it moves the snapshot with it, so a later empty final cannot
     * resurrect a word the user deleted.
     */
    fun planUserEdit(text: String): Plan? {
        if (finalDelivered) return null
        if (text == displayedText) return null
        return Plan(displayedText, text, commit = false, kind = Kind.PARTIAL,
            userEdit = true)
    }

    /**
     * Final -> replace the live partial and commit exactly once. An
     * empty final with a non-empty snapshot commits the snapshot
     * instead of erasing what the user already saw.
     */
    fun planFinal(text: String): Plan? {
        if (finalDelivered) return null
        val effective = if (text.isEmpty()) lastNonEmptySnapshot else text
        return Plan(displayedText, effective, commit = true, kind = Kind.FINAL)
    }

    /** Cancel/error -> remove the live partial, commit nothing. */
    fun planClear(): Plan? {
        if (finalDelivered || displayedText.isEmpty()) return null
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
        DROP_SENSITIVE, DROP_MISMATCH,
    }

    fun decide(
        kind: VoiceTextDelivery.Kind,
        oldText: String,
        newText: String,
        before: String?,
        after: String?,
        sameField: Boolean,
        sensitive: Boolean,
    ): Action {
        if (sensitive && kind != VoiceTextDelivery.Kind.CLEAR) {
            return Action.DROP_SENSITIVE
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
                return Action.APPEND_FINAL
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
