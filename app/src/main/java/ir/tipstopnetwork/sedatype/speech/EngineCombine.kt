package ir.tipstopnetwork.sedatype.speech

import ir.tipstopnetwork.sedatype.ime.CorrectionLevel

/**
 * Engine combination (v0.9.33) — ROVER-lite voting between the
 * live tinyasr draft and Shenava's offline pass.
 *
 * History, honestly: the v0.4–v0.7 ROVER ensemble ran several
 * engines over the whole utterance and voted; Armin removed it
 * (2026-12-09) because it was far too slow for a keyboard — he
 * wants to SPEAK AND SEE THE TEXT. Since v0.9.7 the combination
 * is the hybrid: tinyasr writes live, Shenava re-decodes each
 * closed segment + the whole session offline and its text used
 * to REPLACE the draft wholesale. Wholesale replacement wastes
 * the one signal two engines give for free — where they AGREE,
 * the word is almost certainly right; where they disagree, the
 * lexicon can arbitrate. That is what this object does, on text
 * only: no extra model, no extra decode, microseconds of DP.
 *
 * Voting rules (precision-over-coverage, the v0.9.25 law):
 *  - agreement            → keep the word;
 *  - disagreement, exactly one side lexicon-known/protected
 *                         → the known side wins at every level;
 *  - disagreement, both or neither known
 *                         → LOW keeps tinyasr (never touch a
 *                           possibly-healthy word), HIGH trusts
 *                           Shenava's full-context decode;
 *  - word only Shenava heard (insertion)
 *                         → LOW keeps it only when known,
 *                           HIGH keeps it;
 *  - word only tinyasr heard (deletion)
 *                         → LOW keeps it, HIGH drops it unless
 *                           known.
 *
 * Sanity gate: when the token counts diverge wildly the offline
 * pass is not describing the same speech (truncation /
 * hallucination) and the tinyasr text stands untouched.
 *
 * CorrectionLevel.OFF never reaches here — HybridEngine gates
 * the whole Shenava pass off, so OFF stays byte-for-byte raw.
 */
object EngineCombine {

    data class Result(
        val text: String,
        val agree: Int,
        val disagree: Int,
        val choseTiny: Int,
        val choseShenava: Int,
        /** True when the sanity gate rejected Shenava wholesale. */
        val rejected: Boolean
    )

    private const val PUNCT = "،.؟!؛:«»()\"'…"

    /**
     * Combine [tiny] (live draft, already pipeline-cleaned) with
     * [shenava] (offline pass, already pipeline-cleaned).
     * [isKnown] answers lexicon/protected membership for a bare
     * word core (punctuation already stripped by the caller
     * contract — this object strips it before asking).
     */
    fun combine(
        tiny: String,
        shenava: String,
        level: CorrectionLevel,
        isKnown: (String) -> Boolean
    ): Result {
        val a = tiny.trim().split(' ').filter { it.isNotEmpty() }
        val b = shenava.trim().split(' ').filter { it.isNotEmpty() }
        if (a.isEmpty() || b.isEmpty() || a == b) {
            return Result(
                if (a.isEmpty()) shenava.trim() else tiny.trim(),
                agree = minOf(a.size, b.size), disagree = 0,
                choseTiny = 0, choseShenava = 0, rejected = false
            )
        }
        // Sanity gate: wildly different word counts = the
        // offline pass heard different speech. Keep tinyasr.
        val maxDiff = maxOf(2, (maxOf(a.size, b.size) * 2 + 4) / 5)
        if (kotlin.math.abs(a.size - b.size) > maxDiff) {
            return Result(
                tiny.trim(), agree = 0, disagree = 0,
                choseTiny = a.size, choseShenava = 0, rejected = true
            )
        }

        val pairs = align(a, b)
        var agree = 0
        var disagree = 0
        var choseTiny = 0
        var choseShenava = 0
        val out = ArrayList<String>(maxOf(a.size, b.size))
        for ((ta, tb) in pairs) {
            when {
                ta != null && tb != null && core(ta) == core(tb) -> {
                    agree++
                    // Prefer Shenava's surface form on agreement
                    // (its ZWNJ/punctuation survived the same
                    // pipeline; identical cores differ at most
                    // in attached punctuation).
                    out.add(tb)
                }
                ta != null && tb != null -> {
                    disagree++
                    val ka = isKnown(core(ta))
                    val kb = isKnown(core(tb))
                    val pickShenava = when {
                        kb && !ka -> true
                        ka && !kb -> false
                        else -> level == CorrectionLevel.HIGH
                    }
                    if (pickShenava) {
                        choseShenava++; out.add(tb)
                    } else {
                        choseTiny++; out.add(ta)
                    }
                }
                tb != null -> { // only Shenava heard it
                    disagree++
                    if (level == CorrectionLevel.HIGH || isKnown(core(tb))) {
                        choseShenava++; out.add(tb)
                    } else {
                        choseTiny++
                    }
                }
                ta != null -> { // only tinyasr heard it
                    disagree++
                    if (level != CorrectionLevel.HIGH || isKnown(core(ta))) {
                        choseTiny++; out.add(ta)
                    } else {
                        choseShenava++
                    }
                }
            }
        }
        return Result(
            out.joinToString(" "), agree, disagree,
            choseTiny, choseShenava, rejected = false
        )
    }

