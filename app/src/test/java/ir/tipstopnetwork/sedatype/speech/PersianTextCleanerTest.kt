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
    fun blankStaysBlank() {
        assertEquals("", PersianTextCleaner.clean("   "))
    }
}
