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
import androidx.compose.runtime.LaunchedEffect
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
import ir.tipstopnetwork.sedatype.ime.KbSettings
import ir.tipstopnetwork.sedatype.ime.ThemeMode
import ir.tipstopnetwork.sedatype.ime.WhisperSetting
import ir.tipstopnetwork.sedatype.speech.AppUpdateLogic
import ir.tipstopnetwork.sedatype.speech.AppUpdater
import ir.tipstopnetwork.sedatype.speech.DictationEngine
import ir.tipstopnetwork.sedatype.speech.DictationEvent
import ir.tipstopnetwork.sedatype.speech.DictationStopReason
import ir.tipstopnetwork.sedatype.speech.ErrLog
import ir.tipstopnetwork.sedatype.speech.ModelStore
import ir.tipstopnetwork.sedatype.speech.RemoteVersion
import ir.tipstopnetwork.sedatype.speech.SpeechEngine
import ir.tipstopnetwork.sedatype.theme.PeakMarkView
import kotlinx.coroutines.Dispatchers
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «مرکز کنترل صدای من» — SedaType control center.
 * Voice layer: one offline path only (tinyasr live + Persian lock,
 * single dictation contract — no second engine, no correction level),
 * whisper, clipboard, word deletion, digits, typing switches, model
 * download/delete, dictation test and diagnostic-log sharing — all
 * Persian, TipsTopNetwork brand (ice-blue double peak + model C).
 */
