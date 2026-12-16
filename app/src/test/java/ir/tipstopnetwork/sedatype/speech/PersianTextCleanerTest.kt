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
        assertEquals("علامت سؤال روی تابلو بود",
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
    fun blankStaysBlank() {
        assertEquals("", PersianTextCleaner.clean("   "))
    }
}
