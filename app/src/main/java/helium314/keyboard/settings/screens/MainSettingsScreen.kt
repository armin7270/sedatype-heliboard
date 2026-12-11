// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import helium314.keyboard.latin.R
import helium314.keyboard.latin.utils.JniUtils
import helium314.keyboard.latin.utils.NextScreenIcon
import helium314.keyboard.latin.utils.SubtypeLocaleUtils.displayName
import helium314.keyboard.latin.utils.SubtypeSettings
import helium314.keyboard.latin.utils.Theme
import helium314.keyboard.latin.utils.previewDark
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.settings.initPreview
import helium314.keyboard.settings.preferences.Preference
import helium314.keyboard.settings.preferences.PreferenceCategory
import helium314.keyboard.settings.screens.gesturedata.END_DATE_EPOCH_MILLIS
import helium314.keyboard.settings.screens.gesturedata.TWO_WEEKS_IN_MILLIS
import ir.tipstopnetwork.sedatype.theme.PeakMarkView

/**
 * SedaType settings home (0.2.1): brand header + clear Persian groups,
 * «مرکز کنترل صدای من» first — no more stock HeliBoard pile-up.
 */
@Composable
fun MainSettingsScreen(
    onClickAbout: () -> Unit,
    onClickTextCorrection: () -> Unit,
    onClickPreferences: () -> Unit,
    onClickToolbar: () -> Unit,
    onClickGestureTyping: () -> Unit,
    onClickDataGathering: () -> Unit,
    onClickAdvanced: () -> Unit,
    onClickAppearance: () -> Unit,
    onClickLanguage: () -> Unit,
    onClickLayouts: () -> Unit,
    onClickDictionaries: () -> Unit,
    onClickControlCenter: () -> Unit,
    onClickLiveLog: () -> Unit,
    onClickBack: () -> Unit,
) {
    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = stringResource(R.string.ime_settings),
        settings = emptyList(),
    ) {
        val enabledSubtypes = SubtypeSettings.getEnabledSubtypes(true)
        Scaffold(contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) { innerPadding ->
            Column(
                Modifier.verticalScroll(rememberScrollState()).then(Modifier.padding(innerPadding))
            ) {
                // Brand header: ice-blue double peak + model C wordmark
                Box(
                    Modifier.fillMaxWidth().padding(16.dp)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0xFF0B2A5B), Color(0xFF071A3A))
                            ),
                            RoundedCornerShape(20.dp)
                        )
                        .padding(18.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AndroidView(
                            factory = { PeakMarkView(it) },
                            modifier = Modifier.size(width = 52.dp, height = 40.dp)
                        )
                        Spacer(Modifier.size(12.dp))
                        Column {
                            Text(
                                buildAnnotatedString {
                                    withStyle(SpanStyle(color = Color.White)) { append("TipsTop") }
                                    withStyle(SpanStyle(color = Color(0xFF35B6E9))) { append("Network") }
                                },
                                fontSize = 22.sp, fontWeight = FontWeight.ExtraBold
                            )
                            Text(
                                "صدای من — تایپ صوتی فارسی آفلاین",
                                color = Color(0xFFC9EFFF), fontSize = 13.sp
                            )
                        }
                    }
                }

                PreferenceCategory(title = "🎛 مرکز کنترل صدای من")
                Preference(
                    name = stringResource(R.string.sedatype_control_center),
                    description = "همه تنظیم‌های صدا، تایپ، کلیپ‌بورد و مدل‌ها یکجا",
                    onClick = onClickControlCenter,
                    icon = R.mipmap.ic_launcher_round
                ) { NextScreenIcon() }

                PreferenceCategory(title = "🎤 صدا و دیکته")
                Preference(
                    name = "📋 لاگ زنده",
                    description = "نمایش زنده رویدادها + کپی، ذخیره فایل و اشتراک‌گذاری برای عیب‌یابی",
                    onClick = onClickLiveLog,
                    icon = R.drawable.ic_settings_about
                ) { NextScreenIcon() }

                PreferenceCategory(title = "⌨️ تایپ و تصحیح")
                Preference(
                    name = stringResource(R.string.settings_screen_correction),
                    description = "پیشنهاد کلمه، تصحیح خودکار و فاصله‌گذاری",
                    onClick = onClickTextCorrection,
                    icon = R.drawable.ic_settings_correction
                ) { NextScreenIcon() }
                Preference(
                    name = stringResource(R.string.dictionary_settings_category),
                    description = "دیکشنری فارسی داخل برنامه است؛ دیکشنری شخصی هم اینجاست",
                    onClick = onClickDictionaries,
                    icon = R.drawable.ic_dictionary
                ) { NextScreenIcon() }
                if (JniUtils.sHaveGestureLib)
                    Preference(
                        name = stringResource(R.string.settings_screen_gesture),
                        onClick = onClickGestureTyping,
                        icon = R.drawable.ic_settings_gesture
                    ) { NextScreenIcon() }

                PreferenceCategory(title = "🎨 ظاهر و اندازه")
                Preference(
                    name = stringResource(R.string.settings_screen_appearance),
                    description = "تم روشن/تیره، اندازه و ارتفاع کیبورد",
                    onClick = onClickAppearance,
                    icon = R.drawable.ic_settings_appearance
                ) { NextScreenIcon() }
                Preference(
                    name = stringResource(R.string.settings_screen_toolbar),
                    description = "دکمه‌های نوار بالا — میکروفون 🎤 همیشه آنجاست",
                    onClick = onClickToolbar,
                    icon = R.drawable.ic_settings_toolbar
                ) { NextScreenIcon() }
                Preference(
                    name = stringResource(R.string.settings_screen_secondary_layouts),
                    onClick = onClickLayouts,
                    icon = R.drawable.ic_settings_layout
                ) { NextScreenIcon() }

                PreferenceCategory(title = "🌐 زبان و چیدمان")
                Preference(
                    name = stringResource(R.string.language_and_layouts_title),
                    description = enabledSubtypes.joinToString(", ") { it.displayName() },
                    onClick = onClickLanguage,
                    icon = R.drawable.ic_settings_languages
                ) { NextScreenIcon() }

                PreferenceCategory(title = "⚙️ پیشرفته")
                Preference(
                    name = stringResource(R.string.settings_screen_preferences),
                    onClick = onClickPreferences,
                    icon = R.drawable.ic_settings_preferences
                ) { NextScreenIcon() }
                Preference(
                    name = stringResource(R.string.settings_screen_advanced),
                    onClick = onClickAdvanced,
                    icon = R.drawable.ic_settings_advanced
                ) { NextScreenIcon() }
                if (JniUtils.sHaveGestureLib && System.currentTimeMillis() < END_DATE_EPOCH_MILLIS + TWO_WEEKS_IN_MILLIS)
                    Preference(
                        name = stringResource(R.string.gesture_data_screen),
                        onClick = onClickDataGathering,
                        icon = R.drawable.ic_settings_gesture
                    ) { NextScreenIcon() }

                PreferenceCategory(title = "ℹ️ درباره و اعتبار")
                Preference(
                    name = stringResource(R.string.settings_screen_about),
                    description = "صدای من بر پایه HeliBoard (GPL-3.0) — TipsTopNetwork",
                    onClick = onClickAbout,
                    icon = R.drawable.ic_settings_about
                ) { NextScreenIcon() }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Preview
@Composable
private fun PreviewScreen() {
    initPreview(LocalContext.current)
    Theme(previewDark) {
        Surface {
            MainSettingsScreen({}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {})
        }
    }
}
