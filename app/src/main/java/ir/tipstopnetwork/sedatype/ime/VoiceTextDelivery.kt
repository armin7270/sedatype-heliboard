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
    )

    /** Text currently shown in the editor for this dictation session. */
    var displayedText: String = ""
        private set

    var finalDelivered: Boolean = false
        private set

    fun reset() {
        displayedText = ""
        finalDelivered = false
    }

    /** Cumulative partial -> replace previous partial in composing. */
    fun planPartial(text: String): Plan? {
        if (finalDelivered) return null
        if (text == displayedText) return null
        return Plan(displayedText, text, commit = false, kind = Kind.PARTIAL)
    }

    /** Final -> replace the live partial and commit exactly once. */
    fun planFinal(text: String): Plan? {
        if (finalDelivered) return null
        return Plan(displayedText, text, commit = true, kind = Kind.FINAL)
    }

    /** Cancel/error -> remove the live partial, commit nothing. */
    fun planClear(): Plan? {
        if (finalDelivered || displayedText.isEmpty()) return null
        return Plan(displayedText, "", commit = false, kind = Kind.CLEAR)
    }

    /** Call only after the editor accepted [plan] (exact-old verified). */
    fun confirm(plan: Plan) {
        displayedText = plan.newText
        if (plan.kind == Kind.FINAL) finalDelivered = true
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
