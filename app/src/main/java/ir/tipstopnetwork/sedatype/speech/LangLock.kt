package ir.tipstopnetwork.sedatype.speech

/**
 * Persian language lock for dictation (v0.9.28).
 *
 * Armin's order: voice typing is ALWAYS Persian, whatever the
 * manual keyboard layout is. The bilingual tinyasr (en-fa) used
 * to switch languages mid-sentence («…همش حرف از سک زدی نه که
 * فقط خودت Maybe not. now, maybe now») — manual English typing
 * stays, English DICTATION output is forbidden.
 *
 * Defence in depth, three layers:
 *  1. tinyasr native sessions are opened with langs="fa" only
 *     (no "en" in the allowed set), online recognizer fa-IR.
 *  2. This filter strips any Latin-script token that still
 *     slips through, from partials AND finals, before the text
 *     reaches the editor — for every pack (tinyasr, Shenava,
 *     lombalo, Vosk, whisper.cpp, online).
 *  3. The Shenava final pass (Persian-only) remains the basis
 *     of the committed text in hybrid mode.
 *
 * The filter is surgical: Persian words glued to a Latin run
 * survive («سلامhello» → «سلام», «helloسلام» → «سلام»,
 * «می‌خوامtestبرم» → «می‌خوام برم»); punctuation that belonged
 * to a dropped Latin token goes with it («Maybe not. now» →
 * nothing, no orphan "." or ","); Persian punctuation and
 * digits (۱۲۳ / 123) are untouched; no double spaces are left.
 */
object LangLock {

    class Result(val text: String, val droppedTokens: Int)

    private fun isLatinLetter(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' ||
            ch in 'À'..'Ö' || ch in 'Ø'..'ö' || ch in 'ø'..'ÿ'

    private fun isPersianLetter(ch: Char): Boolean =
        ch in '؀'..'ۿ' || ch in 'ﭐ'..'﷿' || ch in 'ﹰ'..'﻿'

    /** Punctuation that dies with a dropped Latin token. */
    private fun isLatinPunct(ch: Char): Boolean =
        ch in ".,;:!?،؛؟\"'«»()[]{}<>|/\\@#$%^&*_+=~`"

    /**
     * Strip Latin-script tokens from [input]. A token is a maximal
     * run of Latin letters with internal apostrophes/hyphens/digits
     * between letters (don't, well-known, abc123). Returns the
     * cleaned text (single spaces, trimmed, one trailing space
     * preserved when the input had one and text remains — partials
     * rely on it) and how many Latin tokens were dropped.
     */
    fun filter(input: String): Result {
        if (input.isEmpty()) return Result(input, 0)
        var hasLatin = false
        for (ch in input) if (isLatinLetter(ch)) { hasLatin = true; break }
        if (!hasLatin) return Result(input, 0)

        val out = StringBuilder(input.length)
        var dropped = 0
        var i = 0
        val n = input.length
        while (i < n) {
            val ch = input[i]
            if (isLatinLetter(ch)) {
                // Consume the Latin token: letters, plus internal
                // ' / - / digits only when a letter follows them.
                var j = i
                while (j < n) {
                    val c = input[j]
                    if (isLatinLetter(c)) { j++; continue }
                    if ((c == '\'' || c == '’' || c == '-' || c in '0'..'9') &&
                        j + 1 < n && isLatinLetter(input[j + 1])
                    ) { j++; continue }
                    break
                }
                dropped++
                // Punctuation glued to the dropped token dies too,
                // unless Persian text follows it directly (then the
                // punctuation belongs to the Persian side).
                var k = j
                while (k < n && isLatinPunct(input[k])) k++
                val afterPunctPersian = k < n && isPersianLetter(input[k])
                if (!afterPunctPersian) {
                    j = k
                }
                // Persian glued on BOTH sides of the dropped run:
                // keep the words apart with one space.
                val prevPersian = out.isNotEmpty() &&
                    isPersianLetter(out[out.length - 1])
                val nextPersian = j < n && isPersianLetter(input[j])
                if (prevPersian && nextPersian) out.append(' ')
                i = j
                continue
            }
            out.append(ch)
            i++
        }

        // Collapse the gaps the dropped tokens left behind.
        val collapsed = StringBuilder(out.length)
        var prevSpace = true // also trims the head
        for (ch in out) {
            if (ch == ' ' || ch == '\t') {
                if (!prevSpace) collapsed.append(' ')
                prevSpace = true
            } else {
                collapsed.append(ch)
                prevSpace = false
            }
        }
        var text = collapsed.toString().trim()
        // Orphan punctuation at the edges (left by dropped tokens
        // at the start/end) is removed; Persian ،؟؛ stay.
        while (text.isNotEmpty() && text[0] in ".,;:!?،؛؟") {
            text = text.substring(1).trimStart()
        }
        if (text.isNotEmpty() && input.endsWith(' ')) text += " "
        return Result(text, dropped)
    }
}
