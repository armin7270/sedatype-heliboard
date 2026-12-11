// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.content.ContextCompat
import helium314.keyboard.latin.BuildConfig
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.settings.SearchSettingsScreen
import ir.tipstopnetwork.sedatype.ime.KbSettings
import ir.tipstopnetwork.sedatype.ime.WhisperSetting
import ir.tipstopnetwork.sedatype.speech.ErrLog
import ir.tipstopnetwork.sedatype.speech.Packs
import kotlinx.coroutines.delay

/**
 * «لاگ زنده» — live in-app log (Armin, 2026-12-11): dictation/engine/
 * download/error events + settings status, refreshed every second,
 * with copy / save-to-file / share / clear. Clipboard text and raw
 * dictated text NEVER enter this log (counts and status only).
 */
@Composable
fun LiveLogScreen(onClickBack: () -> Unit) {
    val ctx = LocalContext.current
    var lines by remember { mutableStateOf(ErrLog.recent(ctx, 300)) }
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) {
        ErrLog.log(ctx, "log", "live log opened")
        while (true) {
            delay(1000)
            val fresh = ErrLog.recent(ctx, 300)
            if (fresh != lines) lines = fresh
        }
    }
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) listState.animateScrollToItem(lines.lastIndex)
    }

    fun reportText(): String {
        val prefs = ctx.prefs()
        val mic = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val status = buildString {
            append("صدای من ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\n")
            append("correction=${KbSettings.getCorrectionLevel(ctx).id} ")
            append("whisper=${KbSettings.getWhisperSetting(ctx) == WhisperSetting.ON} ")
            append("wordDelete=${KbSettings.isWordDeleteEnabled(ctx)} ")
            append("clipboard=${KbSettings.isClipboardHistoryEnabled(ctx)}\n")
            append("autocorrect=${prefs.getBoolean(Settings.PREF_AUTO_CORRECTION, Defaults.PREF_AUTO_CORRECTION)} ")
            append("suggestions=${prefs.getBoolean(Settings.PREF_SHOW_SUGGESTIONS, Defaults.PREF_SHOW_SUGGESTIONS)} ")
            append("doubleSpacePeriod=${prefs.getBoolean(Settings.PREF_KEY_USE_DOUBLE_SPACE_PERIOD, Defaults.PREF_KEY_USE_DOUBLE_SPACE_PERIOD)}\n")
            append("micPermission=$mic ")
            append("tinyasrReady=${Packs.isReady(ctx, Packs.byId(Packs.ID_TINYASR))} ")
            append("shenavaReady=${Packs.isReady(ctx, Packs.byId(Packs.ID_SHENAVA))}\n")
        }
        return ErrLog.fullText(ctx, status)
    }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use {
                    it.write(reportText().toByteArray(Charsets.UTF_8))
                }
                Toast.makeText(ctx, "لاگ ذخیره شد ✅", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(ctx, "ذخیره ناموفق بود", Toast.LENGTH_SHORT).show()
            }
        }
    }

    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = "📋 لاگ زنده صدای من",
        settings = emptyList(),
    ) {
        Scaffold(contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) { innerPadding ->
            Column(
                Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 16.dp)
            ) {
                Text(
                    "رویدادهای دیکته، موتور، دانلود مدل، خطاها و وضعیت تنظیمات — هر ثانیه تازه می‌شود. " +
                        "متن کلیپ‌بورد و متن دیکته‌شده هرگز در لاگ نمی‌آید.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
                Row(Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("sedatype-log", reportText()))
                            Toast.makeText(ctx, "لاگ کپی شد ✅", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("📋 کپی") }
                    Spacer(Modifier.size(8.dp))
                    Button(
                        onClick = { saveLauncher.launch("sedatype-log.txt") },
                        modifier = Modifier.weight(1f)
                    ) { Text("💾 ذخیره فایل") }
                    Spacer(Modifier.size(8.dp))
                    Button(
                        onClick = {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, reportText())
                            }
                            ctx.startActivity(Intent.createChooser(send, "اشتراک‌گذاری لاگ"))
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("📤 اشتراک") }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        ErrLog.clear(ctx)
                        ErrLog.log(ctx, "log", "log cleared by user")
                        lines = ErrLog.recent(ctx, 300)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("🗑 پاک‌کردن لاگ") }
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier.fillMaxWidth().weight(1f)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0xFF0B1220), Color(0xFF071A3A))
                            ),
                            RoundedCornerShape(16.dp)
                        )
                        .padding(12.dp)
                ) {
                    if (lines.isEmpty()) {
                        Text(
                            "هنوز رویدادی ثبت نشده — تایپ یا دیکته کن، اینجا زنده می‌بینی.",
                            color = Color(0xFF8CA3BF), fontSize = 13.sp
                        )
                    } else {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                                items(lines) { line ->
                                    Text(
                                        line,
                                        color = Color(0xFFE8EEF7),
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Normal,
                                        modifier = Modifier.padding(vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
