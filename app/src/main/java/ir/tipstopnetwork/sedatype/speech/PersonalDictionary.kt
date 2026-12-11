package ir.tipstopnetwork.sedatype.speech

import android.content.Context

/**
 * Personal learned dictionary (v0.9.16, «فرهنگ لغت شخصی»).
 *
 * When the user hand-edits a dictated final (detected by the
 * IME through its existing edit machinery — the hybrid
 * replacement guard and the previous-final check in
 * handleFinal), the word-level diff between what dictation
 * produced and what the user kept is mined for CONFIDENT
 * replacement pairs: equal token counts, at most two differing
 * positions, and each differing pair single-word ↔ single-word
 * with a small edit distance (≤ 2 on normalized keys) or a
 * pure form/ZWNJ difference.
 *
 * Pairs live in an app-private SharedPreferences file on the
 * device only, each with an observation counter. From the
 * SECOND observation on, a pair is applied deterministically
 * inside [LexiconCorrector] with priority ABOVE every general
 * pass (form / confusion / typo). One sighting never changes
 * anything — a single edit can be a one-off.
 *
 * Managed from the app's «فرهنگ لغت شخصی» card (list, delete
 * one, clear all). Never throws into the input path.
 */
object PersonalDictionary {

    private const val PREFS = "sedatype_personal_dict"
    private const val KEY_PREFIX = "p/"
    private const val SEP = ""
    private const val MAX_PAIRS = 500

    /** A pair must be observed this many times before it applies. */
    const val APPLY_MIN_COUNT = 2

    data class LearnedPair(val wrong: String, val right: String, val count: Int)

    @Volatile private var cache: HashMap<String, LearnedPair>? = null

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    private fun loaded(context: Context): HashMap<String, LearnedPair> {
        cache?.let { return it }
        val map = HashMap<String, LearnedPair>()
        for ((k, v) in prefs(context).all) {
            if (!k.startsWith(KEY_PREFIX) || v !is String) continue
            val wrong = k.substring(KEY_PREFIX.length)
            val idx = v.lastIndexOf(SEP)
            if (idx <= 0) continue
            val right = v.substring(0, idx)
            val count = v.substring(idx + 1).toIntOrNull() ?: continue
            map[LexiconCorrector.keyOf(wrong)] = LearnedPair(wrong, right, count)
        }
        cache = map
        return map
    }

    /**
     * The learned replacement for [core], or null when no pair
     * has reached [APPLY_MIN_COUNT] observations yet.
     */
    fun replacementFor(context: Context, core: String): String? {
        val map = try {
            loaded(context)
        } catch (_: Throwable) {
            return null
        }
        val pair = map[LexiconCorrector.keyOf(core)] ?: return null
        // v0.9.25: a shortened-form pair learned from an
        // incomplete edit (کاربری‌شون→کاربری‌شو) never applies,
        // even if an older build already stored it.
        if (isShortenedPair(pair.wrong, pair.right)) return null
        return if (pair.count >= APPLY_MIN_COUNT) pair.right else null
    }

    /** All learned pairs, most-observed first (settings UI). */
    fun allPairs(context: Context): List<LearnedPair> =
        loaded(context).values.sortedWith(
            compareByDescending<LearnedPair> { it.count }.thenBy { it.wrong }
        )

    @Synchronized
    fun removePair(context: Context, wrong: String) {
        prefs(context).edit().remove(KEY_PREFIX + wrong).apply()
        cache?.remove(LexiconCorrector.keyOf(wrong))
    }

    @Synchronized
    fun clearAll(context: Context) {
        val ed = prefs(context).edit()
        for (k in prefs(context).all.keys) {
            if (k.startsWith(KEY_PREFIX)) ed.remove(k)
        }
        ed.apply()
        cache?.clear()
    }

    @Synchronized
    private fun recordPair(context: Context, wrong: String, right: String) {
        val map = loaded(context)
        val key = LexiconCorrector.keyOf(wrong)
        val existing = map[key]
        if (existing == null && map.size >= MAX_PAIRS) return
        // Same correction again → count grows. A DIFFERENT
        // correction of the same word restarts the count: the
        // user's latest preference must re-earn its two sightings.
        val count = if (existing != null && existing.right == right) {
            existing.count + 1
        } else {
            1
        }
        val pair = LearnedPair(wrong, right, count)
        map[key] = pair
        prefs(context).edit()
            .putString(KEY_PREFIX + wrong, right + SEP + count).apply()
        ErrLog.log(context, "personal", "personal: learned $wrong→$right count=$count")
    }

    /**
     * Mine [dictated] → [edited] for confident replacement
     * pairs and record them. Called by the IME when it detects
     * the user hand-edited a dictated final in place.
     */
    fun learnFromEdit(context: Context, dictated: String, edited: String) {
        try {
            if (dictated.isBlank() || edited.isBlank()) return
            val d = cores(dictated)
            val e = cores(edited)
            if (d.isEmpty() || d.size != e.size) return
            val diffs = ArrayList<Pair<String, String>>()
            for (i in d.indices) {
                if (d[i] != e[i]) diffs.add(d[i] to e[i])
            }
            if (diffs.isEmpty() || diffs.size > 2) return
            for ((wrong, right) in diffs) {
                if (isConfidentPair(wrong, right)) {
                    recordPair(context, wrong, right)
                }
            }
        } catch (_: Throwable) {
            // Learning must never break text input.
        }
    }

    /** Whitespace tokens with punctuation/ZWNJ edges stripped. */
    private fun cores(text: String): List<String> {
        val out = ArrayList<String>()
        for (tok in text.split(' ', '\t', '\n', '\r')) {
            if (tok.isEmpty()) continue
            val core = tok.trim { it in "،.؟!؛:«»\"'()…" }
                .trimEnd('‌', 'ـ')
            if (core.isNotEmpty()) out.add(core)
        }
        return out
    }

    /**
     * v0.9.25: [right] is just [wrong] with its tail cut off
     * (کاربری‌شون→کاربری‌شو) — the signature of an edit
     * snapshot taken mid-typing/deleting, not a correction
     * the user meant to teach. Such pairs are never learned
     * and never applied.
     */
    fun isShortenedPair(wrong: String, right: String): Boolean {
        val wk = LexiconCorrector.keyOf(wrong)
        val rk = LexiconCorrector.keyOf(right)
        return rk.length < wk.length && wk.startsWith(rk)
    }

    private fun isConfidentPair(wrong: String, right: String): Boolean {
        if (wrong == right) return false
        if (isShortenedPair(wrong, right)) return false
        if (wrong.length !in 3..24 || right.length !in 3..24) return false
        // Tokens carrying digits are likely personal data or
        // codes — never learned, never sent anywhere.
        if (wrong.any { it.isDigit() } || right.any { it.isDigit() }) return false
        val wk = LexiconCorrector.keyOf(wrong)
        val rk = LexiconCorrector.keyOf(right)
        if (wk == rk) return true // pure form / ZWNJ preference
        return editDistance(wk, rk, 2) <= 2
    }

    /** Plain Levenshtein with early exit above [maxDist]. */
    private fun editDistance(a: String, b: String, maxDist: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > maxDist) return maxDist + 1
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > maxDist) return maxDist + 1
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }
}
