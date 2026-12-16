package ir.tipstopnetwork.sedatype.speech

/**
 * Light, deterministic Persian normalization for FINAL dictation text.
 *
 * Applied once, centrally, in [DictationEngine] (step 2). This is the
 * ONLY text step after LangLock: character normalization, punctuation
 * spacing, definite ZWNJ rules (می/نمی/بی/نا prefixes; ها/های/هایی/تر/
 * ترین/ام/ای/است suffixes; whitelisted «هم» compounds) and segment-end
 * punctuation. No lexicon, no dictionary guessing, no neural pass, no
 * cloud — when a rule is unsure, the text is untouched, and nothing
 * ever joins across a punctuation boundary. Runs once per final, so it
 * is allocation-light: a couple of linear passes, no regex.
 *
 * Branch 3 (0.3.4 first slice, 0.3.5 device fixes, «متن زنده به
 * سبک تلگرام»): spoken
 * punctuation commands and Persian digits, final text only, inside
 * the dictation contract — never keyboard autocorrect (removed),
 * no lexicon/Shenava/voting. Spoken marks convert ONLY where the
 * command reading is unambiguous: at the very end of the final, or
 * carrying its own punctuation («تمام نقطه. حالا…»). A bare «نقطه»
 * mid-sentence is an ordinary word and stays («این نقطه شروع است»).
 * Latin digits become real Persian digits (U+06F0–U+06F9) except in
 * technical tokens (letters, links, versions like 0.3.4).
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
     * Present-tense verb forms that may arrive glued to می/نمی
     * («نمیرم», «میروم» — 0.3.5 device test). Whitelist only: the
     * remainder after the prefix must be exactly one of these, so
     * ordinary words («میراث», «نمیکت», «میدان», «میوه») never split.
     */
    private val VERB_FORMS = setOf(
        "روم", "روی", "رود", "رویم", "روید", "روند",
        "رم", "ری", "ره", "ریم", "رید", "رن",
        "دانم", "دانی", "داند", "دانیم", "دانید", "دانند",
        "توانم", "توانی", "تواند", "توانیم", "توانید", "توانند",
        "خواهم", "خواهی", "خواهد", "خواهیم", "خواهید", "خواهند",
        "کنم", "کنی", "کند", "کنیم", "کنید", "کنند",
        "شوم", "شوی", "شود", "شویم", "شوید", "شوند",
        "گویم", "گویی", "گوید", "گوییم", "گویید", "گویند",
        "آیم", "آیی", "آید", "آییم", "آیید", "آیند",
        "گیرم", "گیری", "گیرد", "گیریم", "گیرید", "گیرند",
        "زنم", "زنی", "زند", "زنیم", "زنید", "زنند",
        "خورم", "خوری", "خورد", "خوریم", "خورید", "خورند",
        "بینم", "بینی", "بیند", "بینیم", "بینید", "بینند",
        "نویسم", "نویسی", "نویسد", "نویسیم", "نویسید", "نویسند",
        "نشینم", "نشینی", "نشیند", "نشینیم", "نشینید", "نشینند",
        "مانم", "مانی", "ماند", "مانیم", "مانید", "مانند",
        "رسم", "رسی", "رسد", "رسیم", "رسید", "رسند",
        "دهم", "دهی", "دهد", "دهیم", "دهید", "دهند",
        "برم", "بری", "برد", "بریم", "برید", "برند",
        "خرم", "خری", "خرد", "خریم", "خرید", "خرند"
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

        // Pass 2 — tokenize on whitespace (collapses repeated spaces),
        // split trailing punctuation off each token, apply ZWNJ rules
        // on whole words only, then re-join with single spaces and
        // punctuation glued to the previous token (no space before it,
        // exactly one space after via the token join).
        val rawTokens = norm.toString().split(' ', '\t', '\n', '\r')
        val cores = ArrayList<String>(rawTokens.size)
        val puncts = ArrayList<String>(rawTokens.size)
        for (tok in rawTokens) {
            if (tok.isEmpty()) continue
            var end = tok.length
            while (end > 0 && (tok[end - 1] in PUNCT || tok[end - 1] == ZWNJ)) end--
            // A trailing ZWNJ with nothing after it is an artifact — drop it.
            val rawCore = tok.substring(0, end)
            cores.add(rawCore)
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
                // Residue of a spoken command the engine half-applied
                // (0.3.5 device test: «حالت چطوره؟ سوال» — the mark
                // arrived but the command word stayed). A trailing
                // command word whose mark already sits on the
                // previous token is dropped, never duplicated.
                // «سوال» as an ordinary mid-sentence word («یه سوال
                // دارم») is untouched: it is not last / no mark before.
                i == cores.lastIndex && outCores.isNotEmpty() &&
                    residueMark(core) != null &&
                    outPuncts.last().contains(residueMark(core)!!) -> {
                    stats.spokenPunct++
                }
                // «؟ علامت سوال» / «! علامت تعجب»: whole two-token
                // command left after its own mark -> drop both.
                core == "علامت" && punct.isEmpty() &&
                    i + 1 == cores.lastIndex &&
                    residueMark(cores[i + 1]) != null &&
                    outCores.isNotEmpty() &&
                    outPuncts.last().contains(residueMark(cores[i + 1])!!) -> {
                    stats.spokenPunct++
                    i++ // consumed «سوال»/«تعجب» too
                }
                // Spoken punctuation command (branch 3): converts
                // only at the end of the final or when the command
                // token carries its own mark; a bare mid-sentence
                // «نقطه»/«ویرگول» is an ordinary word, untouched.
                spokenMark(core, punct, i == cores.lastIndex) != null &&
                    outCores.isNotEmpty() && outPuncts.last().isEmpty() -> {
                    val mark = spokenMark(core, punct, i == cores.lastIndex)!!
                    val last = outCores.lastIndex
                    outPuncts[last] = mark
                    stats.spokenPunct++
                }
                // «علامت سؤال» / «علامت تعجب» two-token commands,
                // same conservative positions as above.
                core == "علامت" && punct.isEmpty() &&
                    i + 1 < cores.size &&
                    spokenMark("علامت " + cores[i + 1], puncts[i + 1],
                        i + 1 == cores.lastIndex) != null &&
                    outCores.isNotEmpty() && outPuncts.last().isEmpty() -> {
                    val mark = spokenMark("علامت " + cores[i + 1],
                        puncts[i + 1], i + 1 == cores.lastIndex)!!
                    val last = outCores.lastIndex
                    outPuncts[last] = mark
                    stats.spokenPunct++
                    i++ // consumed «سؤال»/«تعجب» too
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
                    // Glued می/نمی + whitelisted verb («نمیرم» ->
                    // «نمی‌رم», «میروم» -> «می‌روم»); ordinary words
                    // whose remainder is not a verb form stay whole.
                    val joined = joinedPrefix(core)
                    if (joined != null) stats.zwnj++
                    outCores.add(joined ?: core)
                    outPuncts.add(punct)
                }
            }
            i++
        }

        val out = StringBuilder(norm.length)
        for (j in outCores.indices) {
            if (j > 0) out.append(' ')
            out.append(persianDigits(outCores[j]))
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
        /** ZWNJ joins applied by [clean]. */
        @Volatile var zwnj: Int = 0
        /** Spoken punctuation commands converted by [clean]. */
        @Volatile var spokenPunct: Int = 0
        fun any(): Boolean = questions > 0 || exclamations > 0 || strips > 0 ||
            zwnj > 0 || spokenPunct > 0
        override fun toString(): String =
            "q=$questions ex=$exclamations strip=$strips zwnj=$zwnj sp=$spokenPunct"
    }

    @Volatile var lastPunctStats: PunctStats = PunctStats()
        private set

    /** Mark a trailing command word would duplicate, or null. */
    private fun residueMark(core: String): String? = when (core) {
        "نقطه" -> "."
        "ویرگول" -> "،"
        "سوال", "سؤال" -> "؟"
        "تعجب" -> "!"
        else -> null
    }

    /** «نمیرم» -> «نمی‌رم» for whitelisted verb forms only. */
    private fun joinedPrefix(core: String): String? {
        for (prefix in listOf("نمی", "می")) {
            if (core.startsWith(prefix)) {
                val rest = core.substring(prefix.length)
                if (rest in VERB_FORMS) return prefix + ZWNJ + rest
            }
        }
        return null
    }

    /**
     * Spoken punctuation command -> mark, or null when [core] is not
     * a command in a safe position. Safe = last token of the final,
     * or the command carries its own punctuation («نقطه.»). «ویرگول»
     * at the end still converts to «،» (the user asked for it).
     */
    private fun spokenMark(core: String, punct: String, isLast: Boolean): String? {
        val mark = when (core) {
            "نقطه" -> "."
            "ویرگول" -> "،"
            "علامت سؤال", "علامت سوال" -> "؟"
            "علامت تعجب" -> "!"
            else -> return null
        }
        return if (isLast || punct.isNotEmpty()) mark else null
    }

    /**
     * Latin digits -> real Persian digits (U+06F0–U+06F9), final
     * text only. Technical tokens stay untouched: anything with a
     * Latin letter, link/code characters, or a version shape
     * (digit.digit.digit…). A single decimal keeps its dot.
     */
    private fun persianDigits(core: String): String {
        if (core.none { it in '0'..'9' }) return core
        if (core.any { it in 'a'..'z' || it in 'A'..'Z' || it in ":@#_/\\" }) {
            return core
        }
        if (core.count { it == '.' } >= 2) return core // version 0.3.4
        return buildString(core.length) {
            for (ch in core) {
                append(if (ch in '0'..'9') '۰' + (ch - '0') else ch)
            }
        }
    }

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
