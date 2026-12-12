// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import helium314.keyboard.latin.R
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.settings.preferences.Preference
import helium314.keyboard.settings.preferences.PreferenceCategory
import helium314.keyboard.settings.preferences.SwitchPreference
import ir.tipstopnetwork.sedatype.ime.CorrectionLevel
import ir.tipstopnetwork.sedatype.ime.KbSettings
import ir.tipstopnetwork.sedatype.ime.ThemeMode
import ir.tipstopnetwork.sedatype.ime.WhisperSetting
import ir.tipstopnetwork.sedatype.speech.ErrLog
import ir.tipstopnetwork.sedatype.speech.ModeSpeechEngine
import ir.tipstopnetwork.sedatype.speech.Packs
import ir.tipstopnetwork.sedatype.speech.SpeechEngine
import ir.tipstopnetwork.sedatype.theme.PeakMarkView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «مرکز کنترل صدای من» — SedaType control center (stage 3, full).
 * Voice layer (tinyasr live + Shenava final + voting + Persian lock),
 * whisper, clipboard, word deletion, digits, typing switches, model
 * downloads, dictation test and diagnostic-log sharing — all Persian,
 * TipsTopNetwork brand (ice-blue double peak + model C wordmark).
 */
@Composable
fun ControlCenterScreen(
    onClickBack: () -> Unit,
    onClickLiveLog: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var correction by remember { mutableStateOf(KbSettings.getCorrectionLevel(ctx)) }
    var whisper by remember {
        mutableStateOf(KbSettings.getWhisperSetting(ctx) == WhisperSetting.ON)
    }
    var wordDelete by remember { mutableStateOf(KbSettings.isWordDeleteEnabled(ctx)) }
    var themeMode by remember { mutableStateOf(KbSettings.getThemeMode(ctx)) }
    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { micGranted = it }

    var tinyReady by remember {
        mutableStateOf(Packs.isReady(ctx, Packs.byId(Packs.ID_TINYASR)))
    }
    var shenavaReady by remember {
        mutableStateOf(Packs.isReady(ctx, Packs.byId(Packs.ID_SHENAVA)))
    }
    var downloadStatus by remember { mutableStateOf<String?>(null) }
    var downloadProgress by remember { mutableStateOf<Float?>(null) }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var testListening by remember { mutableStateOf(false) }
    val testEngine = remember { ModeSpeechEngine(ctx) }

    fun downloadPack(id: String) {
        val def = Packs.byId(id)
        downloadStatus = "در حال دانلود ${def.nameFa}…"
        downloadProgress = 0f
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                Packs.download(ctx, def) { percent, _ ->
                    scope.launch(Dispatchers.Main) { downloadProgress = percent / 100f }
                }
            }
            downloadProgress = null
            tinyReady = Packs.isReady(ctx, Packs.byId(Packs.ID_TINYASR))
            shenavaReady = Packs.isReady(ctx, Packs.byId(Packs.ID_SHENAVA))
            downloadStatus = if (result.isSuccess) "دانلود ${def.nameFa} کامل شد ✅"
            else "دانلود ناموفق بود — اینترنت را چک کن و دوباره بزن"
        }
    }

    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = stringResource(R.string.sedatype_control_center),
        settings = emptyList(),
    ) {
        Scaffold(contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) { innerPadding ->
            Column(
                Modifier.verticalScroll(rememberScrollState()).then(Modifier.padding(innerPadding))
            ) {
                // Brand header: ice-blue double peak + model C wordmark on dark blue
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

                PreferenceCategory(title = "🎨 ظاهر")
                Preference(
                    name = "حالت تیره / روشن",
                    description = "روی کیبورد، پنل صدا و تنظیمات اعمال می‌شود؛ انتخابت ذخیره می‌شود",
                    onClick = { },
                )
                SingleChoiceSegmentedButtonRow(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                ) {
                    ThemeMode.entries.forEachIndexed { index, mode ->
                        SegmentedButton(
                            selected = themeMode == mode,
                            onClick = {
                                themeMode = mode
                                KbSettings.setThemeMode(ctx, mode)
                                ErrLog.log(ctx, "settings", "themeMode=${mode.id}")
                                (ctx as? helium314.keyboard.settings.SettingsActivity)
                                    ?.prefChanged()
                                helium314.keyboard.keyboard.KeyboardSwitcher
                                    .getInstance().setThemeNeedsReload()
                            },
                            shape = SegmentedButtonDefaults.itemShape(
                                index, ThemeMode.entries.size
                            ),
                        ) { Text(mode.labelFa) }
                    }
                }

                PreferenceCategory(title = "🎤 صدا و دیکته")
                Preference(
                    name = "سطح تصحیح دیکته",
                    description = "خاموش = هیچ مسیری متن را دست نمی‌زند (فقط قفل فارسی). " +
                        "کم = دقت بر پوشش، کلمه سالم دست نمی‌خورد. زیاد = تصحیح کامل‌تر.",
                    onClick = { },
                )
                SingleChoiceSegmentedButtonRow(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                ) {
                    CorrectionLevel.entries.forEachIndexed { index, level ->
                        SegmentedButton(
                            selected = correction == level,
                            onClick = {
                                correction = level
                                KbSettings.setCorrectionLevel(ctx, level)
                                ErrLog.log(ctx, "settings", "correctionLevel=${level.id}")
                            },
                            shape = SegmentedButtonDefaults.itemShape(
                                index, CorrectionLevel.entries.size
                            ),
                        ) { Text(level.labelFa) }
                    }
                }
                SwitchPreference(
                    name = "🤫 حالت نجوا (صدای آرام شب)",
                    key = "sedatype_whisper_ui",
                    default = whisper,
                    description = "برای صحبت خیلی آرام. با صدای معمولی روشنش نکن؛ " +
                        "دیکته را کند و گیج می‌کند.",
                    onCheckedChange = { on ->
                        whisper = on
                        KbSettings.setWhisperSetting(
                            ctx, if (on) WhisperSetting.ON else WhisperSetting.OFF
                        )
                        ErrLog.log(ctx, "settings", "whisper=$on")
                    }
                )
                Preference(
                    name = if (micGranted) "مجوز میکروفون داده شده ✅" else "مجوز میکروفون",
                    description = if (micGranted) "تایپ صوتی آماده است"
                    else "برای تایپ صوتی لازم است؛ بزن تا مجوز بدهی",
                    onClick = { if (!micGranted) micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                )

                PreferenceCategory(title = "🧠 مدل‌ها و لاگ")
                Preference(
                    name = "tinyasr — پیش‌نویس زنده فارسی",
                    description = if (tinyReady) "دانلود شده ✅ (حدود 32 مگابایت)"
                    else "لازم است؛ حدود 32 مگابایت — بزن برای دانلود",
                    onClick = { if (!tinyReady && downloadProgress == null) downloadPack(Packs.ID_TINYASR) },
                )
                Preference(
                    name = "شنوا کوچیک — پاس نهایی دقیق‌تر",
                    description = if (shenavaReady) "دانلود شده ✅ (حدود 137 مگابایت)"
                    else "پیشنهادی؛ حدود 137 مگابایت — بزن برای دانلود",
                    onClick = { if (!shenavaReady && downloadProgress == null) downloadPack(Packs.ID_SHENAVA) },
                )
                downloadProgress?.let { p ->
                    LinearProgressIndicator(
                        progress = { p },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
                downloadStatus?.let {
                    Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
                Button(
                    onClick = {
                        if (testListening) {
                            testEngine.stopListening()
                        } else if (!micGranted) {
                            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        } else if (!tinyReady) {
                            testStatus = "اول مدل tinyasr را دانلود کن"
                        } else {
                            testListening = true
                            testStatus = "در حال گوش‌دادن… فارسی صحبت کن"
                            testEngine.startListening(object : SpeechEngine.Listener {
                                override fun onPartialResult(text: String) {
                                    scope.launch(Dispatchers.Main) {
                                        if (text.isNotBlank()) testStatus = text
                                    }
                                }
                                override fun onFinalResult(text: String) {
                                    scope.launch(Dispatchers.Main) {
                                        testListening = false
                                        testStatus = "نتیجه تست: $text"
                                    }
                                }
                                override fun onError(message: String) {
                                    scope.launch(Dispatchers.Main) {
                                        testListening = false
                                        testStatus = message
                                    }
                                }
                                override fun onStateChanged(state: SpeechEngine.State) {}
                            }, false)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(16.dp)
                ) {
                    Text(if (testListening) "⏹ توقف تست دیکته" else "🎤 تست دیکته داخل برنامه")
                }
                testStatus?.let {
                    Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }

                PreferenceCategory(title = "⌨️ تایپ و تصحیح")
                SwitchPreference(
                    name = "حذف کلمه‌ای با ⌫",
                    key = "sedatype_word_delete_ui",
                    default = wordDelete,
                    description = "ضربه = یک کلمه کامل؛ نگه‌داشتن = کلمه‌به‌کلمه شتاب‌گیرنده",
                    onCheckedChange = { on ->
                        wordDelete = on
                        KbSettings.setWordDeleteEnabled(ctx, on)
                        ErrLog.log(ctx, "settings", "wordDelete=$on")
                    }
                )
                SwitchPreference(
                    name = "کلیپ‌بورد تاریخچه (10 تای آخر)",
                    key = Settings.PREF_ENABLE_CLIPBOARD_HISTORY,
                    default = Defaults.PREF_ENABLE_CLIPBOARD_HISTORY,
                    description = "مثل Gboard؛ فقط روی دستگاه، کلیپ حساس (رمز) ذخیره نمی‌شود",
                    onCheckedChange = { on ->
                        KbSettings.setClipboardHistoryEnabled(ctx, on)
                        ErrLog.log(ctx, "settings", "clipboardHistory=$on")
                    }
                )
                SwitchPreference(
                    name = "پیشنهاد کلمه",
                    key = Settings.PREF_SHOW_SUGGESTIONS,
                    default = Defaults.PREF_SHOW_SUGGESTIONS,
                    description = "نمایش کلمه‌های پیشنهادی در نوار بالا؛ متن تایپی را عوض نمی‌کند",
                    onCheckedChange = { on -> ErrLog.log(ctx, "settings", "suggestions=$on") }
                )
                SwitchPreference(
                    name = "تصحیح خودکار هنگام تایپ",
                    key = Settings.PREF_AUTO_CORRECTION,
                    default = Defaults.PREF_AUTO_CORRECTION,
                    description = "پیش‌فرض خاموش است تا دقیقاً همان حروفی که می‌زنی تایپ شود. " +
                        "روشنش کنی ممکن است کلمه سالم را هم عوض کند.",
                    onCheckedChange = { on -> ErrLog.log(ctx, "settings", "autocorrect=$on") }
                )
                SwitchPreference(
                    name = "لرزش کلیدها",
                    key = Settings.PREF_VIBRATE_ON,
                    default = Defaults.PREF_VIBRATE_ON,
                )
                Preference(
                    name = "اعداد همیشه لاتین‌اند (123)",
                    description = "ردیف اعداد و پنل نمادها در هر دو زبان لاتین نشان می‌دهند و تایپ می‌کنند",
                    onClick = { },
                )
                Preference(
                    name = "دیکشنری فارسی داخل برنامه است",
                    description = "پیشنهاد کلمه و تصحیح خودکار آفلاین کار می‌کنند، دانلود لازم نیست",
                    onClick = { },
                )

                PreferenceCategory(title = "📋 لاگ و درباره و اعتبار")
                Preference(
                    name = "📋 لاگ زنده",
                    description = "نمایش زنده رویدادها + کپی، ذخیره فایل و اشتراک‌گذاری",
                    onClick = onClickLiveLog,
                )
                Preference(
                    name = "📤 اشتراک‌گذاری گزارش تشخیصی",
                    description = "لاگ رویدادهای صدا و دانلود (متن کلیپ‌بورد هرگز در لاگ نیست)",
                    onClick = {
                        val text = ErrLog.fullText(ctx, "صدای من — گزارش تشخیصی")
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        ctx.startActivity(Intent.createChooser(send, "اشتراک‌گذاری گزارش"))
                    },
                )
                Preference(
                    name = "TipsTopNetwork",
                    description = "صدای من بر پایه HeliBoard (GPL-3.0) — کیبورد متن‌باز بر پایه AOSP. " +
                        "موتورها: tinyasr و شنوا (GPL)، sherpa-onnx (Apache-2.0).",
                    onClick = { },
                    icon = R.mipmap.ic_launcher_round
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}
