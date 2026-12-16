// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.speech

import java.util.concurrent.atomic.AtomicLong

/**
 * The single dictation contract (root-and-branches step 2).
 *
 * One pure path only: microphone -> VAD (inside tinyasr) -> tinyasr ->
 * live text (committed prefix + open/tail) -> safe exact-replacement
 * delivery. There is no second engine, no voting and no post-final
 * replacement: once [DictationEvent.Final] is delivered for a session,
 * that session can never emit anything again, so text cannot come back
 * after the user sends the message.
 *
 * This file is pure Kotlin (no Android types) so the contract and its
 * anti-duplication rules are unit-tested on the JVM.
 */

/** Lifecycle of one dictation session. */
enum class DictationState {
    READY,       // آماده
    LISTENING,   // گوش‌دادن
    PARTIAL,     // متن موقت در حال رشد
    REVISED,     // اصلاح زندهٔ متن نمایش‌داده‌شده
    COMMITTING,  // تثبیت (پیشوند قطعی جلو رفت)
    FINISHED,    // پایان با متن نهایی
    ERROR,       // خطا / بستن بدون متن نهایی
}

/** Why a session ended. Every stop path closes the session cleanly. */
enum class DictationStopReason {
    SILENCE,     // سکوت طولانی بعد از گفتار
    BUTTON,      // دکمهٔ توقف
    APP_SWITCH,  // تغییر برنامه / بسته‌شدن پنل / بازشدن لاگ و تنظیمات
    MIC_LOST,    // قطع میکروفون / خطای ضبط
    ERROR,       // خطای موتور
    CANCEL,      // لغو صریح (تنها مسیر بدون commit، جز فیلد حساس/تغییر فیلد)
    ;

    /**
     * 0.3.1 device-log fix: APP_SWITCH used to cancel and clear the
     * live partial, so spoken text vanished when the panel closed or
     * the user opened the log. Every stop except an explicit CANCEL
     * delivers the final text exactly once; the surface still refuses
     * to write into a sensitive field or a different target field.
     */
    fun deliversFinal(): Boolean = this != CANCEL
}

/**
 * Events of the contract. Every event carries its [sessionId]; surfaces
 * must ignore events whose id is not their current session (a late
 * callback from a dead session must never write into the editor).
 */
sealed class DictationEvent {
    abstract val sessionId: Long

    /** Live text grew by pure append. [text] is the whole hypothesis. */
    data class Partial(
        override val sessionId: Long,
        val committed: String,
        val tail: String,
        val text: String,
    ) : DictationEvent()

    /** Already-shown text changed (open/tail revision, not an append). */
    data class Revised(
        override val sessionId: Long,
        val committed: String,
        val tail: String,
        val text: String,
    ) : DictationEvent()

    /** The frozen (committed) prefix moved forward. */
    data class Committed(
        override val sessionId: Long,
        val committed: String,
        val text: String,
    ) : DictationEvent()

    /** Final text, delivered exactly once per session. */
    data class Final(
        override val sessionId: Long,
        val text: String,
        val reason: DictationStopReason,
    ) : DictationEvent()

    /**
     * Session closed without a final: explicit CANCEL, or a stop with
     * no spoken text at all. APP_SWITCH with text arrives as [Final],
     * never as an error that clears the partial.
     */
    data class Error(
        override val sessionId: Long,
        val message: String,
        val reason: DictationStopReason,
    ) : DictationEvent()
}

/** Process-wide session id source; ids only ever increase. */
object DictationSessionIds {
    private val counter = AtomicLong(0L)
    fun next(): Long = counter.incrementAndGet()
}

/**
 * State machine of ONE dictation session, fed with the engine's
 * (committed, tail) pair on every live update.
 *
 * Anti-duplication rules enforced here, before any surface sees text:
 *  - every Partial/Revised carries the WHOLE hypothesis; the surface
 *    replaces the previous one exactly (VoiceTextDelivery), never appends;
 *  - Final is emitted at most once; after Final/Error the session is
 *    closed and further engine callbacks are dropped;
 *  - an empty re-baseline (user edited the composing text) is a Revised
 *    to "" so the surface clears exactly what it showed.
 */
class DictationSession(val sessionId: Long) {

    var state: DictationState = DictationState.READY
        private set

    var committedText: String = ""
        private set

    var tailText: String = ""
        private set

    /** Whole hypothesis currently shown to the user. */
    val displayedText: String
        get() = joinDisplay(committedText, tailText)

