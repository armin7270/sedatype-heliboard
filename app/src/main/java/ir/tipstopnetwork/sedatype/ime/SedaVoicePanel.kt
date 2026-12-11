// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.ime

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.settings.SettingsActivity
import ir.tipstopnetwork.sedatype.speech.ErrLog
import ir.tipstopnetwork.sedatype.speech.ModeSpeechEngine
import ir.tipstopnetwork.sedatype.speech.Packs
import ir.tipstopnetwork.sedatype.speech.SpeechEngine
import ir.tipstopnetwork.sedatype.theme.PeakMarkView

/**
 * «پنل صدای من» — Persian offline voice-typing panel for the HeliBoard
 * fork (stage 3). Opened from the toolbar voice key instead of switching
 * to a shortcut IME. Dictation is Persian-only (LangLock inside the
 * engine); manual English typing is unaffected.
 *
 * Text delivery mirrors the proven v0.9.37 surface: partials go to the
 * composing region, the final is committed, and the Shenava hybrid
 * replacement is applied only when the exact committed text is still
 * right before the cursor (user edits are never overwritten).
 */
object SedaVoicePanel {

    private var panel: View? = null
    private var engine: ModeSpeechEngine? = null
    private var listening = false
    private var accepting = false
    private var stopRequested = false
    private var lastPartial = ""
    private var lastFinalText = ""
    private var pendingReplacement: String? = null
    private var statusView: TextView? = null
    private var micView: TextView? = null
    private var whisperView: TextView? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isShowing(): Boolean = panel != null

