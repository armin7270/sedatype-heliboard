// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.ime

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 0.3.9 stepped backspace: tap = one grapheme, hold = char steps
 * then one word step per 280 ms, never several words at once.
 * Regression for Armin's 0.3.8 report («یهو چند کلمه رو با هم
 * پاک می‌کنه») — old code deleted a whole word per tap and per
 * ~70 ms repeat tick.
 */
class DeleteStepsTest {
    private val zwnj = "\u200C"

    @Test
    fun tapIsAlwaysOneCharStep() {
        assertEquals(
            DeleteSteps.Stage.CHAR,
            DeleteSteps.decide(false, 0, true, 1_000, 0)
        )
        assertEquals(
            DeleteSteps.Stage.CHAR,
            DeleteSteps.decide(false, 0, false, 1_000, 0)
        )
    }

    @Test
    fun holdStartsCharByChar() {
        for (tick in 1..DeleteSteps.CHAR_REPEAT_STEPS) {
            assertEquals(
                "tick $tick",
                DeleteSteps.Stage.CHAR,
                DeleteSteps.decide(true, tick, true, 1_000 + tick * 70L, 0)
            )
        }
    }

    @Test
    fun wordStepsAreSpacedAndNeverBurst() {
        // Simulate a long hold: repeat ticks every 70 ms.
        var lastWordAt = 0L
        val wordTimes = mutableListOf<Long>()
        var chars = 0
        for (tick in 1..60) {
            val now = 500L + tick * 70L
            when (DeleteSteps.decide(true, tick, true, now, lastWordAt)) {
                DeleteSteps.Stage.CHAR -> chars++
                DeleteSteps.Stage.WORD -> {
                    wordTimes += now
                    lastWordAt = now
                }
                DeleteSteps.Stage.SKIP -> Unit
            }
        }
        assertEquals(DeleteSteps.CHAR_REPEAT_STEPS, chars)
        // First word step only after the char stage, then every
        // step at least WORD_INTERVAL_MS after the previous one:
        // in ~4.2 s of holding, at most ~11 words, one at a time.
        assertEquals(500L + 9 * 70L, wordTimes.first())
        for ((a, b) in wordTimes.zipWithNext()) {
            assertEquals(true, b - a >= DeleteSteps.WORD_INTERVAL_MS)
            assertEquals(true, b - a < DeleteSteps.WORD_INTERVAL_MS + 70)
        }
        assertEquals(true, wordTimes.size in 9..12)
    }

    @Test
    fun wordDeleteOffStaysCharForWholeHold() {
        for (tick in 1..60) {
            assertEquals(
                DeleteSteps.Stage.CHAR,
                DeleteSteps.decide(true, tick, false, tick * 70L, 0)
            )
        }
    }

    @Test
    fun wordStepIsExactlyOneWord() {
        assertEquals(4, DeleteSteps.wordStepLength("سلام دنیا"))
        assertEquals(4, DeleteSteps.wordStepLength("دنیا"))
        assertEquals(5, DeleteSteps.wordStepLength("hello world"))
        // Separating space is its own next step, not swallowed.
        assertEquals(1, DeleteSteps.wordStepLength("سلام "))
        assertEquals(2, DeleteSteps.wordStepLength("سلام  "))
    }

    @Test
    fun zwnjWordIsOneStep() {
        val word = "نمی${zwnj}کنم"
        assertEquals(word.length, DeleteSteps.wordStepLength("من $word"))
        assertEquals(word.length, DeleteSteps.wordStepLength(word))
        // ZWNJ right at the cursor is its own predictable step.
        assertEquals(1, DeleteSteps.wordStepLength("نمی$zwnj"))
        assertEquals(3, DeleteSteps.wordStepLength("نمی"))
    }

    @Test
    fun punctuationIsItsOwnStep() {
        assertEquals(1, DeleteSteps.wordStepLength("سلام؟"))
        assertEquals(1, DeleteSteps.wordStepLength("حالت چطوره؟"))
        assertEquals(3, DeleteSteps.wordStepLength("سلام..."))
        assertEquals(1, DeleteSteps.wordStepLength("سلام،"))
        // After the punctuation step, the word is the next step.
        assertEquals(4, DeleteSteps.wordStepLength("سلام"))
    }

    @Test
    fun walkingBackwardsIsStepByStep() {
        var text = "خب الآن نمی${zwnj}کنم؟ "
        val steps = mutableListOf<String>()
        while (text.isNotEmpty()) {
            val len = DeleteSteps.wordStepLength(text)
            assertEquals(true, len in 1..text.length)
            steps += text.takeLast(len)
            text = text.dropLast(len)
        }
        assertEquals(
            listOf(" ", "؟", "نمی${zwnj}کنم", " ", "الآن", " ", "خب"),
            steps
        )
    }

    @Test
    fun emptyTextDeletesNothing() {
        assertEquals(0, DeleteSteps.wordStepLength(""))
    }
}
