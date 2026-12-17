// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.speech

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The light deterministic normalizer (step 2): definite ZWNJ rules and
 * basic punctuation only — no lexicon guessing, no dictionary fixes.
 */
class PersianTextCleanerTest {

    private val zwnj = '‌'

    @Test
    fun definiteZwnjJoins() {
        assertEquals("می${zwnj}روم", PersianTextCleaner.clean("می روم"))
        assertEquals("نمی${zwnj}دانم", PersianTextCleaner.clean("نمی دانم"))
        assertEquals("کتاب${zwnj}ها", PersianTextCleaner.clean("کتاب ها"))
        assertEquals("بزرگ${zwnj}تر", PersianTextCleaner.clean("بزرگ تر"))
    }

    @Test
    fun arabicLookalikesNormalized() {
        assertEquals("سلام دنیا", PersianTextCleaner.clean("سلام دنيا"))
    }

    @Test
    fun punctuationSpacingAndSegmentEnd() {
        assertEquals("سلام، دنیا.", PersianTextCleaner.clean("سلام ، دنیا ."))
        assertEquals("آیا می${zwnj}آیی؟", PersianTextCleaner.clean("آیا می آیی."))
    }

    @Test
    fun noDictionaryGuessing() {
        // Removed in step 2: exact-token correction dictionary. The
        // engine text stands unless a definite rule applies.
        assertEquals("جیبور", PersianTextCleaner.clean("جیبور"))
        assertEquals("ایرانسر", PersianTextCleaner.clean("ایرانسر"))
    }

    @Test
    fun branch3ZwnjPrefixesAndPluralSuffixes() {
        assertEquals("نمی${zwnj}روم خانه${zwnj}ها",
            PersianTextCleaner.clean("نمی روم خانه ها"))
        assertEquals("کتاب${zwnj}های من",
            PersianTextCleaner.clean("کتاب های من"))
    }

    @Test
    fun branch3SpokenPunctuationAtEndAndMarked() {
        // Command at the very end of the final converts.
        assertEquals("تمام شد.",
            PersianTextCleaner.clean("تمام شد نقطه"))
        assertEquals("حالت چطوره؟",
            PersianTextCleaner.clean("حالت چطوره علامت سؤال"))
        assertEquals("چه خبره!",
            PersianTextCleaner.clean("چه خبره علامت تعجب"))
        assertEquals("سلام،",
            PersianTextCleaner.clean("سلام ویرگول"))
        // Command carrying its own mark mid-final converts too.
        assertEquals("تمام شد. حالا برو",
            PersianTextCleaner.clean("تمام شد نقطه. حالا برو"))
    }

    @Test
    fun branch3SpokenWordsMidSentenceStayOrdinary() {
        // Negative: bare «نقطه»/«ویرگول» mid-sentence is a word.
        assertEquals("این نقطه شروع کار بود",
            PersianTextCleaner.clean("این نقطه شروع کار بود"))
        assertEquals("ویرگول یک نشانه بود",
            PersianTextCleaner.clean("ویرگول یک نشانه بود"))
        assertEquals("علامت سوال روی تابلو بود",
            PersianTextCleaner.clean("علامت سؤال روی تابلو بود"))
    }

    @Test
    fun branch3PersianDigitsAndTechnicalTokensUntouched() {
        assertEquals("ساعت ۵ و ۳۰ دقیقه",
            PersianTextCleaner.clean("ساعت 5 و 30 دقیقه"))
        assertEquals("سال ۱۴۰۵",
            PersianTextCleaner.clean("سال 1405"))
        // Negative: link / version / technical tokens keep Latin digits.
        assertEquals("لینک example.com/a1",
            PersianTextCleaner.clean("لینک example.com/a1"))
        assertEquals("نسخه 0.3.4",
            PersianTextCleaner.clean("نسخه 0.3.4"))
        assertEquals("کد v2",
            PersianTextCleaner.clean("کد v2"))
    }

    @Test
    fun branch3DeviceGluedMiNamiVerbs() {
        // 0.3.5 device test 1 exactly: «نمی روم خانه ها نقطه» was
        // dictated and «نمیرم خانه‌ها نقطه» arrived — glued نمی+رم
        // and the trailing spoken «نقطه» both missed cleanup.
        // Decision: «نمیرم» is نمی+رم (colloquial), so «نمی‌رم».
        assertEquals("نمی${zwnj}رم خانه${zwnj}ها.",
            PersianTextCleaner.clean("نمیرم خانه‌ها نقطه"))
        assertEquals("نمی${zwnj}رم", PersianTextCleaner.clean("نمی رم"))
        assertEquals("نمی${zwnj}روم", PersianTextCleaner.clean("نمیروم"))
        assertEquals("می${zwnj}روم", PersianTextCleaner.clean("میروم"))
        assertEquals("می${zwnj}روم", PersianTextCleaner.clean("می روم"))
        assertEquals("نمی${zwnj}دانم", PersianTextCleaner.clean("نمیدانم"))
        // Negative: ordinary words starting with می/نمی never split.
        assertEquals("میراث", PersianTextCleaner.clean("میراث"))
        assertEquals("نمیکت", PersianTextCleaner.clean("نمیکت"))
        assertEquals("میدان میوه", PersianTextCleaner.clean("میدان میوه"))
    }

