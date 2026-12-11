package ir.tipstopnetwork.sedatype.speech

/**
 * Lightweight Persian post-processing for FINAL dictation results.
 *
 * Applied once, centrally, in [ModeSpeechEngine] so both engines
 * (offline tinyasr and the online system recognizer) and both surfaces
 * (IME voice panel + DictationActivity) get the same cleaned text.
 *
 * Rules are deliberately conservative — character normalization,
 * punctuation spacing, and ZWNJ only for a small list of well-known
 * patterns (می/نمی prefixes; ها/های/تر/ترین/ام/ای/است suffixes).
 * No aggressive rewriting. Runs once per final transcript, so it is
 * written allocation-light: a couple of linear passes, no regex.
 *
 * v0.9.4: the deterministic rule layer is stronger (Hazm-style):
 * بی/نا prefixes join forward, «هم» joins only for a whitelist of
 * compounds, «هایی» joins backward, and a small corrections
 * dictionary fixes frequent ASR misspellings (جیبور → جی‌بورد…).
 * Every applied fix is counted into [PunctStats.zwnj] and lands in
 * the ErrLog session summary next to the punctuation counters.
 * Still conservative: when a rule is unsure, the text is untouched,
 * and nothing ever joins across a punctuation boundary.
 */
object PersianTextCleaner {

    private const val ZWNJ = '‌'

    private val PREFIXES = setOf("می", "نمی", "بی", "نا")
    private val SUFFIXES = setOf("ها", "های", "هایی", "تر", "ترین", "ام", "ای", "است")
    private const val PUNCT = "،.؟!؛:"

    /** Second tokens for which a leading «هم» joins with ZWNJ (whitelist only). */
    private val HAM_COMPANIONS = setOf(
        "راه", "کار", "شهری", "کلاسی", "کلاس", "سفر",
        "نشین", "صحبت", "پیمان", "دوره", "فکر", "دل"
    )

    /**
     * Corrections dictionary — exact-token replacements for frequent
     * ASR misspellings. Keep SMALL and safe (≤15 entries); this map
     * is the marked place for future growth.
     */
    private val TOKEN_FIXES: Map<String, String> = mapOf(
        "جیبورد" to "جی" + ZWNJ + "بورد",
        "جیبور" to "جی" + ZWNJ + "بورد",
        "کیبرد" to "کیبورد",
        "انلاین" to "آنلاین",
        "افلاین" to "آفلاین",
        "نیمفاصله" to "نیم" + ZWNJ + "فاصله",
        "بهروزرسانی" to "به" + ZWNJ + "روزرسانی",
        "پیامرسان" to "پیام" + ZWNJ + "رسان",
        // v0.9.15: the flagship mis-hearing — pinned here (in
        // the always-on cleaner) so it is fixed even before
        // the lexicon finishes loading and in online mode.
        "ایرانسر" to "ایرانسل"
    )

    /** Multi-token phrase replacements, applied before tokenizing. */
    private val PHRASE_FIXES: Map<String, String> = mapOf(
        "جی برد" to "جی" + ZWNJ + "بورد"
    )