    fun show(ime: LatinIME) {
        if (panel != null) return
        ErrLog.log(ime, "voice", "voice panel opened (mic key)")
        val decor = ime.window?.window?.decorView as? ViewGroup ?: return
        val ctx = ime
        val dark = (ctx.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bg = if (dark) 0xFF0B1220.toInt() else 0xFFF6F8FB.toInt()
        val surface = if (dark) 0xFF131C2E.toInt() else 0xFFFFFFFF.toInt()
        val text = if (dark) 0xFFE8EEF7.toInt() else 0xFF0E1A2B.toInt()
        val muted = if (dark) 0xFF8CA3BF.toInt() else 0xFF5B718C.toInt()
        val accent = 0xFF2196F3.toInt()
        val dp = ctx.resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(bg)
            setPadding(20.dp(), 14.dp(), 20.dp(), 18.dp())
            isClickable = true
        }
        // Header: brand peak + title + close
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(PeakMarkView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(34.dp(), 26.dp())
        })
        header.addView(TextView(ctx).apply {
            this.text = "صدای من — تایپ صوتی فارسی"
            textSize = 17f
            setTextColor(text)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = 10.dp() }
        })
        header.addView(TextView(ctx).apply {
            this.text = "بستن ✕"
            textSize = 15f
            setTextColor(accent)
            setPadding(12.dp(), 8.dp(), 12.dp(), 8.dp())
            setOnClickListener { hide(ime) }
        })
        root.addView(header)

        val status = TextView(ctx).apply {
            this.text = "روی میکروفون بزن و فارسی صحبت کن"
            textSize = 15f
            setTextColor(muted)
            gravity = Gravity.CENTER
            minLines = 2
            setPadding(8.dp(), 16.dp(), 8.dp(), 8.dp())
            background = GradientDrawable().apply {
                cornerRadius = 20.dp().toFloat()
                setColor(surface)
                setStroke(1, if (dark) 0x1AFFFFFF else 0x140E1A2B)
            }
        }
        statusView = status
        root.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val whisper = TextView(ctx).apply {
            this.text = "🤫 حالت نجوا روشن است"
            textSize = 13f
            setTextColor(0xFFF59E0B.toInt())
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, 8.dp(), 0, 0)
        }
        whisperView = whisper
        root.addView(whisper)

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 18.dp(), 0, 0)
        }
        // Word delete (Gboard-style, one word per tap, hold repeats)
        val deleteBtn = TextView(ctx).apply {
            this.text = "⌫ پاک‌کردن کلمه"
            textSize = 15f
            setTextColor(text)
            gravity = Gravity.CENTER
            setPadding(18.dp(), 14.dp(), 18.dp(), 14.dp())
            background = GradientDrawable().apply {
                cornerRadius = 50.dp().toFloat()
                setColor(surface)
                setStroke(1, if (dark) 0x1AFFFFFF else 0x140E1A2B)
            }
        }
        BackspaceRepeater(mainHandler, { deleteOneWord(ime) }).attachTo(deleteBtn)
        row.addView(deleteBtn)

        val mic = TextView(ctx).apply {
            this.text = "🎤"
            textSize = 30f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accent)
            }
            layoutParams = LinearLayout.LayoutParams(76.dp(), 76.dp())
                .apply { marginStart = 18.dp(); marginEnd = 18.dp() }
            setOnClickListener { toggleListening(ime) }
        }
        micView = mic
        row.addView(mic)

        val settingsBtn = TextView(ctx).apply {
            this.text = "مرکز کنترل"
            textSize = 15f
            setTextColor(text)
            gravity = Gravity.CENTER
            setPadding(18.dp(), 14.dp(), 18.dp(), 14.dp())
            background = GradientDrawable().apply {
                cornerRadius = 50.dp().toFloat()
                setColor(surface)
                setStroke(1, if (dark) 0x1AFFFFFF else 0x140E1A2B)
            }
            setOnClickListener { openSettings(ime) }
        }
        row.addView(settingsBtn)
        root.addView(row)

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM)
        decor.addView(root, lp)
        panel = root
        ErrLog.log(ctx, "ime", "voice panel opened (heli fork stage 3)")

        // Preload/warm: create engine early so model load overlaps UI.
        if (engine == null) engine = ModeSpeechEngine(ctx)
        if (!modelsReady(ime)) {
            status.text = "مدل‌های صدا هنوز دانلود نشده‌اند — از «مرکز کنترل» دانلودشان کن"
        } else if (!hasMicPermission(ime)) {
            status.text = "مجوز میکروفون لازم است — از «مرکز کنترل» مجوز بده"
        }
    }

    fun hide(ime: LatinIME) {
        if (listening) {
            stopRequested = true
            runCatching { engine?.stopListening() }
        }
        val p = panel ?: return
        (p.parent as? ViewGroup)?.removeView(p)
        panel = null
        statusView = null
        micView = null
        whisperView = null
        listening = false
        accepting = false
    }

    private fun hasMicPermission(ime: LatinIME): Boolean =
        ContextCompat.checkSelfPermission(ime, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun modelsReady(ime: LatinIME): Boolean =
        Packs.isReady(ime, Packs.byId(Packs.ID_TINYASR))

    private fun openSettings(ime: LatinIME) {
        hide(ime)
        runCatching {
            ime.startActivity(Intent(ime, SettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun toggleListening(ime: LatinIME) {
        if (listening) {
            stopRequested = true
            statusView?.text = "در حال پردازش نهایی…"
            runCatching { engine?.stopListening() }
            return
        }
        if (!hasMicPermission(ime) || !modelsReady(ime)) {
            openSettings(ime)
            return
        }
        val e = engine ?: ModeSpeechEngine(ime).also { engine = it }
        stopRequested = false
        accepting = true
        listening = true
        lastPartial = ""
        whisperView?.visibility = View.GONE
        micView?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF22C55E.toInt())
        }
        statusView?.text = "در حال گوش‌دادن… فارسی صحبت کن"
        // Persian-only dictation: english=false always (language lock).
        e.startListening(listener(ime), false)
    }

    private fun listener(ime: LatinIME) = object : SpeechEngine.Listener {
        override fun onPartialResult(text: String) { mainHandler.post {
            if (!accepting || !listening) return@post
            lastPartial = text
            runCatching { ime.currentInputConnection?.setComposingText(text, 1) }
            if (text.isNotBlank()) statusView?.text = text.take(120)
        } }
        override fun onFinalResult(text: String) { mainHandler.post {
            if (!accepting) return@post
            accepting = false
            listening = false
            lastPartial = ""
            runCatching { ime.currentInputConnection?.commitText(text, 1) }
            lastFinalText = text
            micView?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF2196F3.toInt())
            }
            statusView?.text = "متن وارد شد ✅"
            drainPendingReplacement(ime)
            if (stopRequested) {
                stopRequested = false
                // stay on panel so Shenava replacement can land; user closes manually
            }
        } }
        override fun onError(message: String) { mainHandler.post {
            accepting = false
            listening = false
            runCatching { ime.currentInputConnection?.finishComposingText() }
            micView?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF2196F3.toInt())
            }
            statusView?.text = message
            ErrLog.log(ime, "ime", "voice error: $message")
        } }
        override fun onStateChanged(state: SpeechEngine.State) {}
        override fun onSegmentReplacement(text: String) { mainHandler.post {
            if (text.isEmpty()) return@post
            if (listening || lastFinalText.isEmpty()) {
                pendingReplacement = text
            } else {
                applyReplacement(ime, text)
            }
        } }
        override fun onGuardRebaseline(text: String) { mainHandler.post {
            lastFinalText = text
        } }
        override fun onHybridProcessingChanged(processing: Boolean) { mainHandler.post {
            if (processing) statusView?.text = "در حال پردازش نهایی شنوا…"
            else if (statusView?.text?.toString() == "در حال پردازش نهایی شنوا…")
                statusView?.text = "متن وارد شد ✅"
        } }
        override fun onWhisperModeChanged(active: Boolean) { mainHandler.post {
            whisperView?.visibility = if (active) View.VISIBLE else View.GONE
        } }
    }

    private fun drainPendingReplacement(ime: LatinIME) {
        val p = pendingReplacement ?: return
        pendingReplacement = null
        applyReplacement(ime, p)
    }

    private fun fold(s: String): String = buildString(s.length) {
        for (ch in s) append(when (ch) {
            '‌', ' ' -> ' '
            'ي' -> 'ی'
            'ك' -> 'ک'
            'ة' -> 'ه'
            'ؤ' -> 'و'
            else -> ch
        })
    }

    private fun applyReplacement(ime: LatinIME, text: String) {
        val baseline = lastFinalText
        if (baseline.isEmpty() || text == baseline) return
        val ic = ime.currentInputConnection ?: return
        val before = runCatching {
            ic.getTextBeforeCursor(baseline.length, 0)?.toString()
        }.getOrNull() ?: return
        if (before.length != baseline.length || fold(before) != fold(baseline)) {
            ErrLog.log(ime, "ime", "replacement guard: baseline mismatch, kept user text")
            return
        }
        runCatching {
            ic.beginBatchEdit()
            ic.deleteSurroundingText(baseline.length, 0)
            ic.commitText(text, 1)
            ic.endBatchEdit()
        }
        lastFinalText = text
        ErrLog.log(ime, "ime", "replacement applied len=${text.length}")
    }

    /** One whole word per tap (ZWNJ word = one unit, attached punctuation goes too). */
    fun deleteOneWord(ime: LatinIME) {
        val ic = ime.currentInputConnection ?: return
        // Composing partial first: clear it as one unit.
        if (lastPartial.isNotEmpty()) {
            runCatching { ic.setComposingText("", 1); ic.finishComposingText() }
            lastPartial = ""
            return
        }
        val before = runCatching { ic.getTextBeforeCursor(200, 0)?.toString() }
            .getOrNull() ?: return
        if (before.isEmpty()) return
        var i = before.length
        // trailing spaces belong to the previous word
        while (i > 0 && before[i - 1] == ' ') i--
        // attached punctuation goes with the word
        while (i > 0 && before[i - 1] in ".,!?؟،؛:…»\"')") i--
        // the word itself (ZWNJ inside keeps it one unit; ZWNJ at cursor is a boundary)
        while (i > 0 && before[i - 1] != ' ' && before[i - 1] != '\n') i--
        val count = before.length - i
        if (count > 0) runCatching { ic.deleteSurroundingText(count, 0) }
        lastFinalText = ""
    }
}