    var finalDelivered: Boolean = false
        private set

    val isClosed: Boolean
        get() = state == DictationState.FINISHED || state == DictationState.ERROR

    fun start() {
        if (state == DictationState.READY) state = DictationState.LISTENING
    }

    /**
     * Feed one live engine update. Returns the contract events to
     * deliver, in order (Committed before Partial/Revised when both
     * happen in the same update). Empty when nothing changed or the
     * session is already closed.
     */
    fun onEngineText(committed: String, tail: String): List<DictationEvent> {
        if (isClosed) return emptyList()
        if (state == DictationState.READY) state = DictationState.LISTENING
        val events = ArrayList<DictationEvent>(2)
        val prevDisplay = displayedText
        val committedChanged = committed != committedText
        if (committedChanged) {
            committedText = committed
        }
        tailText = tail
        val display = displayedText
        if (committedChanged && committed.isNotEmpty()) {
            state = DictationState.COMMITTING
            events.add(DictationEvent.Committed(sessionId, committed, display))
        }
        if (display != prevDisplay) {
            // Pure append = Partial; anything that rewrites already
            // shown characters (including clearing to "") = Revised.
            val revised = prevDisplay.isNotEmpty() && !display.startsWith(prevDisplay)
            state = if (revised) DictationState.REVISED else DictationState.PARTIAL
            events.add(
                if (revised) {
                    DictationEvent.Revised(sessionId, committedText, tailText, display)
                } else {
                    DictationEvent.Partial(sessionId, committedText, tailText, display)
                }
            )
        } else if (events.isEmpty() && state == DictationState.COMMITTING) {
            state = DictationState.LISTENING
        }
        return events
    }

    /**
     * Deliver the final text exactly once. Returns null when the
     * session already finished/errored — a second final (or a final
     * after send) is dropped here, never reaching the editor.
     */
    fun onFinal(text: String, reason: DictationStopReason): DictationEvent.Final? {
        if (isClosed || finalDelivered) return null
        finalDelivered = true
        state = DictationState.FINISHED
        committedText = text
        tailText = ""
        return DictationEvent.Final(sessionId, text, reason)
    }

    /** Close without a final (error / mic lost / app switch). Once only. */
    fun onError(
        message: String,
        reason: DictationStopReason = DictationStopReason.ERROR,
    ): DictationEvent.Error? {
        if (isClosed) return null
        state = DictationState.ERROR
        return DictationEvent.Error(sessionId, message, reason)
    }

    companion object {
        fun joinDisplay(committed: String, tail: String): String {
            val c = committed.trim()
            val t = tail.trim()
            return when {
                c.isEmpty() -> t
                t.isEmpty() -> c
                else -> "$c $t"
            }
        }
    }
}

/**
 * Dictation lock for sensitive fields (password / banking PIN).
 *
 * Pure check on the raw `EditorInfo.inputType` bits so it is unit
 * tested without Android. Constant values mirror
 * android.text.InputType: TYPE_MASK_CLASS=0x0000000f,
 * TYPE_MASK_VARIATION=0x00000ff0, TYPE_CLASS_TEXT=1, TYPE_CLASS_NUMBER=2,
 * TYPE_TEXT_VARIATION_PASSWORD=0x80, TYPE_TEXT_VARIATION_VISIBLE_PASSWORD=0x90,
 * TYPE_TEXT_VARIATION_WEB_PASSWORD=0xe0, TYPE_NUMBER_VARIATION_PASSWORD=0x10.
 */
object SensitiveField {

    private const val MASK_CLASS = 0x0000000f
    private const val MASK_VARIATION = 0x00000ff0
    private const val CLASS_TEXT = 1
    private const val CLASS_NUMBER = 2
    private const val TEXT_VARIATION_PASSWORD = 0x00000080
    private const val TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
    private const val TEXT_VARIATION_WEB_PASSWORD = 0x000000e0
    private const val NUMBER_VARIATION_PASSWORD = 0x00000010

    fun isSensitive(inputType: Int): Boolean {
        val cls = inputType and MASK_CLASS
        val variation = inputType and MASK_VARIATION
        return when (cls) {
            CLASS_TEXT -> variation == TEXT_VARIATION_PASSWORD ||
                variation == TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == TEXT_VARIATION_WEB_PASSWORD
            CLASS_NUMBER -> variation == NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }
}