@Composable
fun ControlCenterScreen(
    onClickBack: () -> Unit,
    onClickLiveLog: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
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
        mutableStateOf(ModelStore.isDownloaded(ctx))
    }
    var downloadStatus by remember { mutableStateOf<String?>(null) }
    var downloadProgress by remember { mutableStateOf<Float?>(null) }
    // In-app update (0.3.1): light auto-check on open + manual check.
    // A failed check says so honestly; "up to date" only after a
    // successful check that found nothing newer.
    var updateRemote by remember { mutableStateOf<RemoteVersion?>(null) }
    var updateChecking by remember { mutableStateOf(false) }
    var updateCheckFailed by remember { mutableStateOf(false) }
    var updateChecked by remember { mutableStateOf(false) }
    var updateDownloading by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableStateOf<Int?>(null) }
    var updateFile by remember { mutableStateOf<File?>(null) }
    var updateInstallNote by remember { mutableStateOf<Int?>(null) }
    val installedVersion = remember { AppUpdater.installedVersionName(ctx) }
    val installedCode = remember { AppUpdater.installedVersionCode(ctx) }

    fun checkUpdate() {
        if (updateChecking || updateDownloading) return
        updateChecking = true
        updateCheckFailed = false
        scope.launch {
            val result = withContext(Dispatchers.IO) { AppUpdater.check() }
            updateChecking = false
            result.onSuccess { remote ->
                updateChecked = true
                updateRemote = remote
                AppUpdater.saveCheckResult(ctx, remote)
                ErrLog.log(ctx, "update",
                    "check ok remote=${remote.versionName} code=${remote.versionCode} installed=$installedCode")
            }.onFailure {
                updateCheckFailed = true
                ErrLog.log(ctx, "update", "check failed: ${it.message}")
            }
        }
    }

    // Auto-check is throttled (0.3.2): at most every 6 hours; the
    // cached result is shown meanwhile. Manual button always checks.
    fun autoCheckUpdate() {
        if (AppUpdateLogic.shouldAutoCheck(
                AppUpdater.lastAutoCheckMs(ctx), System.currentTimeMillis())
        ) {
            checkUpdate()
        } else {
            AppUpdater.cachedRemote(ctx)?.let { remote ->
                updateRemote = remote
                updateChecked = true
                ErrLog.log(ctx, "update",
                    "check throttled cached remote=${remote.versionName} " +
                    "code=${remote.versionCode} installed=$installedCode")
            }
        }
    }

    fun downloadAndInstall() {
        val remote = updateRemote ?: return
        if (updateDownloading) return
        val ready = updateFile
        if (ready != null && ready.exists()) {
            updateInstallNote = when (AppUpdater.install(ctx, ready)) {
                AppUpdater.InstallResult.OPENED -> R.string.sedatype_update_installer_opened
                AppUpdater.InstallResult.NEED_PERMISSION -> R.string.sedatype_update_need_permission
                AppUpdater.InstallResult.FAILED -> R.string.sedatype_update_download_failed
            }
            return
        }
        updateDownloading = true
        updateProgress = null
        updateInstallNote = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                AppUpdater.download(ctx, remote) { percent ->
                    scope.launch(Dispatchers.Main) { updateProgress = percent }
                }
            }
            updateDownloading = false
            updateProgress = null
            result.onSuccess { file ->
                updateFile = file
                updateInstallNote = when (AppUpdater.install(ctx, file)) {
                    AppUpdater.InstallResult.OPENED -> R.string.sedatype_update_installer_opened
                    AppUpdater.InstallResult.NEED_PERMISSION -> R.string.sedatype_update_need_permission
                    AppUpdater.InstallResult.FAILED -> R.string.sedatype_update_download_failed
                }
            }.onFailure {
                updateInstallNote = R.string.sedatype_update_download_failed
                ErrLog.log(ctx, "update", "download failed: ${it.message}")
            }
        }
    }

    LaunchedEffect(Unit) { autoCheckUpdate() }

    var testStatus by remember { mutableStateOf<String?>(null) }
    var testListening by remember { mutableStateOf(false) }
    val testEngine = remember { DictationEngine(ctx) }

    fun downloadModel() {
        downloadStatus = "در حال دانلود مدل فارسی tinyasr…"
        downloadProgress = 0f
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                ModelStore.download(ctx) { percent ->
                    scope.launch(Dispatchers.Main) { downloadProgress = percent / 100f }
                }
            }
            downloadProgress = null
            tinyReady = ModelStore.isDownloaded(ctx)
            downloadStatus = if (result.isSuccess) "دانلود مدل فارسی کامل شد ✅"
            else "دانلود ناموفق بود — اینترنت را چک کن و دوباره بزن (ادامه از همان‌جا ممکن است)"
        }
    }

    fun deleteModel() {
        scope.launch {
            withContext(Dispatchers.IO) { ModelStore.delete(ctx) }
            tinyReady = ModelStore.isDownloaded(ctx)
            downloadStatus = "مدل حذف شد؛ هر وقت خواستی دوباره دانلودش کن"
            ErrLog.log(ctx, "settings", "model deleted by user")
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

                PreferenceCategory(title = "🔄 " + stringResource(R.string.sedatype_update_title))
                Preference(
                    name = stringResource(R.string.sedatype_update_current, installedVersion),
                    description = stringResource(R.string.sedatype_update_desc),
                    onClick = { },
                )
                val remote = updateRemote
                val updateAvailable = remote != null &&
                    AppUpdateLogic.isUpdateAvailable(remote, installedCode)
                when {
                    updateChecking -> Text(
                        stringResource(R.string.sedatype_update_checking),
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium)
                    updateCheckFailed -> Text(
                        stringResource(R.string.sedatype_update_check_failed),
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium)
                    updateAvailable -> Text(
                        stringResource(R.string.sedatype_update_available, remote!!.versionName),
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold)
                    updateChecked -> Text(
                        stringResource(R.string.sedatype_update_up_to_date),
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
                if (updateDownloading) {
                    val percent = updateProgress
                    Text(
                        if (percent != null && percent >= 0)
                            stringResource(R.string.sedatype_update_downloading, percent)
                        else stringResource(R.string.sedatype_update_downloading_unknown),
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(
                        progress = { ((percent ?: 0).coerceIn(0, 100)) / 100f },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
                updateInstallNote?.let { note ->
                    Text(stringResource(note),
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
                if (updateAvailable) {
                    Button(
                        onClick = { downloadAndInstall() },
                        enabled = !updateDownloading,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        Text(stringResource(
                            R.string.sedatype_update_download_install, remote!!.versionName))
                    }
                }
                Button(
                    onClick = { checkUpdate() },
                    enabled = !updateChecking && !updateDownloading,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Text(stringResource(R.string.sedatype_update_check))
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
                    name = "دیکته فقط آفلاین و فارسی است",
                    description = "یک مسیر واحد: tinyasr روی خود گوشی، متن زنده و تثبیت " +
                        "کلمه‌ها؛ صدا و متن از دستگاه بیرون نمی‌رود و سطح تصحیحی در کار نیست.",
                    onClick = { },
                )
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
                    name = "tinyasr — مدل فارسی آفلاین",
                    description = if (tinyReady) "دانلود شده ✅ (حدود 32 مگابایت)"
                    else "لازم است؛ حدود 32 مگابایت — بزن برای دانلود (قابل ادامه)",
                    onClick = { if (!tinyReady && downloadProgress == null) downloadModel() },
                )
                if (tinyReady) {
                    Preference(
                        name = "حذف مدل و دانلود دوباره",
                        description = "اگر مدل خراب شده یا می‌خواهی تازه‌اش کنی؛ " +
                            "حذف امن است و دانلود بعدی از اول شروع می‌شود.",
                        onClick = { if (downloadProgress == null) deleteModel() },
                    )
                }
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
                            testEngine.stopListening(DictationStopReason.BUTTON)
                        } else if (!micGranted) {
                            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        } else if (!tinyReady) {
                            testStatus = "اول مدل tinyasr را دانلود کن"
                        } else {
                            testListening = true
                            testStatus = "در حال گوش‌دادن… فارسی صحبت کن"
                            testEngine.startListening(object : SpeechEngine.Listener {
                                override fun onEvent(event: DictationEvent) {
                                    scope.launch(Dispatchers.Main) {
                                        when (event) {
                                            is DictationEvent.Partial ->
                                                if (event.text.isNotBlank()) testStatus = event.text
                                            is DictationEvent.Revised ->
                                                if (event.text.isNotBlank()) testStatus = event.text
                                            is DictationEvent.Committed -> Unit
                                            is DictationEvent.Final -> {
                                                testListening = false
                                                testStatus = "نتیجه تست: ${event.text}"
                                            }
                                            is DictationEvent.Error -> {
                                                testListening = false
                                                testStatus = event.message
                                            }
                                        }
                                    }
                                }
                                override fun onStateChanged(state: SpeechEngine.State) {}
                            })                        }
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
                // Autocorrect removed entirely in 0.3.2 (does not
                // suit Persian); suggestions above stay, text is
                // never changed automatically.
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
                    description = "پیشنهاد کلمه آفلاین کار می‌کند، دانلود لازم نیست؛ تصحیح خودکار حذف شده و متن تایپی عوض نمی‌شود",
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
                        "موتور دیکته: tinyasr (GPL) — کاملاً آفلاین روی گوشی.",
                    onClick = { },
                    icon = R.mipmap.ic_launcher_round
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}
