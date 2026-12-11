package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import ir.tipstopnetwork.sedatype.ime.CorrectionLevel
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * Internal Persian lexicon + confident-only spelling correction
 * (v0.9.9, «فرهنگ لغت داخلی»).
 *
 * Data: assets/fa_lexicon.dat — 100,794 canonical word forms
 * built from the Lilak Persian spell-checking dictionary (the
 * hunspell fa_IR wordlist shipped by LibreOffice; Apache-2.0 —
 * see docs/CREDITS.md). 40k+ entries carry their canonical ZWNJ
 * form, so the lexicon doubles as a نیم‌فاصله authority.
 *
 * Where it runs: on FINAL segment text only, AFTER
 * [PersianTextCleaner] (normalization + ZWNJ rules) and BEFORE the
 * text is committed — wired into the offline finals in
 * ModeSpeechEngine's central listener and into the hybrid Shenava
 * replacement in HybridShenavaEngine. Finals arrive on ASR worker
 * threads, so the (time-boxed) pass never blocks the UI.
 *
 * Policy — confident-only, a wrong "correction" is worse than a
 * typo:
 *  - tokens with Latin/digits, shorter than 3 or longer than 24
 *    chars are never touched;
 *  - a token already in the lexicon is never touched;
 *  - v0.9.14: known tech loanwords (LOANWORDS) are never
 *    touched, and tokens carrying a possessive/enclitic suffix
 *    never get a TYPO fix (form fixes still apply) — see FIX B
 *    in correctLoaded;
 *  - FORM fix: if the token's normalized key (ZWNJ stripped,
 *    ي/ك/ة/ؤ/أ… folded) maps to a canonical entry that differs
 *    only in ZWNJ/normalization, the canonical form replaces it;
 *  - TYPO fix: lexicon entries within edit distance 1 (token
 *    length < 7) or 2 (length ≥ 7) are candidates; the token is
 *    replaced ONLY when exactly one candidate sits at the minimal
 *    distance. Any tie → untouched.
 *  - v0.9.15: built-in proper nouns (PROPER_NOUNS — brands,
 *    ISPs and local names the hunspell list lacks, e.g. رایتل،
 *    آسیاتک، تانوما) are merged into every index at load:
 *    they are never "corrected" away and they anchor fixes.
 *    A CONFUSION pass runs before the typo pass: entries
 *    sharing the token's confusion-normalized key (ل/ر، س/ص/ث،
 *    ت/ط، ز/ذ/ض/ظ، ه/ح، ق/غ، ک/گ folded to one representative)
 *    are ranked by number of differing positions; a unique
 *    minimum of ≤ 2 differing positions wins (آسیاتگ→آسیاتک،
 *    رایطل→رایتل). And [correct] now waits — bounded, on ASR
 *    worker threads only — for an in-flight load instead of
 *    silently skipping the first finals of a process: in the
 *    IME (which never called warmUp) that race is exactly
 *    what left «ایرانسر» uncorrected.
 *  - v0.9.16: learned PERSONAL pairs ([PersonalDictionary])
 *    run before all general passes — the user's own repeated
 *    correction always wins; they apply even when the
 *    lexicon itself is unavailable (personalOnlyPass).
 *  - v0.9.18: tech vocabulary protection + shrink guards.
 *    The 0.9.17 device log showed the typo pass mangling
 *    tech words whose only near neighbour is an unrelated
 *    entry (کلودفلر→کلودل via کلودل, دیزاین→دیزین,
 *    بی‌پنل→بی‌پول): [TECH_TERMS] tokens — and any token
 *    with a tech term as a ZWNJ component (بی‌پنل via پنل) —
 *    are now fully protected. Two shrink guards join
 *    [uniqueCandidate]: a candidate equal to the token
 *    minus a trailing ی/ه is the token's own suffixed form
 *    (تغییری→تغییر, ویندوزه→ویندوز — rejected), and plural
 *    tokens ending in ها/های are never shrunk by a
 *    one-letter deletion (کردنها→کردها — rejected; ASR
 *    emits plurals ZWNJ-less, and [EXTRA_FORMS] now gives
 *    کردنها its canonical ZWNJ form-fix instead).
 *  - v0.9.25: the 0.9.24 device log showed the lexicon
 *    mangling valid spoken Persian and tech plurals
 *    (نمی‌کنه→نمی‌کنده، نمیشه→همیشه، مشتری‌ها→مشتری‌گرا،
 *    سرورهای→سروده‌ای، بی‌بی‌پی→بی‌بی‌سی، مرسی→ملسی).
 *    Four new guards: PLURAL tokens (…ها/…های/…هایی with a
 *    valid or ≥4-char stem) get form fixes only, never a
 *    confusion/typo replacement; colloquial paradigms
 *    (می‌کنه/نمی‌کنه، می‌خوام، می‌شه/نمیشه، تونستی، اینجوری،
 *    مرسی…) are protected and می/نمی-shaped tokens are never
 *    register-formalized; the confusion pass needs ≥5 chars
 *    (≤1 differing position under 7); and a typo candidate
 *    must be a common/proper/tech word or a pure phonetic
 *    (confusion-group) substitution — rare look-alikes
 *    (پرتکلای→پرتکلفی، کانفلی→کانلی، اینوی→مینوی) no longer
 *    win. Tech vocabulary grew (بی‌بی‌پی، کانفیگ، مشتری،
 *    دامنه، کیبورد + their plurals).
 *  - v0.9.36: LOW ate healthy short colloquial words absent
 *    from the Lilak list (پولی→ولی، بمون→بدون in the 0.9.35
 *    log): the anchor allowance had no token-length guard.
 *    LOW now never typo-replaces a ≤4-char token and never
 *    shrinks a ≤6-char token; the ماندن/نشستن/پاشدن paradigms
 *    and پولی are protected forms. HIGH/OFF unchanged.
 *
 * Loading is lazy and off-thread: the first final kicks off the
 * load and is itself left uncorrected; later finals are checked
 * against the in-memory set. Any failure anywhere → original text.
 */
object LexiconCorrector {

    private const val ASSET = "fa_lexicon.dat"
    private const val TIME_BUDGET_MS = 150L
    private const val MAX_TOKENS = 40
    private const val MAX_TOKEN_LEN = 24
    // v0.9.15: bounded wait for an in-flight lexicon load
    // inside correct() — finals arrive on ASR worker threads,
    // never on the UI thread, so this cannot jank the UI.
    private const val LOAD_WAIT_MS = 700L