    private fun core(token: String): String =
        token.trim { it in PUNCT || it == '‌' }

    /**
     * Word-level alignment (Levenshtein DP). Substitution is
     * cheaper for look-alike words so near-misses pair up as a
     * disagreement slot instead of an insert+delete pair.
     * Returns (tinyWord?, shenavaWord?) slots in order.
     */
    private fun align(
        a: List<String>,
        b: List<String>
    ): List<Pair<String?, String?>> {
        val n = a.size
        val m = b.size
        val dp = Array(n + 1) { DoubleArray(m + 1) }
        for (i in 1..n) dp[i][0] = i.toDouble()
        for (j in 1..m) dp[0][j] = j.toDouble()
        for (i in 1..n) {
            for (j in 1..m) {
                val sub = dp[i - 1][j - 1] + subCost(a[i - 1], b[j - 1])
                val del = dp[i - 1][j] + 1.0
                val ins = dp[i][j - 1] + 1.0
                dp[i][j] = minOf(sub, del, ins)
            }
        }
        val slots = ArrayList<Pair<String?, String?>>()
        var i = n
        var j = m
        while (i > 0 || j > 0) {
            when {
                i > 0 && j > 0 &&
                    dp[i][j] == dp[i - 1][j - 1] + subCost(a[i - 1], b[j - 1]) -> {
                    slots.add(a[i - 1] to b[j - 1]); i--; j--
                }
                i > 0 && dp[i][j] == dp[i - 1][j] + 1.0 -> {
                    slots.add(a[i - 1] to null); i--
                }
                else -> {
                    slots.add(null to b[j - 1]); j--
                }
            }
        }
        slots.reverse()
        return slots
    }

    private fun subCost(x: String, y: String): Double {
        val cx = core(x)
        val cy = core(y)
        if (cx == cy) return 0.0
        val d = editDistance(cx, cy, cap = 3)
        return when {
            d <= 1 -> 0.3
            d == 2 -> 0.6
            cx.startsWith(cy) || cy.startsWith(cx) -> 0.6
            else -> 1.0
        }
    }

    private fun editDistance(x: String, y: String, cap: Int): Int {
        if (kotlin.math.abs(x.length - y.length) > cap) return cap + 1
        var prev = IntArray(y.length + 1) { it }
        for (i in 1..x.length) {
            val cur = IntArray(y.length + 1)
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..y.length) {
                cur[j] = minOf(
                    prev[j] + 1,
                    cur[j - 1] + 1,
                    prev[j - 1] + if (x[i - 1] == y[j - 1]) 0 else 1
                )
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > cap) return cap + 1
            prev = cur
        }
        return prev[y.length]
    }
}
