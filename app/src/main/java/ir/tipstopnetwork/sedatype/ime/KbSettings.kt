// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.ime

import android.content.Context

/**
 * SedaType settings carried over from the original «صدای من» keyboard
 * (v0.9.37) into the HeliBoard fork, stage 3. Same preference file and
 * keys as the old app so the speech layer behaves identically.
 */

/** «حالت نجوا» quiet-voice dictation; default OFF (Armin turns it on). */
enum class WhisperSetting(val id: String, val labelFa: String) {
    AUTO("auto", "خودکار"),
    ON("on", "روشن"),
    OFF("off", "خاموش");

    companion object {
        fun fromId(id: String?): WhisperSetting = when (id) {
            ON.id -> ON
            else -> OFF
        }
    }
}

/**
 * «سطح تصحیح دیکته»: OFF = nothing touches dictated text except the
 * Persian language lock; LOW (default) = precision over coverage;
 * HIGH = fuller correction.
 */
enum class CorrectionLevel(val id: String, val labelFa: String) {
    OFF("off", "خاموش"),
    LOW("low", "کم"),
    HIGH("high", "زیاد");

    companion object {
        fun fromId(id: String?): CorrectionLevel =
            entries.firstOrNull { it.id == id } ?: LOW
    }
}

/** «اعداد»: Latin digits are the default everywhere (Armin, 2026-12-11). */
enum class DigitsMode(val id: String, val labelFa: String) {
    FOLLOW("follow", "تابع زبان"),
    ALWAYS_FA("fa", "همیشه فارسی"),
    ALWAYS_LATIN("latin", "همیشه لاتین");

    companion object {
        fun fromId(id: String?): DigitsMode =
            entries.firstOrNull { it.id == id } ?: ALWAYS_LATIN
    }

    fun latinFor(englishLayout: Boolean): Boolean = when (this) {
        FOLLOW -> englishLayout
        ALWAYS_FA -> false
        ALWAYS_LATIN -> true
    }
}

/** «ظاهر»: system / dark / light for keyboard, voice panel and settings.
 *  Approved design 2026-12-12 («قشنگن دوستشون دارم فقط حالت لایتو هم
 *  بهش اضافه کن») — full light mode on every surface. */
enum class ThemeMode(val id: String, val labelFa: String) {
    SYSTEM("system", "سیستم"),
    DARK("dark", "تیره"),
    LIGHT("light", "روشن");

    companion object {
        fun fromId(id: String?): ThemeMode =
            entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

object KbSettings {
    private const val PREFS = "sedatype_keyboard"
    private const val KEY_WHISPER = "kb_whisper"
    private const val KEY_CORRECTION_LEVEL = "kb_correction_level"
    private const val KEY_CLIPBOARD = "kb_clipboard_history"
    private const val KEY_DIGITS = "kb_digits_mode"
    private const val KEY_WORD_DELETE = "kb_word_delete"
    private const val KEY_THEME_MODE = "kb_theme_mode"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getCorrectionLevel(context: Context): CorrectionLevel =
        CorrectionLevel.fromId(prefs(context).getString(KEY_CORRECTION_LEVEL, null))

    fun setCorrectionLevel(context: Context, level: CorrectionLevel) {
        prefs(context).edit().putString(KEY_CORRECTION_LEVEL, level.id).apply()
    }

    fun isSpeechCorrectEnabled(context: Context): Boolean =
        getCorrectionLevel(context) != CorrectionLevel.OFF

    fun getWhisperSetting(context: Context): WhisperSetting =
        WhisperSetting.fromId(prefs(context).getString(KEY_WHISPER, WhisperSetting.OFF.id))

    fun setWhisperSetting(context: Context, setting: WhisperSetting) {
        prefs(context).edit().putString(KEY_WHISPER, setting.id).apply()
    }

    /** Clipboard history (10 items, Gboard-style); default ON. */
    fun isClipboardHistoryEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CLIPBOARD, true)

    fun setClipboardHistoryEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLIPBOARD, enabled).apply()
    }

    fun getDigitsMode(context: Context): DigitsMode =
        DigitsMode.fromId(prefs(context).getString(KEY_DIGITS, DigitsMode.ALWAYS_LATIN.id))

    fun setDigitsMode(context: Context, mode: DigitsMode) {
        prefs(context).edit().putString(KEY_DIGITS, mode.id).apply()
    }

    /** Gboard-style word deletion on backspace; default ON (Armin's order). */
    fun isWordDeleteEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WORD_DELETE, true)

    fun setWordDeleteEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WORD_DELETE, enabled).apply()
    }

    fun getThemeMode(context: Context): ThemeMode =
        ThemeMode.fromId(prefs(context).getString(KEY_THEME_MODE, null))

    fun setThemeMode(context: Context, mode: ThemeMode) {
        prefs(context).edit().putString(KEY_THEME_MODE, mode.id).apply()
    }

    /** Resolved dark/light for every SedaType surface. */
    fun isDark(context: Context): Boolean = when (getThemeMode(context)) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM ->
            (context.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
    }
}