    // v0.9.14 (FIX B): possessive/enclitic suffixes (longest
    // first) and the built-in loanword guard set — common tech
    // loanwords the Lilak wordlist does not carry, whose absence
    // made the typo pass "correct" them into unrelated words.
    // v0.9.17: colloquial plural suffixes (شون/تون/مون) join the
    // guard list — توشون must never be "corrected" to توتون.
    private val SUFFIXES = listOf("شان", "مان", "تان", "شون", "تون", "مون", "ش", "ت", "م")
    private val LOANWORDS = setOf(
        "کیبورد", "موبایل", "اینترنت", "آنلاین", "آفلاین",
        "تلگرام", "اینستاگرام"
    )
    private val LOANWORD_KEYS: Set<String> = LOANWORDS.map { keyOf(it) }.toSet()

    // v0.9.17: protected colloquial forms — valid spoken-Persian
    // verb paradigms and imperatives the hunspell list lacks.
    // A protected token is never "corrected" (اومدم must not
    // become اومدن; بذار must not become بزار).
    private val PROTECTED_FORMS = setOf(
        "اومدم", "اومدی", "اومده", "اومدیم", "اومدید", "اومدن",
        "رفتم", "رفتی", "رفته", "رفتیم", "رفتید", "رفتن",
        "گفتم", "گفتی", "گفته", "گفتیم", "گفتید", "گفتن",
        "کردم", "کردی", "کرده", "کردیم", "کردید", "کردن",
        "شدم", "شدی", "شده", "شدیم", "شدید", "شدن",
        "بودم", "بودی", "بوده", "بودیم", "بودید", "بودن",
        "خوردم", "خوردی", "خورده", "خوردیم", "خوردید", "خوردن",
        "دادم", "دادی", "داده", "دادیم", "دادید", "دادن",
        "بذار", "بذارم", "بذاری", "بذاره", "بذاریم", "بذارید", "بذارن",
        "می‌کنم", "می‌کنی", "می‌کنه", "می‌کنیم", "می‌کنین", "می‌کنن",
        "نمی‌کنم", "نمی‌کنی", "نمی‌کنه", "نمی‌کنیم", "نمی‌کنین", "نمی‌کنن",
        "می‌خوام", "می‌خوای", "می‌خواد", "می‌خوایم", "می‌خواین", "می‌خوان",
        "نمی‌خوام", "نمی‌خوای", "نمی‌خواد", "نمی‌خوایم", "نمی‌خواین", "نمی‌خوان",
        "می‌شه", "نمی‌شه", "میشه", "نمیشه", "بشه", "نشه",
        "می‌تونم", "می‌تونی", "می‌تونه", "می‌تونیم", "می‌تونین", "می‌تونن",
        "نمی‌تونم", "نمی‌تونی", "نمی‌تونه", "نمی‌تونیم", "نمی‌تونین", "نمی‌تونن",
        "تونستم", "تونستی", "تونست", "تونستیم", "تونستین", "تونستن",
        "نتونستم", "نتونستی", "نتونست", "نتونستیم", "نتونستین", "نتونستن",
        "میام", "میای", "میاد", "میایم", "میاین", "میان",
        "نمیام", "نمیای", "نمیاد", "نمیایم", "نمیاین", "نمیان",
        "میرم", "میری", "میره", "میریم", "میرین", "میرن",
        "نمیرم", "نمیری", "نمیره", "نمیریم", "نمی‌رین", "نمی‌رن",
        "میگم", "میگی", "میگه", "میگیم", "میگین", "میگن",
        "نمیگم", "نمیگی", "نمیگه", "نمیگیم", "نمیگین", "نمیگن",
        "میدونم", "میدونی", "میدونه", "میدونیم", "میدونین", "میدونن",
        "نمیدونم", "نمیدونی", "نمیدونه", "نمیدونیم", "نمیدونین", "نمیدونن",
        "اینجوری", "اونجوری", "همینجوری", "همونجوری", "مرسی",
        // v0.9.36: the 0.9.35 device log at correction=low
        // showed healthy colloquial words eaten by the typo
        // pass — پولی→ولی twice, بمون→بدون. Neither word
        // is in the Lilak list, and both sit one edit from a
        // COMMON anchor ولی/بدون, so the anchor allowance
        // replaced them. These paradigms are protected at
        // every level and known to the EngineCombine vote;
        // uniqueCandidate also gained LOW short-token guards
        // so the next unlisted colloquial word is safe too.
        "پولی", "پولیه",
        "بمون", "بمونم", "بمونی", "بمونه", "بمونیم", "بمونین", "بمونن",
        "موندم", "موندی", "موند", "موندیم", "موندین", "موندن",
        "می‌مونم", "می‌مونی", "می‌مونه", "می‌مونیم", "می‌مونین", "می‌مونن",
        "نمی‌مونم", "نمی‌مونی", "نمی‌مونه", "نمی‌مونیم", "نمی‌مونین", "نمی‌مونن",
        "بشین", "بشینم", "بشینی", "بشینه", "بشینیم", "بشینین", "بشینن",
        "نشین", "نشینم", "نشینی", "نشینه", "نشینیم", "نشینین", "نشینن",
        "پاشو", "پاشم", "پاشی", "پاشه", "پاشیم", "پاشین", "پاشن",
        "وایسا", "وایسم", "وایسی", "وایسه", "وایسیم", "وایسین", "وایسن",
        "نرو", "نرین", "نیا", "نیاین", "نیام", "نیای", "نیاد",
        "نیایم", "نیان", "نگو", "نگین", "نخور", "نخورین",
        "نزن", "نزنین", "نگیر", "نگیرین", "نده", "ندین",
        "نبین", "نبینین", "خیلیا", "بعضیا"
    )
    private val PROTECTED_KEYS: Set<String> = PROTECTED_FORMS.map { keyOf(it) }.toSet()

    // v0.9.17: inflectional final letters. A candidate that
    // differs from the token ONLY in the final letter, where
    // both finals are inflectional endings (م/ی/د/ن/ه), is a
    // verb-form variant, not a typo — never applied. (ایرانسر→
    // ایرانسل stays allowed: ر/ل are not inflectional finals.)
    private val INFLECTION_FINALS = setOf('م', 'ی', 'د', 'ن', 'ه')

    private fun differsOnlyInInflectionFinal(a: String, b: String): Boolean {
        if (a.length != b.length || a.length < 4) return false
        if (a.last() !in INFLECTION_FINALS || b.last() !in INFLECTION_FINALS) return false
        return a.dropLast(1) == b.dropLast(1)
    }

