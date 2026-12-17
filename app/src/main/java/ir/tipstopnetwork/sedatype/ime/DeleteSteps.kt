// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.ime

/**
 * Stepped backspace (0.3.9, Armin's device report on 0.3.8:
 * «یهو چند کلمه رو با هم پاک می‌کنه؛ قدم به قدم پاک کنه، مثل
 * Gboard و Samsung Keyboard»).
 *
 * Root cause of the old behaviour: every tap deleted a whole word
 * (wordDelete default ON) and every key-repeat tick — arriving
 * every ~70 ms (config_key_repeat_interval) — deleted another
 * whole word, so a short hold swallowed many words at once with
 * no chance to release in time.
 *
 * New contract, identical on the main keyboard and the voice
 * panel delete button:
 *  - Tap: exactly ONE grapheme.
 *  - Hold: the repeat timer's initial pause (~500 ms on the main
 *    keyboard), then char-by-char for the first
 *    [CHAR_REPEAT_STEPS] repeat ticks (~70 ms apart — controllable,
 *    one grapheme per tick).
 *  - Still holding: word-by-word, exactly ONE word step per
 *    [WORD_INTERVAL_MS]; repeat ticks arriving sooner are SKIP
 *    no-ops, so several words can never vanish in one tick or
 *    faster than the user can release. Releasing stops the tick
 *    source, so deletion stops immediately.
 *  - wordDelete OFF: char-by-char for the whole hold.
 *
 * A word step is exactly one predictable unit (see
 * [wordStepLength]): a word (ZWNJ inside joins «نمی‌کنم» into one
 * unit), OR a trailing whitespace run, OR a punctuation run —
 * space and punctuation are their own steps, never swallowed
 * together with the neighbouring word.
 */
object DeleteSteps {
    enum class Stage { CHAR, WORD, SKIP }

    /** Repeat ticks that still delete char-by-char before word steps. */
    const val CHAR_REPEAT_STEPS = 8

    /** Minimum spacing between two word steps while held. */
    const val WORD_INTERVAL_MS = 280L

    private const val ZWNJ = '\u200C'

    /**
     * Decide one backspace event.
     *
     * @param isRepeat true for key-repeat ticks of a held key,
     *   false for the initial press (a tap).
     * @param repeatIndex 1-based count of repeat ticks in this
     *   press (0 for the tap itself).
     * @param wordDeleteEnabled the user's word-delete setting;
     *   off means the hold never leaves the char stage.
     * @param nowMs monotonic clock of this event.
     * @param lastWordStepAtMs monotonic time of the previous word
     *   step in this press, 0 if none yet.
     */
    fun decide(
        isRepeat: Boolean,
        repeatIndex: Int,
        wordDeleteEnabled: Boolean,
        nowMs: Long,
        lastWordStepAtMs: Long
    ): Stage {
        if (!isRepeat) return Stage.CHAR
        if (!wordDeleteEnabled) return Stage.CHAR
        if (repeatIndex <= CHAR_REPEAT_STEPS) return Stage.CHAR
        if (lastWordStepAtMs > 0 && nowMs - lastWordStepAtMs < WORD_INTERVAL_MS) {
            return Stage.SKIP
        }
        return Stage.WORD
    }

    /**
     * Length (in UTF-16 chars) of exactly one word step at the end
     * of [text] (text before the cursor). Never spans two words:
     *  - trailing whitespace run = one step («سلام |» deletes « »);
     *  - punctuation run = one step («سلام؟|» deletes «؟»,
     *    «سلام...|» deletes «...»);
     *  - a lone ZWNJ at the cursor = one step («نمی‌|» deletes «‌»,
     *    leaving «نمی» for the next step);
     *  - otherwise one word: letters/digits/combining marks with
     *    internal ZWNJ joining parts («نمی‌کنم» is one step), and
     *    the separating space before it is NOT included — it is
     *    the next step.
     */
    fun wordStepLength(text: CharSequence): Int {
        if (text.isEmpty()) return 0
        val last = text[text.length - 1]
        when {
            last.isWhitespace() -> {
                var start = text.length
                while (start > 0 && text[start - 1].isWhitespace()) start--
                return text.length - start
            }
            last == ZWNJ -> return 1
            !isWordChar(last) -> {
                var start = text.length
                while (start > 0) {
                    val c = text[start - 1]
                    if (isWordChar(c) || c.isWhitespace() || c == ZWNJ) break
                    start--
                }
                return text.length - start
            }
            else -> {
                var start = text.length
                while (start > 0) {
                    val c = text[start - 1]
                    when {
                        isWordChar(c) -> start--
                        // Internal ZWNJ joins word parts only when a
                        // word char precedes it («نمی‌کنم»).
                        c == ZWNJ && start >= 2 && isWordChar(text[start - 2]) ->
                            start--
                        else -> break
                    }
                }
                return text.length - start
            }
        }
    }

    private fun isWordChar(c: Char): Boolean {
        if (c.isLetterOrDigit()) return true
        val type = Character.getType(c)
        return type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt()
    }
}