    @Test
    fun branch3DeviceQuestionResidueDropped() {
        // 0.3.5 device test 2 exactly: «حالت چطوره علامت سؤال» was
        // dictated and «حالت چطوره؟ سوال» arrived — mark present,
        // command word left behind. One clean «؟», no residue.
        assertEquals("حالت چطوره؟",
            PersianTextCleaner.clean("حالت چطوره؟ سوال"))
        assertEquals("حالت چطوره؟",
            PersianTextCleaner.clean("حالت چطوره ؟ سوال"))
        assertEquals("حالت چطوره؟",
            PersianTextCleaner.clean("حالت چطوره علامت سوال"))
        assertEquals("حالت چطوره؟",
            PersianTextCleaner.clean("حالت چطوره علامت سؤال"))
        assertEquals("حالت چطوره؟",
            PersianTextCleaner.clean("حالت چطوره؟ علامت سوال"))
        assertEquals("تمام شد.",
            PersianTextCleaner.clean("تمام شد. نقطه"))
        // Negative: «سوال» as an ordinary word stays.
        assertEquals("یه سوال دارم",
            PersianTextCleaner.clean("یه سوال دارم"))
        assertEquals("این سوال سخته",
            PersianTextCleaner.clean("این سوال سخته"))
    }

    @Test
    fun branch3Device037MidSentenceResidueAndRepetition() {
        // 0.3.7 device dictation exactly as it arrived.
        assertEquals(
            "خب، الآن دارم با کیبورد جدید صحبت می${zwnj}کنم. چه خبر؟ چیکار می${zwnj}کنی؟",
            PersianTextCleaner.clean(
                "خب، الآن دارم با کیبورد جدید صحبت می‌کنم. نقطه چه خبر؟ چیکار می‌کنی؟ علامت سوال سوال"))
        // Bare command mid-sentence, new sentence follows.
        assertEquals("تمام شد. چه خبر",
            PersianTextCleaner.clean("تمام شد نقطه چه خبر"))
        assertEquals("سلام، خداحافظ",
            PersianTextCleaner.clean("سلام ویرگول خداحافظ"))
        assertEquals("حالت چطوره؟ چه خبر",
            PersianTextCleaner.clean("حالت چطوره علامت سوال چه خبر"))
        // Repetitions collapse, with and without the mark present.
        assertEquals("حالت چطوره؟",
            PersianTextCleaner.clean("حالت چطوره؟ سوال سوال"))
        assertEquals("حالت چطوره؟",
            PersianTextCleaner.clean("حالت چطوره علامت سوال سوال"))
        assertEquals("تمام شد.",
            PersianTextCleaner.clean("تمام شد نقطه نقطه"))
        // Earlier question must not flip a later statement's end.
        assertEquals("چرا رفتی؟ تمام شد.",
            PersianTextCleaner.clean("چرا رفتی؟ تمام شد."))
        // Negatives: ordinary words stay.
        assertEquals("یه سوال دارم",
            PersianTextCleaner.clean("یه سوال دارم"))
        assertEquals("این نقطه ضعف منه",
            PersianTextCleaner.clean("این نقطه ضعف منه"))
        assertEquals("از نقطه نظر من درسته",
            PersianTextCleaner.clean("از نقطه نظر من درسته"))
        assertEquals("تمام شد. نقطه ضعف من اینه",
            PersianTextCleaner.clean("تمام شد. نقطه ضعف من اینه"))
    }

    @Test
    fun branch3CleanerIsIdempotent() {
        // Engine final is cleaned in DictationEngine and again in
        // planFinal (all commit paths) — second pass must be a no-op.
        for (raw in listOf(
            "نمیرم خانه‌ها نقطه", "حالت چطوره؟ سوال",
            "نمی روم خانه ها", "تمام شد نقطه", "ساعت 5 و 30 دقیقه",
            "این نقطه شروع کار بود", "یه سوال دارم",
            "خب، الآن دارم با کیبورد جدید صحبت می‌کنم. نقطه چه خبر؟ چیکار می‌کنی؟ علامت سوال سوال",
            "تمام شد نقطه چه خبر", "این نقطه ضعف منه",
        )) {
            val once = PersianTextCleaner.clean(raw)
            assertEquals(once, PersianTextCleaner.clean(once))
        }
    }

    @Test
    fun blankStaysBlank() {
        assertEquals("", PersianTextCleaner.clean("   "))
    }
}