    // v0.9.15: built-in proper nouns / domain vocabulary —
    // telecom brands, ISPs, tech and local names the Lilak
    // wordlist does not carry (رایتل، آسیاتک، تانوما…). Merged
    // into the loaded set and every index, so these words are
    // protected from bogus "fixes" AND serve as anchors when
    // the ASR mis-hears them (ایرانسر→ایرانسل is additionally
    // pinned in PersianTextCleaner's TOKEN_FIXES).
    private val PROPER_NOUNS = setOf(
        "ایرانسل", "رایتل", "شاتل", "آسیاتک", "مخابرات", "تانوما",
        "ارومیه", "مبین‌نت", "های‌وب", "فن‌آوا",
        "اسنپ", "میاره", "تپسی", "دیجی‌کالا",
        "وای‌فای", "بلوتوث", "اندروید", "آیفون", "سامسونگ", "شیائومی",
        "هواوی", "نوکیا", "گوگل", "واتساپ", "یوتیوب", "جیمیل",
        "فایوجی", "فورجی", "هات‌اسپات", "سیم‌کارت",
        "همتاز", "نینو", "آذربایجان",
        // v0.9.18: the flagship tech loanword of the 0.9.17
        // log — protected here AND in TECH_TERMS below.
        "کلودفلر"
    )
    private val PROPER_KEYS: Set<String> = PROPER_NOUNS.map { keyOf(it) }.toSet()

    // v0.9.18: protected tech vocabulary. These tokens are
    // gated out of EVERY general pass by [isProtected] (the
    // confusion pass and the typo pass share that gate),
    // including tokens that merely carry one of them as a
    // ZWNJ component (بی‌پنل is protected via پنل).
    private val TECH_TERMS = setOf(
        "کلودفلر", "وی‌پی‌ان", "پروتکل", "دیزاین", "پنل",
        "بی‌پی‌بی", "ورکر", "تونل", "سرور",
        "بی‌بی‌پی", "کانفیگ", "مشتری", "دامنه", "کیبورد",
        "سرورها", "سرور‌های", "دامنه‌ها", "دامنه‌های",
        "مشتری‌ها", "مشتری‌های", "کیبوردها", "کیبوردهای",
        "کانفیگ‌ها", "کانفیگ‌های", "پروتکل‌ها", "پروتکل‌های",
        "بی‌بی‌پی‌ها", "پنل‌ها", "تونل‌ها", "ورکرها"
    )
    private val TECH_KEYS: Set<String> = TECH_TERMS.map { keyOf(it) }.toSet()

    // v0.9.18: canonical ZWNJ forms the hunspell list lacks —
    // the infinitive+ها plurals of the most frequent verbs.
    // Merged into the loaded set like PROPER_NOUNS: the
    // ZWNJ form itself is protected, and the ZWNJ-less ASR
    // spelling (کردنها) form-fixes to it instead of being
    // shrunk to کردها by the typo pass.
    private val EXTRA_FORMS = setOf(
        "کردن‌ها", "شدن‌ها", "گفتن‌ها", "رفتن‌ها", "بودن‌ها", "داشتن‌ها",
        // v0.9.20: common noun+ها plurals the hunspell list
        // lacks — بچه‌ها was being "corrected" to بچه‌زا by the
        // typo pass, found by the v0.9.19 behavioral tests.
        // Same mechanism: the ZWNJ form is valid, and the
        // ZWNJ-less ASR spelling بچهها form-fixes to it.
        // کتاب‌ها is already in the hunspell list.
        "بچه‌ها", "بچه‌های", "دختر‌ها", "پسر‌ها", "زن‌ها", "مرد‌ها",
        "دوست‌ها", "همسایه‌ها", "شب‌ها", "سال‌ها", "ماه‌ها", "آدم‌ها",
        "مردم‌ها", "خانه‌ها", "مدرسه‌ها", "خیابان‌ها", "ماشین‌ها",
        "گوشی‌ها", "برنامه‌ها", "فیلم‌ها",
        "سرور‌ها", "دامنه‌ها", "مشتری‌ها", "کیبورد‌ها",
        "کانفیگ‌ها", "پروتکل‌ها"
    )

    // v0.9.15: Persian phonetic confusion groups folded to a
    // single representative — the letter pairs ASR engines
    // (and fast typists) most often swap.
    private val CONF_REP: Map<Char, Char> = HashMap<Char, Char>().apply {
        for (c in "لر") put(c, 'ل')
        for (c in "سصث") put(c, 'س')
        for (c in "تط") put(c, 'ت')
        for (c in "زذضظ") put(c, 'ز')
        for (c in "هح") put(c, 'ه')
        for (c in "قغ") put(c, 'ق')
        for (c in "کگ") put(c, 'ک')
    }

    // v0.9.22: frequent-word ranking for the suggestion strip.
    // The Lilak asset carries no frequency data, so completions
    // rank by: this list first, then inflectional-suffix forms
    // (کتاب‌ها/کتابی), then shorter length.
    private val COMMON_WORDS = listOf(
        "من", "تو", "او", "ما", "شما", "آنها", "این", "آن", "که", "را",
        "به", "از", "در", "با", "برای", "است", "هست", "بود", "شد", "می‌شود",
        "نمی‌شود", "می‌کنم", "می‌کنی", "می‌کند", "کردم", "کرد", "گفت", "گفتم",
        "سلام", "خوب", "بد", "بزرگ", "کوچک", "جدید", "امروز", "فردا", "دیروز",
        "حالا", "بعد", "قبل", "هم", "همه", "خیلی", "کم", "زیاد", "دیگر",
        "کتاب", "خانه", "مدرسه", "کار", "روز", "شب", "سال", "ماه", "وقت",
        "دوست", "مادر", "پدر", "بچه", "آدم", "مردم", "شهر", "ایران", "زندگی",
        "می‌خواهم", "می‌خواهی", "می‌خواهد", "نمی‌خواهم", "می‌توانم", "باید",
        "شاید", "اگر", "چون", "اما", "ولی", "یا", "تا", "روی", "زیر",
        "پیش", "پس", "بین", "بدون", "درباره", "مثل", "هر", "هیچ", "کدام"
    )
    private val COMMON_RANK: Map<String, Int> =
        COMMON_WORDS.withIndex().associate { (i, w) -> w to i }

