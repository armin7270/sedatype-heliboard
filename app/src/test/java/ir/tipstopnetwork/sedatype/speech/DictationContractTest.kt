// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the single dictation path (step 2): states,
 * partial/revised/committed/final/error events with session ids,
 * anti-duplication, and clean close on every stop reason.
 */
class DictationContractTest {

    @Test
    fun growingTailIsPartialAndCommittedPrefixEmitsCommitted() {
        val s = DictationSession(1L)
        s.start()
        assertEquals(DictationState.LISTENING, s.state)

        val e1 = s.onEngineText("", "سلام")
        assertEquals(1, e1.size)
        assertTrue(e1[0] is DictationEvent.Partial)
        assertEquals("سلام", (e1[0] as DictationEvent.Partial).text)
        assertEquals(1L, e1[0].sessionId)

        // Pure append growth stays Partial.
        val e2 = s.onEngineText("", "سلام دنیا")
        assertTrue(e2[0] is DictationEvent.Partial)

        // Frozen prefix moves forward: Committed, then the new tail.
        val e3 = s.onEngineText("سلام دنیا", "امروز")
        assertTrue(e3[0] is DictationEvent.Committed)
        assertEquals("سلام دنیا", (e3[0] as DictationEvent.Committed).committed)
        assertTrue(e3[1] is DictationEvent.Partial)
        assertEquals("سلام دنیا امروز", s.displayedText)
    }

    @Test
    fun rewritingShownTextIsRevisedNotPartial() {
        val s = DictationSession(2L)
        s.start()
        s.onEngineText("", "الان دارم")
        val events = s.onEngineText("", "الآن دارم با کیبورد")
        assertEquals(1, events.size)
        assertTrue(events[0] is DictationEvent.Revised)
        assertEquals(DictationState.REVISED, s.state)
    }

    @Test
    fun emptyRebaselineIsRevisedToEmpty() {
        // User edited the composing text: engine forgets the segment.
        val s = DictationSession(3L)
        s.start()
        s.onEngineText("بخش اول", "حذف شده")
        val events = s.onEngineText("", "")
        assertTrue(events.any { it is DictationEvent.Revised && it.text.isEmpty() })
        assertEquals("", s.displayedText)
        // New speech after re-baseline contains only new words.
        val next = s.onEngineText("", "شروع تازه")
        assertEquals("شروع تازه", (next[0] as DictationEvent.Partial).text)
    }

    @Test
    fun finalDeliveredExactlyOnceAndSessionDies() {
        val s = DictationSession(4L)
        s.start()
        s.onEngineText("", "سلام دنیا")
        val fin = s.onFinal("سلام دنیا.", DictationStopReason.BUTTON)
        assertEquals("سلام دنیا.", fin!!.text)
        assertEquals(DictationStopReason.BUTTON, fin.reason)
        assertEquals(DictationState.FINISHED, s.state)
        assertTrue(s.finalDelivered)
        // Nothing after the final: no second final, no partial, no
        // error — text cannot return after the message is sent.
        assertNull(s.onFinal("سلام دنیا.", DictationStopReason.BUTTON))
        assertTrue(s.onEngineText("", "سلام دنیا دوباره").isEmpty())
        assertNull(s.onError("خطا"))
    }

    @Test
    fun silenceStopDeliversFinalWithSilenceReason() {
        val s = DictationSession(5L)
        s.start()
        s.onEngineText("جمله تمام شد", "")
        val fin = s.onFinal("جمله تمام شد.", DictationStopReason.SILENCE)
        assertEquals(DictationStopReason.SILENCE, fin!!.reason)
        assertTrue(s.isClosed)
    }

    @Test
    fun appSwitchDeliversFinalExactlyOnce() {
        // 0.3.0 device log: partials shown, then APP_SWITCH cleared
        // them and the final was dropped — spoken text vanished.
        // APP_SWITCH now delivers the final exactly once.
        assertTrue(DictationStopReason.APP_SWITCH.deliversFinal())
        assertTrue(DictationStopReason.BUTTON.deliversFinal())
        assertTrue(DictationStopReason.SILENCE.deliversFinal())
        assertFalse(DictationStopReason.CANCEL.deliversFinal())

        val a = DictationSession(6L)
        a.start()
        a.onEngineText("", "نیمه کاره")
        val fin = a.onFinal("نیمه کاره", DictationStopReason.APP_SWITCH)
        assertEquals("نیمه کاره", fin!!.text)
        assertEquals(DictationStopReason.APP_SWITCH, fin.reason)
        assertTrue(a.finalDelivered)
        assertNull(a.onFinal("نیمه کاره", DictationStopReason.APP_SWITCH))
        assertTrue(a.onEngineText("", "دوباره").isEmpty())
    }

    @Test
    fun explicitCancelAndMicLostCloseWithoutFinal() {
        val a = DictationSession(60L)
        a.start()
        a.onEngineText("", "لغو شده")
        val err = a.onError("", DictationStopReason.CANCEL)
        assertEquals(DictationStopReason.CANCEL, err!!.reason)
        assertFalse(a.finalDelivered)
        assertNull(a.onFinal("لغو شده", DictationStopReason.BUTTON))

        val b = DictationSession(7L)
        b.start()
        val mic = b.onError("میکروفون قطع شد", DictationStopReason.MIC_LOST)
        assertEquals(DictationStopReason.MIC_LOST, mic!!.reason)
        assertEquals(DictationState.ERROR, b.state)
        assertNull(b.onError("دوباره"))
    }

    @Test
    fun unchangedUpdateEmitsNothing() {
        val s = DictationSession(8L)
        s.start()
        s.onEngineText("", "سلام")
        assertTrue(s.onEngineText("", "سلام").isEmpty())
    }

    @Test
    fun sessionIdsOnlyIncrease() {
        val a = DictationSessionIds.next()
        val b = DictationSessionIds.next()
        assertTrue(b > a)
    }

    @Test
    fun sensitiveFieldsAreLocked() {
        // android.text.InputType bit values.
        val text = 1
        val number = 2
        val phone = 3
        assertTrue(SensitiveField.isSensitive(text or 0x80))  // text password
        assertTrue(SensitiveField.isSensitive(text or 0x90))  // visible password
        assertTrue(SensitiveField.isSensitive(text or 0xe0))  // web password
        assertTrue(SensitiveField.isSensitive(number or 0x10)) // number password (PIN)
        assertFalse(SensitiveField.isSensitive(text))          // plain text
        assertFalse(SensitiveField.isSensitive(text or 0x20))  // email
        assertFalse(SensitiveField.isSensitive(number))        // plain number
        assertFalse(SensitiveField.isSensitive(phone))         // phone
        assertFalse(SensitiveField.isSensitive(0))             // no input type
    }
}
