// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.speech

import helium314.keyboard.latin.settings.Defaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Globe language key (0.3.3): typing language switch fa/en always available. */
class LanguageKeyTest {

    @Test
    fun languageSwitchKeyShownByDefault() {
        assertTrue(Defaults.PREF_SHOW_LANGUAGE_SWITCH_KEY)
    }

    @Test
    fun languageSwitchStaysInsideThisKeyboard() {
        // "internal" = switch between this IME's subtypes (fa/en), not other IMEs.
        assertEquals("internal", Defaults.PREF_LANGUAGE_SWITCH_KEY)
    }
}
