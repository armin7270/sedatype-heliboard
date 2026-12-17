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
    fun emptyPartialNeverClearsDisplayedText() {
        // 0.3.2 rule (0.3.1 device log session 2): an empty engine
        // revision must not erase text already shown. Only the
        // user's own edit may shrink the live text to "".
        val d = VoiceTextDelivery()
        val e = HostileEditor("متن قبلی ")
        deliver(d, e, d.planPartial("حذف شده"))
        assertNull(d.planPartial(""))
        assertEquals("متن قبلی حذف شده", e.text)
        assertEquals("حذف شده", d.displayedText)
        deliver(d, e, d.planUserEdit(""))
        assertEquals("متن قبلی ", e.text)
        assertEquals("", d.lastNonEmptySnapshot)
    }

    @Test
    fun emptyFinalCommitsLastSnapshotOnceAppSwitch() {
        // 0.3.1 log session 2 exactly: partials grow to 21 chars,
        // then an empty partial, then an empty APP_SWITCH final
        // (droppedLatin=8). The snapshot must commit exactly once.
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("رفتم تو"))
        deliver(d, e, d.planPartial("رفتم تو برنامه دیگه"))
        assertEquals(19, d.displayedText.length)
        assertNull(d.planPartial("")) // empty revision dropped
        assertEquals("رفتم تو برنامه دیگه", e.text)
        val plan = d.planFinal("") // empty engine final
        assertEquals("رفتم تو برنامه دیگه", plan!!.newText)
        assertEquals(true, deliver(d, e, plan))
        assertEquals("رفتم تو برنامه دیگه", e.text)
        assertNull(d.planFinal(""))
        assertNull(d.planPartial("برگرد"))
        // Sent; fresh session must not resurrect the snapshot.
        e.text = ""
        d.reset()
        assertEquals("", d.lastNonEmptySnapshot)
        assertNull(d.planFinal("")?.takeIf { it.newText.isNotEmpty() })
    }

    @Test
    fun explicitCancelClearsAndCommitsNothing() {
        val d = VoiceTextDelivery()
        val e = HostileEditor("سلام ")
        deliver(d, e, d.planPartial("نیمه‌کاره"))
        deliver(d, e, d.planClear())
        assertEquals("سلام ", e.text)
    }

    @Test
    fun wordDeleteMovesSnapshotSoDeletedWordStaysGone() {
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("سلام دنیا امروز"))
        deliver(d, e, d.planUserEdit("سلام دنیا"))
        val plan = d.planFinal("")
        assertEquals("سلام دنیا", plan!!.newText)
        deliver(d, e, plan)
        assertEquals("سلام دنیا", e.text)
    }

    @Test
    fun micKeyAutoStartDecision() {
        // Ready + normal field -> start immediately, no start tap.
        assertEquals(
            VoiceAutoStart.Decision.START,
            VoiceAutoStart.decide(false, true, true, false, false))
        // Sensitive field stays locked; missing permission/model
        // shows guidance, never a fake recording.
        assertEquals(
            VoiceAutoStart.Decision.SHOW_GUIDANCE,
            VoiceAutoStart.decide(true, true, true, false, false))
        assertEquals(
            VoiceAutoStart.Decision.SHOW_GUIDANCE,
            VoiceAutoStart.decide(false, false, true, false, false))
        assertEquals(
            VoiceAutoStart.Decision.SHOW_GUIDANCE,
            VoiceAutoStart.decide(false, true, false, false, false))
        // Already listening / final in flight: do not restart.
        assertEquals(
            VoiceAutoStart.Decision.ALREADY_LISTENING,
            VoiceAutoStart.decide(false, true, true, true, false))
        assertEquals(
            VoiceAutoStart.Decision.ALREADY_LISTENING,
            VoiceAutoStart.decide(false, true, true, false, true))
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

    @Test
    fun appSwitchCommitsDisplayedTextOnceAndSendDoesNotBringItBack() {
        // 0.3.0 log session 1: partials 3->8->15 chars, then CLEAR.
        // Panel hide now planFinal(displayed) exactly once.
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("سلام"))
        deliver(d, e, d.planPartial("سلام دنیا امروز"))
        val displayed = d.displayedText
        assertEquals(true, deliver(d, e, d.planFinal(displayed)))
        assertEquals("سلام دنیا امروز", e.text)
        assertNull(d.planFinal(displayed))
        assertNull(d.planClear())
        // Message sent; a fresh session starts clean, old text stays gone.
        e.text = ""
        d.reset()
        deliver(d, e, d.planPartial("پیام تازه"))
        assertEquals("پیام تازه", e.text)
    }

    @Test
    fun guardNeverAppendsFinalIntoEmptyField() {
        // 0.3.5 device log 20:35 exactly: partials to 47 chars, user
        // sent mid-recording, field cleared, panel-hide committed
        // with append_final and the sent message reappeared. Empty
        // before-cursor = sent/cleared until proven otherwise:
        // drop, never append — for every final reason.
        for (allowed in listOf(true, false)) {
            val action = DeliveryGuard.decide(
                kind = VoiceTextDelivery.Kind.FINAL,
                oldText = "دارم تست می‌کنم موقع ضبط دارم برات ارسال می‌کنم",
                newText = "دارم تست می‌کنم موقع ضبط دارم برات ارسال می‌کنم",
                before = "",
                after = "",
                sameField = true,
                sensitive = false,
                appendFinalAllowed = allowed,
            )
            assertEquals(DeliveryGuard.Action.DROP_SENT_OR_CLEARED, action)
        }
        // Displayed text proven still in the same field -> exact
        // replace commits once (normal panel-hide, not sent).
        val shown = "دارم تست می‌کنم موقع ضبط دارم برات ارسال می‌کنم"
        assertEquals(
            DeliveryGuard.Action.EXACT_REPLACE,
            DeliveryGuard.decide(
                kind = VoiceTextDelivery.Kind.FINAL,
                oldText = shown, newText = shown,
                before = shown, after = "",
                sameField = true, sensitive = false,
            )
        )
        // Send-clear detection: empty composing span (0,0) counts,
        // not only absent (-1,-1); own partial cursor does not.
        assertEquals(true, SendClose.isSendClear(47, 0, 0, 0, 0))
        assertEquals(true, SendClose.isSendClear(47, 0, 0, -1, -1))
        assertEquals(false, SendClose.isSendClear(47, 47, 47, 0, 47))
        assertEquals(false, SendClose.isSendClear(47, 0, 0, 0, 47))
    }

    @Test
    fun shorterFinalKeepsFullerDisplayedTextOnce() {
        // 0.3.4 device log 18:20 exactly: partials grew to 98 chars,
        // the engine final carried only the 61-char committed
        // prefix (open tail missing). The fuller displayed text
        // must commit exactly once — no cut, no segment re-append.
        val displayed = "خ".repeat(61) + " " + "د".repeat(36)
        assertEquals(98, displayed.length)
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("خ".repeat(25)))
        deliver(d, e, d.planPartial(displayed))
        val plan = d.planFinal("خ".repeat(61))
        assertEquals(true, plan!!.keptDisplayedOverShorterFinal)
        assertEquals(61, plan.engineFinalChars)
        assertEquals(displayed, plan.newText)
        assertEquals(true, deliver(d, e, plan))
        assertEquals(displayed, e.text)
        // After send: nothing of this session can come back.
        e.text = ""
        assertNull(d.planFinal("خ".repeat(61)))
        assertNull(d.planPartial(displayed))
        assertEquals("", e.text)
    }

    @Test
    fun sendWhileDictatingClosesSessionAndLateFinalDrops() {
        // Armin 18:21: sent the message mid-recording, then pressed
        // stop and the message reappeared. Send-clear closes the
        // session; the late final/partial write nothing.
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("پیام گفته شده"))
        // App send button: field cleared, selection 0, no composing.
        assertEquals(true, SendClose.isSendClear(
            d.displayedText.length, 0, 0, -1, -1))
        // Our own partial write never looks like a send-clear.
        assertEquals(false, SendClose.isSendClear(13, 13, 13, 0, 13))
        // App finishing composing (cursor after text) is not a send.
        assertEquals(false, SendClose.isSendClear(13, 13, 13, -1, -1))
        e.text = "" // sent
        d.closeAfterSend()
        assertNull(d.planFinal("پیام گفته شده"))
        assertNull(d.planPartial("پیام گفته شده ادامه"))
        assertNull(d.planClear())
        assertEquals("", e.text)
        // Guard backstop (0.3.5): a final with the text gone drops
        // instead of append-resurrecting it, whatever the reason —
        // BUTTON, SILENCE, APP_SWITCH panel-hide alike.
        for (allowed in listOf(false, true)) {
            assertEquals(
                DeliveryGuard.Action.DROP_SENT_OR_CLEARED,
                DeliveryGuard.decide(
                    VoiceTextDelivery.Kind.FINAL, "پیام", "پیام",
                    before = "", after = "", sameField = true,
                    sensitive = false, appendFinalAllowed = allowed,
                )
            )
        }
        // A fresh session after send starts clean.
        d.reset()
        deliver(d, e, d.planPartial("پیام تازه"))
        assertEquals("پیام تازه", e.text)
    }

    @Test
    fun panelHideCommitCleansBranch3TextOnce() {
        // 0.3.5 device tests exactly: panel-hide/APP_SWITCH commits
        // the displayed partial through planFinal(displayed); the
        // branch-3 cleanup must run on this path too, not only on
        // the engine final. «نمیرم خانه‌ها نقطه» -> «نمی‌رم خانه‌ها.»
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("نمیرم خانه‌ها نقطه"))
        val plan = d.planFinal(d.displayedText) // panel-hide path
        assertEquals("نمی‌رم خانه‌ها.", plan!!.newText)
        assertEquals(true, deliver(d, e, plan))
        assertEquals("نمی‌رم خانه‌ها.", e.text)
        assertNull(d.planFinal(d.displayedText))

        // «حالت چطوره؟ سوال» -> one clean «؟», no residue word.
        val d2 = VoiceTextDelivery()
        val e2 = HostileEditor()
        deliver(d2, e2, d2.planPartial("حالت چطوره؟ سوال"))
        val plan2 = d2.planFinal(d2.displayedText)
        assertEquals("حالت چطوره؟", plan2!!.newText)
        assertEquals(true, deliver(d2, e2, plan2))
        assertEquals("حالت چطوره؟", e2.text)

        // Empty-final snapshot path is cleaned too.
        val d3 = VoiceTextDelivery()
        val e3 = HostileEditor()
        deliver(d3, e3, d3.planPartial("میروم خانه ها نقطه"))
        val plan3 = d3.planFinal("")
        assertEquals("می‌روم خانه‌ها.", plan3!!.newText)
        assertEquals(true, deliver(d3, e3, plan3))
        assertEquals("می‌روم خانه‌ها.", e3.text)
    }

    @Test
    fun manualTypingAfterDictationUntouchedByLateEvents() {
        // Armin 0.3.4: manual typing after dictation went haywire
        // (self-deleting/adding). Delivery side of the separation:
        // after the final, no late partial/final/clear of that
        // session may touch the field again; manual text stands.
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("متن صوتی"))
        deliver(d, e, d.planFinal("متن صوتی"))
        e.text += " دستی " // user keeps typing manually
        assertNull(d.planPartial("متن صوتی دیررس"))
        assertNull(d.planFinal("متن صوتی دیررس"))
        assertNull(d.planClear())
        assertEquals("متن صوتی دستی ", e.text)
        // A fresh session starts from a clean baseline and its
        // partial replaces only its own text, not the manual text.
        d.reset()
        deliver(d, e, d.planPartial("نشست تازه"))
        assertEquals("متن صوتی دستی نشست تازه", e.text)
        deliver(d, e, d.planFinal("نشست تازه"))
        assertEquals("متن صوتی دستی نشست تازه", e.text)
    }

    @Test
    fun guardDropsFinalIntoChangedOrSensitiveField() {
        assertEquals(
            DeliveryGuard.Action.DROP_FIELD_CHANGED,
            DeliveryGuard.decide(
                VoiceTextDelivery.Kind.FINAL, "متن", "متن",
                before = "", after = "", sameField = false, sensitive = false,
            )
        )
        assertEquals(
            DeliveryGuard.Action.DROP_SENSITIVE,
            DeliveryGuard.decide(
                VoiceTextDelivery.Kind.FINAL, "متن", "متن",
                before = "", after = "", sameField = true, sensitive = true,
            )
        )
        // Cursor moved to start, old text still after it: no duplicate.
        assertEquals(
            DeliveryGuard.Action.DROP_MISMATCH,
            DeliveryGuard.decide(
                VoiceTextDelivery.Kind.FINAL, "متن قبلی", "متن قبلی",
                before = "", after = "متن قبلی ادامه", sameField = true,
                sensitive = false,
            )
        )
        // Partials never blind-append when old text is gone.
        assertEquals(
            DeliveryGuard.Action.DROP_MISMATCH,
            DeliveryGuard.decide(
                VoiceTextDelivery.Kind.PARTIAL, "متن", "متن بیشتر",
                before = "", after = "", sameField = true, sensitive = false,
            )
        )
        // Normal exact replacement still wins.
        assertEquals(
            DeliveryGuard.Action.EXACT_REPLACE,
            DeliveryGuard.decide(
                VoiceTextDelivery.Kind.FINAL, "متن", "متن کامل",
                before = "متن", after = "", sameField = true, sensitive = false,
            )
        )
    }

    @Test
    fun livePartialIsCleanedSoMidDictationSendIsClean() {
        // 0.3.6 device evidence: sent mid-dictation, raw partial
        // arrived as «نمی‌روم خانه‌ها نقطه.» — cleanup must already
        // be in the displayed text.
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("نمی روم خانه ها نقطه"))
        assertEquals("نمی‌روم خانه‌ها.", e.text)
        deliver(d, e, d.planFinal("نمی روم خانه ها نقطه"))
        assertEquals("نمی‌روم خانه‌ها.", e.text)
    }

    @Test
    fun livePartialSpokenQuestionMarkIsCleaned() {
        val d = VoiceTextDelivery()
        val e = HostileEditor()
        deliver(d, e, d.planPartial("حالت چطوره علامت سوال"))
        assertEquals("حالت چطوره؟", e.text)
    }

    @Test
    fun manualTypingGuardClosesIdlePanelOnly() {
        assertEquals(true, ManualTypingGuard.closePanelOnSessionEnd())
        assertEquals(true, ManualTypingGuard.closePanelOnManualKey(true, false))
        assertEquals(false, ManualTypingGuard.closePanelOnManualKey(true, true))
        assertEquals(false, ManualTypingGuard.closePanelOnManualKey(false, false))
        assertEquals("space", ManualTypingGuard.keyKind(' '.code, 0))
        assertEquals("zwnj", ManualTypingGuard.keyKind(0x200C, 0))
        assertEquals("delete", ManualTypingGuard.keyKind(0, -7))
        assertEquals("char", ManualTypingGuard.keyKind('د'.code, 0))
    }
}