    // v0.9.22: small built-in English completion list for the EN
    // layout's strip (no English autocorrect — completions only,
    // so nothing Latin is ever mangled).
    private val COMMON_EN = listOf(
        "the", "be", "to", "of", "and", "a", "in", "that", "it", "was",
        "for", "on", "are", "with", "as", "his", "they", "at", "this",
        "have", "from", "one", "had", "by", "but", "not", "what", "all",
        "were", "when", "your", "can", "said", "there", "use", "each",
        "which", "she", "how", "their", "will", "other", "about", "out",
        "many", "then", "them", "these", "two", "more", "write", "like",
        "see", "him", "has", "look", "day", "could", "come", "did",
        "hello", "thanks", "please", "yes", "okay", "good", "morning",
        "today", "tomorrow", "time", "people", "way", "man", "thing",
        "woman", "life", "child", "world", "school", "state", "family",
        "student", "group", "country", "problem", "hand", "part",
        "place", "case", "week", "company", "system", "program",
        "question", "work", "night", "point", "home", "water", "room",
        "mother", "area", "money", "story", "fact", "month", "right",
        "study", "book", "eye", "job", "word", "business", "issue",
        "side", "kind", "head", "house", "service", "friend", "father",
        "power", "hour", "game", "line", "end", "member", "law", "car",
        "city", "name", "team", "minute", "idea", "body", "back",
        "parent", "face", "level", "office", "door", "health", "person"
    )

    @Volatile private var entries: Set<String>? = null
    // v0.9.22: entries sorted by normalized key, for binary-search
    // prefix completion in the suggestion strip (per-keystroke,
    // must stay sub-millisecond on the UI thread).
    @Volatile private var sortedKeys: Array<String>? = null
    @Volatile private var sortedWords: Array<String>? = null
    @Volatile private var byKey: Map<String, List<String>>? = null
    @Volatile private var byLength: Map<Int, List<String>>? = null
    @Volatile private var byConfKey: Map<String, List<String>>? = null
    @Volatile private var loadLatch: CountDownLatch? = null
    @Volatile private var loading = false

    @Volatile var entryCount: Int = 0
        private set

    val isLoaded: Boolean get() = entries != null

