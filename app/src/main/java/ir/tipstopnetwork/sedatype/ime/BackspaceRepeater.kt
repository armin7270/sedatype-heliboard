package ir.tipstopnetwork.sedatype.ime

import android.os.Handler
import android.view.MotionEvent
import android.view.View

/**
 * Pure word-boundary logic for ⌫ (v0.9.32).
 *
 * One delete unit is exactly one word:
 *  - trailing spaces belong to the word before them;
 *  - punctuation attached to that word («دنیا!», «سلام،») goes
 *    with it;
 *  - ZWNJ *inside* a Persian word joins its parts («نمی‌کنم» is
 *    one unit), while a ZWNJ right at the cursor is a boundary
 *    («نمی‌|کنم» deletes back to the start of «نمی‌»);
 *  - at the end of a word the single separating space before it
 *    goes too, so repeated taps walk word by word without
 *    leaving stray spaces; mid-word ([cursorMidWord]) only the
 *    partial word back to its start goes, never the separator
 *    before it;
 *  - a lone punctuation run is one unit; whitespace alone is
 *    one unit. Nothing here ever spans two words.
 */
object WordDeletion {
    private const val ZWNJ = '\u200C'

    fun lengthBefore(text: String, cursorMidWord: Boolean = false): Int {
        if (text.isEmpty()) return 0
        var end = text.length
        // Trailing whitespace belongs to the word before it.
        while (end > 0 && text[end - 1].isWhitespace()) end--
        if (end == 0) return text.length // whitespace only: one unit
        // Punctuation attached to the word goes with it.
        var wordEnd = end
        while (wordEnd > 0 && isAttachedPunctuation(text[wordEnd - 1])) wordEnd--
        if (wordEnd == 0) return text.length // punctuation only: one unit
        // The word itself: letters/digits, with ZWNJ joining parts
        // only when another word char precedes it.
        var start = wordEnd
        while (start > 0) {
            val c = text[start - 1]
            when {
                c.isLetterOrDigit() -> start--
                c == ZWNJ && start >= 2 && text[start - 2].isLetterOrDigit() ->
                    start--
                else -> break
            }
        }
        if (start == wordEnd) {
            // No word char before the punctuation: a lone
            // punctuation run («سلام !!!») is its own unit and
            // takes its separating space with it. A lone ZWNJ or
            // similar single char deletes as one char unit, plus
            // any trailing whitespace already counted.
            if (wordEnd < end || end < text.length) {
                var unitStart = wordEnd
                if (!cursorMidWord && unitStart > 0 &&
                    (text[unitStart - 1] == ' ' || text[unitStart - 1] == '\t')
                ) {
                    unitStart--
                }
                return text.length - unitStart
            }
            return text.length - (end - 1)
        }
        // End-of-word: swallow the single separating space/tab
        // before the word so the next tap starts on the next word.
        // Mid-word or after a newline the separator stays.
        if (!cursorMidWord && start > 0 &&
            (text[start - 1] == ' ' || text[start - 1] == '\t')
        ) {
            start--
        }
        return text.length - start
    }

    private fun isAttachedPunctuation(c: Char): Boolean =
        !c.isLetterOrDigit() && !c.isWhitespace() && c != ZWNJ
}

/**
 * Gboard-style ⌫ controller (v0.9.32, Armin's explicit order:
 * «کلمه کلمه پاک کنه وقتی می‌زنم روش، وقتی نگه می‌دارم تندتر
 * بشه، مثل جی‌بورد»).
 *
 *  - Tap: exactly ONE word ([onDeleteWord] with first=true).
 *  - Hold: word-by-word repeats whose interval shrinks step by
 *    step (280 → 65 ms) for as long as the key is held. Every
 *    tick deletes exactly one word — there is NO char stage and
 *    NO delete-all stage, ever.
 *  - Release, cancel, sliding off the key, or detach stops
 *    everything immediately; a generation guard makes a stale
 *    tick from a previous press a no-op.
 *
 * Attaching REPLACES the view's click listener: the touch handler
 * consumes DOWN/UP itself, so a tap can never double-delete via a
 * leftover click. Nothing fires on ACTION_UP.
 */
class BackspaceRepeater(
    private val handler: Handler,
    private val onDeleteWord: (first: Boolean) -> Unit,
    private val initialDelayMs: Long = INITIAL_DELAY_MS,
    private val log: ((String) -> Unit)? = null
) {
    @Volatile private var active = false
    private var generation = 0
    private var tickIndex = 0
    private var pending: Runnable? = null

    private fun schedule(gen: Int, delayMs: Long) {
        val tick = Tick(gen)
        pending = tick
        handler.postDelayed(tick, delayMs)
    }

    private inner class Tick(private val gen: Int) : Runnable {
        override fun run() {
            if (!active || gen != generation) return
            onDeleteWord(false)
            if (!active || gen != generation) return
            val delay = INTERVALS_MS[tickIndex.coerceAtMost(INTERVALS_MS.lastIndex)]
            tickIndex++
            schedule(gen, delay)
        }
    }

    /** Wire this repeater to a delete button (removes its click listener). */
    fun attachTo(view: View) {
        view.setOnClickListener(null)
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    start()
                    v.isPressed = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    // Sliding off the key ends the hold at once —
                    // a wandering finger must not keep eating words.
                    if (ev.x < 0 || ev.y < 0 ||
                        ev.x > v.width || ev.y > v.height
                    ) {
                        stop()
                        v.isPressed = false
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    stop()
                    v.isPressed = false
                    true
                }
                else -> false
            }
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                stop()
            }
        })
    }

    private fun start() {
        stop()
        active = true
        tickIndex = 0
        val gen = generation
        log?.invoke("down wordTap=1")
        onDeleteWord(true)
        if (active && gen == generation) {
            schedule(gen, initialDelayMs)
        }
    }

    fun stop() {
        active = false
        generation++
        pending?.let { handler.removeCallbacks(it) }
        pending = null
    }

    companion object {
        /** Hold this long before word repeats begin. */
        const val INITIAL_DELAY_MS = 400L

        /** Accelerating word-repeat intervals (Gboard-like ramp). */
        val INTERVALS_MS = longArrayOf(280, 240, 200, 170, 140, 115, 95, 80, 65)
    }
}
