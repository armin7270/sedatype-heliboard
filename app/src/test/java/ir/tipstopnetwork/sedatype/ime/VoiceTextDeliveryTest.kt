// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regression tests for the v0.2.1 cumulative-duplication bug:
 * «الآن درالآن در الانالآن دارم…» — every growing partial was appended
 * because HeliBoard finished/shrank the composing span between partials.
 * The fake editor below reproduces that: after each partial write the
 * composing span is finished, so a naive setComposingText appends.
 */
class VoiceTextDeliveryTest {

    /** Editor where composing is finished after every write (the bug). */
    private class HostileEditor(var text: String = "") {
        fun apply(plan: VoiceTextDelivery.Plan): Boolean {
            if (plan.oldText.isNotEmpty()) {
                if (!text.endsWith(plan.oldText)) return false
                text = text.dropLast(plan.oldText.length)
            }
            text += plan.newText
            return true
        }
    }

    private fun deliver(
        d: VoiceTextDelivery, e: HostileEditor, plan: VoiceTextDelivery.Plan?,
    ): Boolean {
        if (plan == null) return true
        if (!e.apply(plan)) return false
        d.confirm(plan)
        return true
    }

    @Test
    fun growingPartialsDoNotAccumulate() {
        val d = VoiceTextDelivery()
        val e = HostileEditor("سلام ")
        assertEquals(true, deliver(d, e, d.planPartial("الان")))
        assertEquals(true, deliver(d, e, d.planPartial("الان دارم")))
        assertEquals(true, deliver(d, e, d.planPartial("الان دارم با کیبورد")))
        assertEquals("سلام الان دارم با کیبورد", e.text)
        assertEquals(true, deliver(d, e, d.planFinal("الان دارم با کیبورد جدید حرف می‌زنم.")))
        assertEquals("سلام الان دارم با کیبورد جدید حرف می‌زنم.", e.text)
    }

    @Test
    fun finalCommitsExactlyOnce() {
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("الان دارم"))
        deliver(d, e, d.planFinal("الان دارم با کیبورد"))
        assertNull(d.planFinal("الان دارم با کیبورد"))
        assertNull(d.planPartial("الان دارم با کیبورد جدید"))
        assertEquals("الان دارم با کیبورد", e.text)
    }

    @Test
    fun rotationAndClosedSegmentPlusOpenTail() {
        // Engine rotation / closed segment: partials stay cumulative
        // (committed prefix + open tail), delivery replaces exactly.
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("بخش اول تمام شد"))
        // session rotates; next partial = closed segment + new tail
        deliver(d, e, d.planPartial("بخش اول تمام شد بخش دوم"))
        deliver(d, e, d.planPartial("بخش اول تمام شد بخش دوم ادامه دارد"))
        deliver(d, e, d.planFinal("بخش اول تمام شد. بخش دوم ادامه دارد."))
        assertEquals("بخش اول تمام شد. بخش دوم ادامه دارد.", e.text)
    }

    @Test
    fun emptyPartialRebaselineClearsPrevious() {
        val d = VoiceTextDelivery()
        val e = HostileEditor("متن قبلی ")
        deliver(d, e, d.planPartial("حذف شده"))
        deliver(d, e, d.planPartial(""))
        assertEquals("متن قبلی ", e.text)
        deliver(d, e, d.planPartial("شروع تازه"))
        deliver(d, e, d.planFinal("شروع تازه"))
        assertEquals("متن قبلی شروع تازه", e.text)
    }

    @Test
    fun nothingWritesAfterFinal() {
        // Step 2: no post-final replacement exists. After the final,
        // partials, a second final and clear are all refused, so text
        // can never come back after the user sends the message.
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("الان دارم"))
        deliver(d, e, d.planFinal("الان دارم با کیبورد"))
        assertNull(d.planPartial("الان دارم با کیبورد جدید"))
        assertNull(d.planFinal("متن دیگر"))
        assertNull(d.planClear())
        assertEquals("الان دارم با کیبورد", e.text)
    }

    @Test
    fun userEditBlocksBlindAppend() {
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("الان"))
        e.text = "الان ویرایش کاربر" // user edited/moved cursor
        val plan = d.planPartial("الان دارم")
        assertEquals(false, deliver(d, e, plan))
        // nothing appended, user text untouched, state not confirmed
        assertEquals("الان ویرایش کاربر", e.text)
        assertEquals("الان", d.displayedText)
    }

    @Test
    fun clearRemovesLivePartialOnly() {
        val d = VoiceTextDelivery()
        val e = HostileEditor("سلام ")
        deliver(d, e, d.planPartial("نیمه‌کاره"))
        deliver(d, e, d.planClear())
        assertEquals("سلام ", e.text)
        assertNull(d.planClear())
    }
}