    private val loader = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SedaType-Lexicon")
    }

    /** Kick off the background load (idempotent, never throws). */
    fun preload(context: Context) {
        if (entries != null || loading) return
        loading = true
        val latch = CountDownLatch(1)
        loadLatch = latch
        val app = context.applicationContext
        val submitted = runCatching {
            loader.execute {
                try {
                    val set = HashSet<String>(110_000)
                    app.assets.open(ASSET).use { raw ->
                        BufferedReader(
                            InputStreamReader(GZIPInputStream(raw), Charsets.UTF_8)
                        ).use { br ->
                            br.forEachLine { line ->
                                val w = line.trim()
                                if (w.isNotEmpty()) set.add(w)
                            }
                        }
                    }
                    // v0.9.15: merge the built-in proper nouns
                    // into the set BEFORE indexing, so every
                    // index (key / length / confusion) sees them.
                    // v0.9.18: the canonical ZWNJ forms too.
                    set.addAll(PROPER_NOUNS)
                    set.addAll(EXTRA_FORMS)
                    val keyMap = HashMap<String, MutableList<String>>(110_000)
                    val lenMap = HashMap<Int, MutableList<String>>()
                    // Confusion index: count first, then keep
                    // only small buckets (≤ 4 entries) — larger
                    // buckets can never yield a confident fix
                    // and would just cost memory.
                    val confCounts = HashMap<String, Int>(110_000)
                    for (w in set) {
                        val ck = confKeyOf(keyOf(w))
                        confCounts[ck] = (confCounts[ck] ?: 0) + 1
                    }
                    val confMap = HashMap<String, MutableList<String>>()
                    for (w in set) {
                        keyMap.getOrPut(keyOf(w)) { ArrayList(1) }.add(w)
                        lenMap.getOrPut(w.length) { ArrayList() }.add(w)
                        val ck = confKeyOf(keyOf(w))
                        if ((confCounts[ck] ?: 0) <= 4) {
                            confMap.getOrPut(ck) { ArrayList(1) }.add(w)
                        }
                    }
                    byKey = keyMap
                    byLength = lenMap
                    byConfKey = confMap
                    // v0.9.22: prefix-completion index.
                    val pairs = set.map { keyOf(it) to it }
                        .sortedBy { it.first }
                    sortedKeys = pairs.map { it.first }.toTypedArray()
                    sortedWords = pairs.map { it.second }.toTypedArray()
                    entries = set
                    entryCount = set.size
                    ErrLog.log(app, "lexicon", "lexicon loaded: entries=${set.size}")
                } catch (e: Exception) {
                    ErrLog.log(app, "lexicon", "lexicon load failed: ${e.message}")
                } finally {
                    loading = false
                    latch.countDown()
                }
            }
        }.isSuccess
        if (!submitted) {
            loading = false
            latch.countDown()
        }
    }

    /**
     * v0.9.19: kick the lexicon load off and wait for it —
     * bounded, exactly like [correct] does internally — so
     * pipeline stages that run BEFORE [correct] (the neural
     * ZWNJ pass's protection spans) can consult the lexicon.
     * Safe on ASR worker threads; never call from the UI thread.
     */
    fun ensureLoaded(context: Context) {
        if (entries != null) return
        preload(context)
        val latch = loadLatch ?: return
        try {
            latch.await(LOAD_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * v0.9.19: protection query for the neural passes — true
     * when [w] must keep its exact written form: the corrector's
     * own protected sets (loanwords, colloquial paradigms, tech
     * terms), any canonical lexicon entry, a built-in proper
     * noun (by normalized key), or a learned personal form that
     * has reached the apply threshold.
     */
    fun isProtectedToken(context: Context, w: String): Boolean {
        if (w.isEmpty()) return false
        if (isProtected(w)) return true
        val set = entries
        if (set != null && w in set) return true
        if (set != null && isPluralGuarded(w, set)) return true
        if (keyOf(w) in PROPER_KEYS) return true
        return try {
            PersonalDictionary.allPairs(context).any {
                it.right == w && it.count >= PersonalDictionary.APPLY_MIN_COUNT
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * v0.9.19: true when [correctLoaded] has a whole-token
     * resolution for [w] — a learned personal pair, membership /
     * protection, a canonical form sharing its key, a unique
     * confusion or typo candidate, or a stem+suffix split. The
     * neural ZWNJ pass pins such tokens' separators: splitting
     * one would destroy the very resolution the lexicon is about
     * to apply (آسیاتگ must reach the confusion pass whole).
     * Tokens with NO resolution are exactly the residue the
     * neural pass exists for (ASR-merged word pairs and other
     * out-of-lexicon spacings).
     */
    fun isLexiconResolved(context: Context, w: String): Boolean {
        val set = entries ?: return false
        if (w.length !in 3..MAX_TOKEN_LEN) return false
        if (PersonalDictionary.replacementFor(context, w) != null) return true
        if (set.contains(w) || isProtected(w)) return true
        if (isPluralGuarded(w, set)) return true
        val key = keyOf(w)
        if (!byKey?.get(key).isNullOrEmpty()) return true
        val tokenZwnj = w.contains('‌')
        val confMap = byConfKey
        if (w.length >= 5 && confMap != null &&
            confusionCandidate(w, key, confMap, tokenZwnj) != null
        ) return true
        val lenMap = byLength
        if (lenMap != null &&
            uniqueCandidate(w, key, set, lenMap, tokenZwnj) != null
        ) return true
        val split = suffixSplit(w)
        if (split != null &&
            (set.contains(split.first) || split.first.length >= 3 ||
                isProtected(split.first))
        ) return true
        return false
    }

    /**
     * v0.9.22 suggestion-strip candidates for the word being
     * typed (manual typing, UI thread — cheap paths only, never
     * the typo scan): learned PERSONAL forms first (the user's
     * own vocabulary outranks the general lexicon), then a
     * confident correction when one exists (form fix / confusion
     * candidate — ایرانسر→ایرانسل), then prefix completions
     * ranked common-first. The typed word itself is never
     * returned (the strip shows it verbatim in its own slot).
     */
    fun suggest(context: Context, word: String, limit: Int = 2): List<String> {
        val core = word.trimEnd('‌', 'ـ')
        if (core.length < 2 || core.length > MAX_TOKEN_LEN) return emptyList()
        if (core.any { it.isDigit() }) return emptyList()
        val out = ArrayList<String>(limit + 1)
        fun add(w: String?) {
            if (w != null && w != core && w !in out && out.size < limit) out.add(w)
        }
        // Personal first: exact learned replacement, then learned
        // forms the typed prefix is heading toward.
        try {
            add(PersonalDictionary.replacementFor(context, core))
            val pk = keyOf(core)
            for (pair in PersonalDictionary.allPairs(context)) {
                if (out.size >= limit) break
                if (keyOf(pair.right).startsWith(pk) &&
                    keyOf(pair.right) != pk
                ) {
                    add(pair.right)
                }
            }
        } catch (_: Throwable) {
        }
        val set = entries ?: return out
        val key = keyOf(core)
        // Confident correction (cheap paths only): canonical form
        // sharing the key, else the unique confusion candidate.
        // Protected tokens and lexicon words get completions only.
        if (!set.contains(core) && !isProtected(core) &&
            !isPluralGuarded(core, set)
        ) {
            val tokenZwnj = core.contains('‌')
            val wholeForm = byKey?.get(key)
                ?.filter { !tokenZwnj || it.contains('‌') }
                ?.maxByOrNull { it.length }
                ?.takeIf { it != core }
            add(wholeForm)
            if (wholeForm == null && core.length >= 5) {
                byConfKey?.let { add(confusionCandidate(core, key, it, tokenZwnj)) }
            }
        }
        // Prefix completions via the sorted index.
        if (out.size < limit) {
            for (w in completions(key, limit - out.size + 2)) add(w)
        }
        return out
    }

    /** Ranked prefix completions for a normalized [prefixKey]. */
    private fun completions(prefixKey: String, want: Int): List<String> {
        val keys = sortedKeys ?: return emptyList()
        val words = sortedWords ?: return emptyList()
        if (prefixKey.length < 2) return emptyList()
        var lo = 0
        var hi = keys.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (keys[mid] < prefixKey) lo = mid + 1 else hi = mid
        }
        val found = ArrayList<String>()
        var i = lo
        // Bounded scan: a 2-letter prefix can match thousands.
        while (i < keys.size && found.size < 400 &&
            keys[i].startsWith(prefixKey)
        ) {
            if (keys[i].length > prefixKey.length) found.add(words[i])
            i++
        }
        if (found.isEmpty()) return emptyList()
        fun score(w: String): Int {
            COMMON_RANK[w]?.let { return it }
            val rest = keyOf(w).removePrefix(prefixKey)
            val suffixBonus = when (rest) {
                "ها", "های", "هایی", "ی" -> 0
                "ام", "ات", "اش", "مان", "تان", "شان" -> 8
                "م", "ت", "ش" -> 16
                else -> 40
            }
            return 1000 + suffixBonus + w.length * 4
        }
        return found.sortedBy { score(it) }.take(want)
    }

    /** v0.9.22: English completions for the EN strip (list-only). */
    fun suggestEnglish(word: String, limit: Int = 2): List<String> {
        val w = word.lowercase()
        if (w.length < 2 || !w.all { it in 'a'..'z' }) return emptyList()
        return COMMON_EN.filter { it.length > w.length && it.startsWith(w) }
            .take(limit)
    }

    /** Normalized lookup key: ZWNJ removed, Arabic letter variants folded. */
    fun keyOf(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            when (c) {
                '‌' -> Unit // ZWNJ
                'ي' -> sb.append('ی')
                'ك' -> sb.append('ک')
                'ة' -> sb.append('ه')
                'ؤ' -> sb.append('و')
                'أ', 'إ', 'ٱ' -> sb.append('ا')
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /**
     * v0.9.15: confusion-normalized key — every member of a
     * phonetic confusion group (ل/ر، س/ص/ث، ت/ط، ز/ذ/ض/ظ، ه/ح،
     * ق/غ، ک/گ) is folded to the group's representative, so
     * mis-hearings that differ only by such letters share a key.
     * Length-preserving; apply to [keyOf] output.
     */
    private fun confKeyOf(key: String): String {
        val sb = StringBuilder(key.length)
        for (c in key) sb.append(CONF_REP[c] ?: c)
        return sb.toString()
    }

    private fun isWordChar(c: Char): Boolean =
        c in 'ء'..'٭' || c in 'ـ'..'ۿ' || c == '‌'

    /**
     * Correct [text] in place-value fashion and return the result
     * (or [text] itself when nothing confidently changes). Never
     * throws; if the lexicon is not loaded yet the load is kicked
     * off and awaited (bounded, see [LOAD_WAIT_MS]); only when
     * the load fails or times out does the text pass unchanged.
     */
    fun correct(
        context: Context,
        text: String,
        level: CorrectionLevel = CorrectionLevel.HIGH
    ): String {
        // v0.9.31: OFF means NO speech-correction path touches
        // the text — not even personal pairs. Callers gate
        // earlier too; this is the belt-and-braces guarantee.
        if (level == CorrectionLevel.OFF) return text
        var set = entries
        if (set == null) {
            // v0.9.15: kick the load off and WAIT — bounded —
            // for it, instead of passing the text through
            // uncorrected. Finals are delivered on ASR worker
            // threads, so a short wait is safe; it closes the
            // fresh-process race that left the first dictated
            // sentences (and their ایرانسر) uncorrected.
            preload(context)
            val latch = loadLatch
            if (latch != null) {
                try {
                    latch.await(LOAD_WAIT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            set = entries
            if (set == null) {
                // Lexicon unavailable (load failed / timed out):
                // learned personal pairs still apply — they
                // need no lexicon (v0.9.16).
                return personalOnlyPass(context, text)
            }
        }
        if (text.isBlank()) return text
        return try {
            correctLoaded(context, text, set, level)
        } catch (_: Throwable) {
            text
        }
    }

    /**
     * v0.9.16: apply ONLY the learned personal pairs — used
     * when the lexicon itself is unavailable, so the user's
     * own corrections never silently stop working.
     */
    private fun personalOnlyPass(context: Context, text: String): String {
        if (text.isBlank()) return text
        val out = StringBuilder(text.length + 8)
        var applied = 0
        var i = 0
        var copied = 0
        while (i < text.length) {
            if (!isWordChar(text[i])) {
                i++
                continue
            }
            var j = i + 1
            while (j < text.length && isWordChar(text[j])) j++
            val token = text.substring(i, j)
            val core = token.trimEnd('‌', 'ـ')
            var replacement: String? = null
            if (core.length in 3..MAX_TOKEN_LEN) {
                val personal = PersonalDictionary.replacementFor(context, core)
                if (personal != null && personal != core) {
                    replacement = personal
                    applied++
                }
            }
            out.append(text, copied, i)
            out.append(replacement ?: token)
            copied = j
            i = j
        }
        out.append(text, copied, text.length)
        if (applied > 0) {
            ErrLog.log(context, "personal", "personal-only pass: applied=$applied")
            return out.toString()
        }
        return text
    }

    private fun correctLoaded(
        context: Context,
        text: String,
        set: Set<String>,
        level: CorrectionLevel
    ): String {
        val keyMap = byKey ?: return text
        val lenMap = byLength ?: return text
        val confMap = byConfKey ?: return text
        val deadline = System.nanoTime() + TIME_BUDGET_MS * 1_000_000L
        val out = StringBuilder(text.length + 8)
        var checked = 0
        var fixed = 0
        var formFix = 0
        var confFix = 0
        var personalFix = 0
        val examples = ArrayList<String>(5)
        var i = 0
        var copied = 0
        while (i < text.length) {
            if (!isWordChar(text[i])) {
                i++
                continue
            }
            var j = i + 1
            while (j < text.length && isWordChar(text[j])) j++
            val token = text.substring(i, j)
            var replacement: String? = null
            // Trailing ZWNJ / tatweel are separators, not word chars
            // for lookup purposes.
            val core = token.trimEnd('‌', 'ـ')
            if (checked < MAX_TOKENS && core.length in 3..MAX_TOKEN_LEN &&
                System.nanoTime() < deadline
            ) {
                checked++
                // v0.9.16: learned PERSONAL pairs first —
                // the user's own repeated correction beats
                // every general pass below.
                val personal = PersonalDictionary.replacementFor(context, core)
                if (personal != null && personal != core) {
                    replacement = personal
                    personalFix++
                } else if (!set.contains(core) && !isProtected(core)) {
                    val key = keyOf(core)
                    val canonicals = keyMap[key]
                    // v0.9.17: a ZWNJ-bearing token may only be
                    // form-fixed to a ZWNJ-bearing canonical —
                    // stripping the ZWNJ (سایت‌ها→سایتهای) is
                    // forbidden in every pass below.
                    val tokenZwnj = core.contains('‌')
                    // A whole-token FORM fix (a canonical entry
                    // sharing the token's normalized key — the
                    // same word, respelled) is always safe, even
                    // for suffixed tokens: میروم→می‌روم.
                    val wholeForm = if (!canonicals.isNullOrEmpty()) {
                        canonicals
                            .filter { !tokenZwnj || it.contains('‌') }
                            .maxByOrNull { it.length }
                            ?.takeIf { it != core }
                    } else {
                        null
                    }
                    if (wholeForm != null) {
                        replacement = wholeForm
                        formFix++
                    } else {
                        // v0.9.15: CONFUSION pass — entries
                        // sharing the token's confusion-folded
                        // key, ranked by differing positions;
                        // a unique minimum (≤ 2) wins. This is
                        // the شنیداری-error pass (آسیاتگ→آسیاتک);
                        // it runs BEFORE the suffix/typo logic
                        // because ASR letter swaps are the most
                        // common dictation error class.
                        // v0.9.25 plural guard: a …ها/…های
                        // token with a valid stem is a real
                        // plural — form fix above may respell
                        // it, but no confusion/typo replacement
                        // may touch it (مشتری‌ها، سرورهای).
                        val pluralGuarded = isPluralGuarded(core, set)
                        val conf = if (core.length >= 5 && !pluralGuarded) {
                            confusionCandidate(core, key, confMap, tokenZwnj, level)
                        } else {
                            null
                        }
                        if (conf != null) {
                            replacement = conf
                            confFix++
                        } else {
                        // v0.9.14 (FIX B): tokens carrying a
                        // Persian possessive/enclitic suffix
                        // (ـم ـت ـش ـمان ـتان ـشان) get NO typo
                        // correction — that is what turned
                        // کیبردم into می‌بردم and آفلاینش into
                        // آفلاین in the 0.9.13 log. When the stem
                        // is a known word, a loanword, or ≥ 3
                        // chars, the token counts as stem+suffix
                        // and only a stem FORM fix (same word,
                        // canonical spelling) may be re-attached;
                        // a stem typo fix is never re-attached
                        // (میدونم must not become می‌دونمم).
                        val split = suffixSplit(core)
                        if (split != null &&
                            (set.contains(split.first) ||
                                split.first.length >= 3 ||
                                isProtected(split.first))
                        ) {
                            if (!isProtected(split.first) &&
                                !set.contains(split.first)
                            ) {
                                val stemZwnj = split.first.contains('‌')
                                val stemCanon = keyMap[keyOf(split.first)]
                                    ?.filter { !stemZwnj || it.contains('‌') }
                                    ?.maxByOrNull { it.length }
                                if (stemCanon != null &&
                                    stemCanon != split.first
                                ) {
                                    replacement = stemCanon + split.second
                                    formFix++
                                }
                            }
                        } else if (!pluralGuarded) {
                            val cand = uniqueCandidate(core, key, set, lenMap, tokenZwnj, level)
                            if (cand != null) {
                                replacement = cand
                                fixed++
                            }
                        }
                        } // end conf-else (v0.9.15)
                    }
                    if (replacement != null && examples.size < 5) {
                        examples.add("$core→$replacement")
                    }
                }
            }
            out.append(text, copied, i)
            out.append(replacement ?: token)
            copied = j
            i = j
        }
        out.append(text, copied, text.length)
        if (fixed > 0 || formFix > 0 || confFix > 0 || personalFix > 0) {
            ErrLog.log(
                context, "lexicon",
                "lexicon: level=${level.id} checked=$checked fixed=$fixed formFix=$formFix confFix=$confFix personalFix=$personalFix " +
                    examples.joinToString(" ")
            )
            return out.toString()
        }
        return text
    }

    /**
     * v0.9.14 (FIX B): split a token into (stem, tail) at a
     * Persian possessive/enclitic suffix (شان، مان، تان، ش، ت،
     * م — longest first). The tail keeps any ZWNJ that preceded
     * the suffix, so a stem fix can be re-attached verbatim.
     * Null when no suffix leaves a stem of ≥ 2 chars.
     */
    private fun suffixSplit(core: String): Pair<String, String>? {
        for (suffix in SUFFIXES) {
            if (core.length > suffix.length + 1 && core.endsWith(suffix)) {
                val rawStem = core.dropLast(suffix.length)
                val stem = rawStem.trimEnd('‌', 'ـ')
                if (stem.length >= 2) {
                    return stem to core.substring(stem.length)
                }
            }
        }
        return null
    }

    private fun isLoanword(w: String): Boolean = keyOf(w) in LOANWORD_KEYS

    /**
     * v0.9.17: loanwords + protected colloquial forms.
     * v0.9.18: + tech terms — by whole-token key AND by any
     * ZWNJ component (بی‌پنل is protected via its پنل part).
     */
    private fun isProtected(w: String): Boolean {
        if (isLoanword(w) || keyOf(w) in PROTECTED_KEYS) return true
        if (keyOf(w) in TECH_KEYS) return true
        if (w.contains('‌')) {
            for (part in w.split('‌')) {
                if (part.isNotEmpty() && keyOf(part) in TECH_KEYS) return true
            }
        }
        return false
    }

    /**
     * v0.9.25 plural guard. Splits a token ending in
     * ها/های/هایی (ZWNJ before the suffix optional) into its
     * stem; the token is guarded when the stem is a known
     * word / protected form, or simply ≥4 chars — plurals are
     * productive in Persian, so a long stem + ها is a real
     * plural even when the stem itself is an ASR garble
     * (کیبردها must not become کردها). Short stems stay
     * unguarded so نهایی/تنهایی-class words keep normal
     * correction. Guarded tokens still get whole-token FORM
     * fixes (کتابها→کتاب‌ها); only replacement passes stop.
     */
    private fun isPluralGuarded(core: String, set: Set<String>): Boolean {
        for (suffix in PLURAL_SUFFIXES) {
            if (core.length > suffix.length && core.endsWith(suffix)) {
                val stem = core.dropLast(suffix.length).trimEnd('‌', 'ـ')
                val stemKey = keyOf(stem)
                if (stemKey.length < 3) continue
                if (stemKey.length >= 4) return true
                if (set.contains(stem) || isProtected(stem) ||
                    stemKey in PROPER_KEYS
                ) return true
            }
        }
        return false
    }

    private val PLURAL_SUFFIXES = listOf("هایی", "های", "ها")

    /**
     * v0.9.25 register guard: a می/نمی-shaped token is a
     * present-tense verb form whose colloquial spelling
     * (می‌کنه، نمی‌خوام) must never be formalized or swapped
     * for a look-alike (نمی‌کنه→نمی‌کنده). Whole-token form
     * fixes (میروم→می‌روم) run before this and stay allowed.
     */
    private fun isColloquialShaped(key: String): Boolean =
        key.length >= 5 && (key.startsWith("می") || key.startsWith("نمی"))

    /**
     * v0.9.25 typo-candidate confidence: the candidate must
     * be a word the user plausibly meant — a common word, a
     * proper noun, a tech term, a canonical extra form — or
     * differ from the token ONLY by phonetic confusion-group
     * substitutions (the ASR error class). Rare look-alikes
     * reached by insertion/deletion/arbitrary substitution
     * (اینوی→مینوی، کانفلی→کانلی، پرتکلای→پرتکلفی) are
     * rejected; long tokens (≥9) keep a distance-1 allowance
     * in [uniqueCandidate].
     */
    private fun isConfidentTypoCandidate(
        key: String,
        wk: String,
        w: String
    ): Boolean {
        if (w in COMMON_RANK || w in PROPER_NOUNS ||
            w in TECH_TERMS || w in EXTRA_FORMS
        ) return true
        // Short tokens are too ambiguous for a phonetic swap
        // toward a non-anchor word (سرطه→سلطه).
        if (key.length < 5 || wk.length != key.length) return false
        var diff = 0
        for (i in key.indices) {
            if (key[i] != wk[i]) {
                diff++
                if ((CONF_REP[key[i]] ?: key[i]) !=
                    (CONF_REP[wk[i]] ?: wk[i])
                ) return false
            }
        }
        return diff in 1..2
    }

    /**
     * v0.9.15: the confusion-pass candidate for a token — among
     * the entries sharing the token's confusion-normalized key
     * (see [confKeyOf]), the one whose normalized key differs
     * from the token's in the FEWEST positions. Returned only
     * when that minimum is unique and ≤ 2 differing positions;
     * null on tie / none. All differences are within confusion
     * groups by construction (the confKeys are equal), and all
     * keys in a bucket share the token's length.
     */
    private fun confusionCandidate(
        core: String,
        key: String,
        confMap: Map<String, List<String>>,
        requireZwnj: Boolean = false,
        level: CorrectionLevel = CorrectionLevel.HIGH
    ): String? {
        // v0.9.25: short tokens are too ambiguous for a
        // phonetic swap (مرسی→ملسی، سرطه→سلطه were both
        // 4 chars); colloquial verb shapes never swap.
        if (key.length < 5 || isColloquialShaped(key)) return null
        val bucket = confMap[confKeyOf(key)] ?: return null
        var best: String? = null
        var bestDiff = Int.MAX_VALUE
        var tie = false
        for (w in bucket) {
            if (w == core) continue
            // v0.9.17: ZWNJ preservation + inflection guard.
            if (requireZwnj && !w.contains('‌')) continue
            val wk = keyOf(w)
            if (wk == key || wk.length != key.length) continue
            if (differsOnlyInInflectionFinal(key, wk)) continue
            var diff = 0
            for (i in key.indices) {
                if (key[i] != wk[i]) diff++
            }
            if (diff == 0) continue
            if (diff < bestDiff) {
                bestDiff = diff
                best = w
                tie = false
            } else if (diff == bestDiff) {
                tie = true
            }
        }
        // v0.9.25 precision-over-coverage: the phonetic pass
        // is nearly OFF. It fires only for a unique single
        // differing position on a LONG token (≥8), or when
        // the candidate is an anchor word the user plausibly
        // meant — a proper noun / tech term / common word
        // (ایرانسر→ایرانسل، آسیاتگ→آسیاتک). Everything else
        // keeps the raw ASR text: a healthy word must never
        // be touched (مرسی→ملسی، طراش→تراش، سرطه→سلطه).
        val anchor = best != null && (best in COMMON_RANK ||
            best in PROPER_NOUNS || best in TECH_TERMS ||
            best in EXTRA_FORMS)
        // v0.9.31 LOW (the default): anchor-only phonetic
        // swaps — a long token no longer earns a swap toward
        // a non-anchor look-alike. HIGH keeps the v0.9.25 rule.
        return if (best != null && !tie && bestDiff == 1 &&
            (anchor || (level == CorrectionLevel.HIGH && key.length >= 8))
        ) best else null
    }

    /**
     * The single lexicon entry at the minimal edit distance from
     * the token's normalized [key], or null on tie / none / out of
     * budget. Distances are computed on normalized keys so ZWNJ and
     * Arabic-variant differences never count as typos.
     */
    private fun uniqueCandidate(
        core: String,
        key: String,
        set: Set<String>,
        lenMap: Map<Int, List<String>>,
        requireZwnj: Boolean = false,
        level: CorrectionLevel = CorrectionLevel.HIGH
    ): String? {
        if (isColloquialShaped(key)) return null
        // v0.9.36 LOW short-token guard: a ≤4-char token is
        // never typo-replaced at LOW. Short healthy colloquial
        // words the Lilak list lacks (پولی، بمون، بشین، خونه،
        // کارو، نیاد) all sit one edit from a COMMON anchor
        // (ولی، بدون، بین، خانه، کار، زیاد), and the anchor
        // allowance below had no token-length condition — so
        // LOW, the precision level, ate them (0.9.35 device
        // log: پولی→ولی twice, بمون→بدون). Form fixes and
        // personal pairs run before this and stay allowed;
        // HIGH keeps the v0.9.25 behaviour.
        if (level == CorrectionLevel.LOW && key.length <= 4) return null
        // v0.9.31 LOW: distance-1 only, ever. HIGH keeps the
        // v0.9.25 distance-2-toward-anchors allowance.
        val maxDist = if (level == CorrectionLevel.LOW || core.length < 7) 1 else 2
        var best = Int.MAX_VALUE
        var bestWord: String? = null
        var tie = false
        for (dl in -maxDist..maxDist) {
            val bucket = lenMap[key.length + dl] ?: continue
            for (w in bucket) {
                // v0.9.17: ZWNJ preservation + inflection guard.
                if (requireZwnj && !w.contains('‌')) continue
                val wk = keyOf(w)
                if (kotlin.math.abs(wk.length - key.length) > maxDist) continue
                if (differsOnlyInInflectionFinal(key, wk)) continue
                // v0.9.18 guard 1: a candidate equal to the
                // token minus a trailing ی/ه is the token's own
                // suffixed form (تغییری→تغییر, تغییراتی→تغییرات,
                // ویندوزه→ویندوز), never a typo fix.
                if (wk.length == key.length - 1 &&
                    key.dropLast(1) == wk &&
                    (key.last() == 'ی' || key.last() == 'ه')
                ) continue
                // v0.9.18 guard 2: plural tokens (…ها / …های)
                // are never SHRUNK by a one-letter deletion —
                // ASR emits them ZWNJ-less (کردنها) and the
                // deletion (کردها) is a mangling, not a fix.
                if ((key.endsWith("ها") || key.endsWith("های")) &&
                    wk.length == key.length - 1
                ) continue
                // v0.9.36 LOW shrink guard: at LOW a short/medium
                // token (≤6) is never shrunk to a shorter
                // candidate — that is exactly how healthy
                // colloquial forms were eaten (پولی→ولی،
                // خیلیا→خیلی). A long token may still shrink
                // toward an anchor (ایرانسلل→ایرانسل); HIGH is
                // unchanged.
                if (level == CorrectionLevel.LOW &&
                    key.length <= 6 && wk.length < key.length
                ) continue
                val d = editDistance(key, wk, maxDist)
                // v0.9.25: distance-2 fixes only toward anchor
                // words; distance-1 needs the confidence rule
                // above (or a ≥9-char token).
                val anchor = w in COMMON_RANK || w in PROPER_NOUNS ||
                    w in TECH_TERMS || w in EXTRA_FORMS
                // v0.9.31 LOW: non-anchor distance-1 needs the
                // phonetic-confidence rule on a ≥6-char token;
                // the ≥9-char blanket allowance is HIGH-only.
                val confident = isConfidentTypoCandidate(key, wk, w) &&
                    (level == CorrectionLevel.HIGH || key.length >= 6)
                if (d in 1..maxDist &&
                    (anchor || (d == 1 &&
                        (confident ||
                            (level == CorrectionLevel.HIGH && key.length >= 9))))
                ) {
                    if (d < best) {
                        best = d
                        bestWord = w
                        tie = false
                    } else if (d == best) {
                        tie = true
                    }
                }
            }
        }
        return if (bestWord != null && !tie) bestWord else null
    }

    /** Banded Levenshtein with early exit above [maxDist]. */
    private fun editDistance(a: String, b: String, maxDist: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > maxDist) return maxDist + 1
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            var rowMin = cur[0]
            val lo = maxOf(1, i - maxDist)
            val hi = minOf(b.length, i + maxDist)
            for (j in 1..b.length) {
                if (j < lo || j > hi) {
                    cur[j] = maxDist + 1
                    continue
                }
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(
                    prev[j] + 1,
                    cur[j - 1] + 1,
                    prev[j - 1] + cost
                )
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > maxDist) return maxDist + 1
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }
}
