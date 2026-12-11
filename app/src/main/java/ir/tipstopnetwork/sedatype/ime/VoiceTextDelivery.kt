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
 */
class VoiceTextDelivery {

    enum class Kind { PARTIAL, FINAL, REPLACEMENT, CLEAR }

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

    /** Shenava/hybrid correction -> replace the committed final only. */
    fun planReplacement(text: String): Plan? {
        if (!finalDelivered) return null
        if (text.isEmpty() || text == displayedText) return null
        return Plan(displayedText, text, commit = true, kind = Kind.REPLACEMENT)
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