    fun clean(input: String): String {
        if (input.isBlank()) return ""
        val stats = PunctStats()

        // Pass 1 — normalize Arabic look-alikes to Persian, drop
        // tatweel and Arabic diacritics (fatha/damma/shadda/…).
        val norm = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                'ي' -> norm.append('ی')
                'ك' -> norm.append('ک')
                'ة' -> norm.append('ه')
                'ؤ' -> norm.append('و')
                'إ', 'أ' -> norm.append('ا')
                'ـ' -> Unit // tatweel
                in 'ً'..'ٟ', 'ٰ' -> Unit // diacritics U+064B..U+065F, U+0670
                else -> norm.append(ch)
            }
        }

        // Pass 1.5 (v0.9.4) — phrase-level dictionary fixes on the
        // normalized text, before tokenizing (e.g. «جی برد»).
        var normText = norm.toString()
        for ((from, to) in PHRASE_FIXES) {
            // Word-boundary-safe replacement: the phrase must be
            // flanked by whitespace/punctuation, never mid-token.
            val sb = StringBuilder(normText.length)
            var i = 0
            var count = 0
            while (i < normText.length) {
                val idx = normText.indexOf(from, i)
                if (idx < 0) {
                    sb.append(normText, i, normText.length)
                    break
                }
                val beforeOk = idx == 0 || normText[idx - 1] in " \t\n\r"
                val afterIdx = idx + from.length
                val afterOk = afterIdx >= normText.length ||
                    normText[afterIdx] in " \t\n\r،.؟!؛:"
                if (beforeOk && afterOk) {
                    sb.append(normText, i, idx)
                    sb.append(to)
                    count++
                    i = afterIdx
                } else {
                    sb.append(normText, i, idx + 1)
                    i = idx + 1
                }
            }
            if (count > 0) {
                normText = sb.toString()
                stats.zwnj += count
            }
        }

        // Pass 2 — tokenize on whitespace (collapses repeated spaces),
        // split trailing punctuation off each token, apply ZWNJ rules
        // on whole words only, then re-join with single spaces and
        // punctuation glued to the previous token (no space before it,
        // exactly one space after via the token join).
        val rawTokens = normText.split(' ', '\t', '\n', '\r')
        val cores = ArrayList<String>(rawTokens.size)
        val puncts = ArrayList<String>(rawTokens.size)
        for (tok in rawTokens) {
            if (tok.isEmpty()) continue
            var end = tok.length
            while (end > 0 && (tok[end - 1] in PUNCT || tok[end - 1] == ZWNJ)) end--
            // A trailing ZWNJ with nothing after it is an artifact — drop it.
            val rawCore = tok.substring(0, end)
            // v0.9.4: exact-token dictionary fix (e.g. جیبور → جی‌بورد).
            val fixed = TOKEN_FIXES[rawCore]
            if (fixed != null) stats.zwnj++
            cores.add(fixed ?: rawCore)
            puncts.add(tok.substring(end).trim(ZWNJ))
        }

        val outCores = ArrayList<String>(cores.size)
        val outPuncts = ArrayList<String>(cores.size)
        var i = 0
        while (i < cores.size) {
            val core = cores[i]
            val punct = puncts[i]
            when {
                // Lone punctuation token → glue onto previous token.
                core.isEmpty() && punct.isNotEmpty() && outCores.isNotEmpty() -> {
                    val last = outPuncts.lastIndex
                    outPuncts[last] = outPuncts[last] + punct
                }
                // Prefix می / نمی / بی / نا + verb → join forward with ZWNJ.
                core in PREFIXES && punct.isEmpty() &&
                    i + 1 < cores.size && cores[i + 1].isNotEmpty() -> {
                    outCores.add(core + ZWNJ + cores[i + 1])
                    outPuncts.add(puncts[i + 1])
                    stats.zwnj++
                    i++ // consumed the next token too
                }
                // «هم» + whitelisted compound head → join forward with ZWNJ.
                core == "هم" && punct.isEmpty() &&
                    i + 1 < cores.size && cores[i + 1] in HAM_COMPANIONS -> {
                    outCores.add(core + ZWNJ + cores[i + 1])
                    outPuncts.add(puncts[i + 1])
                    stats.zwnj++
                    i++ // consumed the next token too
                }
                // Suffix (ها، تر، است…) → join backward with ZWNJ.
                core in SUFFIXES && outCores.isNotEmpty() &&
                    outPuncts.last().isEmpty() -> {
                    val last = outCores.lastIndex
                    outCores[last] = outCores[last] + ZWNJ + core
                    outPuncts[last] = punct
                    stats.zwnj++
                }
                else -> {
                    outCores.add(core)
                    outPuncts.add(punct)
                }
            }
            i++
        }

        val out = StringBuilder(norm.length)
        for (j in outCores.indices) {
            if (j > 0) out.append(' ')
            out.append(outCores[j])
            out.append(outPuncts[j])
        }
        // Final stage (v0.9.2): segment-end punctuation fix. Runs
        // ONLY here — on final/commit text, never on partials, so
        // the live composing text never flickers.
        return fixSegmentEnd(out.toString().trim(), stats)
    }

    // ---------------------------------------------------------------
    // Segment-end punctuation (v0.9.2)
    //
    // Why: the tinyasr library itself appends a "." whenever a
    // sentence ends without an end mark (its session's
    // end_sentence / close_last logic) — blindly, even for
    // questions. Our app code never appended one. The user wants
    // the mark to fit the sentence: «؟» for questions, «!» for
    // exclamations, and no blind period logic from us.
    //
    // Rules (conservative, rule-based):
    //  - a trailing punctuation STACK (".؟", "؟.", "..", "!."…)
    //    collapses to a single correct mark;
    //  - QUESTION if the segment starts with «آیا», or contains a
    //    question word as a standalone token, or already ends
    //    with «؟» → final mark «؟» (a "." is converted, a missing
    //    mark added — only in these detected cases);
    //  - EXCLAMATION if the segment starts with an interjection
    //    (وای، اوه، آخ، هورا، ای‌وای) or the engine emitted "!"
    //    → final mark "!";
    //  - otherwise the ending stays exactly as produced (the
    //    engine's own "." or no mark at all) — we never invent
    //    punctuation for plain statements.
    // ---------------------------------------------------------------

    /** Fix counters of the most recent [clean] call (same-thread read is safe). */
    class PunctStats {
        @Volatile var questions: Int = 0
        @Volatile var exclamations: Int = 0
        @Volatile var strips: Int = 0
        /** v0.9.4: ZWNJ joins + dictionary replacements applied by [clean]. */
        @Volatile var zwnj: Int = 0
        fun any(): Boolean = questions > 0 || exclamations > 0 || strips > 0 || zwnj > 0
        override fun toString(): String =
            "q=$questions ex=$exclamations strip=$strips zwnj=$zwnj"
    }

    @Volatile var lastPunctStats: PunctStats = PunctStats()
        private set

    private val QUESTION_WORDS = setOf(
        "چی", "چیه", "چرا", "چطور", "چطوری", "کی", "کیه", "کجا",
        "کدوم", "کدام", "چند", "چنده", "مگه", "نکنه", "یعنی"
    )
    private val INTERJECTIONS = setOf("وای", "اوه", "آخ", "هورا", "ای‌وای")
    private const val END_MARKS = ".؟?!…"

    private fun fixSegmentEnd(s: String, stats: PunctStats): String {
        lastPunctStats = stats
        if (s.isEmpty()) return s

        // Split off the trailing punctuation run (if any).
        var cut = s.length
        while (cut > 0 && s[cut - 1] in END_MARKS) cut--
        val core = s.substring(0, cut).trimEnd()
        val run = s.substring(cut)
        if (core.isEmpty()) return s // lone punctuation: leave it

        val tokens = core.split(' ').filter { it.isNotEmpty() }
            .map { it.trimEnd { c -> c in "،.؟!؛:" } }
        val first = tokens.firstOrNull().orEmpty()
        val hasQ = '؟' in run || '?' in run
        val hasBang = '!' in run
        val isQuestion = first == "آیا" || hasQ ||
            tokens.any { it in QUESTION_WORDS }
        val isExclamation = hasBang || first in INTERJECTIONS

        val desired = when {
            isQuestion -> "؟"
            isExclamation -> "!"
            run.isEmpty() -> ""
            hasQ -> "؟"
            hasBang -> "!"
            else -> "."
        }

        if (run.length > 1) stats.strips++ // a stack collapsed
        if (desired == "؟" && !hasQ) stats.questions++
        if (desired == "!" && !hasBang) stats.exclamations++
        if (desired == run) return s
        return core + desired
    }
}
