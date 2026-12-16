// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.ime

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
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
import ir.tipstopnetwork.sedatype.speech.DictationEngine
import ir.tipstopnetwork.sedatype.speech.DictationEvent
import ir.tipstopnetwork.sedatype.speech.DictationStopReason
import ir.tipstopnetwork.sedatype.speech.ErrLog
import ir.tipstopnetwork.sedatype.speech.ModelStore
import ir.tipstopnetwork.sedatype.speech.SensitiveField
import ir.tipstopnetwork.sedatype.speech.SpeechEngine
import ir.tipstopnetwork.sedatype.theme.PeakMarkView

/**
 * «پنل صدای من» — Persian offline voice-typing panel for the HeliBoard
 * fork (stage 3). Opened from the toolbar voice key instead of switching
 * to a shortcut IME. Dictation is Persian-only (LangLock inside the
 * engine); manual English typing is unaffected.
 *
 * Text delivery follows the single dictation contract: Partial/Revised
 * events replace the composing text exactly, Final commits exactly
 * once and is never rewritten afterwards (no second engine, no
 * post-final replacement). Dictation is locked in password/banking
 * fields.
 */
object SedaVoicePanel {

    private var panel: View? = null
    private var engine: DictationEngine? = null
    private var listening = false
    private var accepting = false
    private var stopRequested = false
    private val delivery = VoiceTextDelivery()
    private var currentSessionId: Long = 0L
    private var statusView: TextView? = null
    private var micView: TextView? = null
    private var whisperView: TextView? = null
    private var waveView: WaveformView? = null
    private var chipView: TextView? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isShowing(): Boolean = panel != null

    /** True while a dictation session owns the editor text. */
    fun isDictating(): Boolean = listening || accepting

    fun show(ime: LatinIME) {
        if (panel != null) return
        ErrLog.log(ime, "voice", "voice panel opened (mic key)")
        val decor = ime.window?.window?.decorView as? ViewGroup ?: return
        val ctx = ime
        // Approved design: panel follows the control-center theme
        // choice (system/dark/light), full light mode included.
        val dark = KbSettings.isDark(ctx)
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

        // Live brand waveform (blue -> cyan) + engine chips, as approved.
        val wave = WaveformView(
            ctx, 0xFF2196F3.toInt(), 0xFF22D3EE.toInt(),
            if (dark) 0x332196F3 else 0x222196F3
        )
        waveView = wave
        root.addView(wave, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 44.dp()).apply {
            topMargin = 10.dp()
        })
        val chip = TextView(ctx).apply {
            this.text = "tinyasr زنده  •  آفلاین روی گوشی  •  فقط فارسی"
            textSize = 12.5f
            setTextColor(muted)
            gravity = Gravity.CENTER
            setPadding(14.dp(), 7.dp(), 14.dp(), 7.dp())
            background = GradientDrawable().apply {
                cornerRadius = 50.dp().toFloat()
                setColor(if (dark) 0x242196F3 else 0x1F2196F3)
                setStroke(1, 0x662196F3)
            }
        }
        chipView = chip
        root.addView(chip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = 8.dp() })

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
        if (engine == null) engine = DictationEngine(ctx)
        if (isSensitiveField(ime)) {
            status.text = "در فیلد رمز و بانکی دیکته قفل است 🔒"
        } else if (!modelsReady(ime)) {
            status.text = "مدل صدا هنوز دانلود نشده است — از «مرکز کنترل» دانلودش کن"
        } else if (!hasMicPermission(ime)) {
            status.text = "مجوز میکروفون لازم است — از «مرکز کنترل» مجوز بده"
        }
    }

    fun hide(ime: LatinIME) {
        if (listening) {
            stopRequested = true
            // App switch / panel close: cancel — remove the live
            // partial, commit nothing, session closes cleanly.
            delivery.planClear()?.let { execute(ime, it) }
            runCatching { engine?.stopListening(DictationStopReason.APP_SWITCH) }
        }
        val p = panel ?: return
        (p.parent as? ViewGroup)?.removeView(p)
        panel = null
        statusView = null
        micView = null
        whisperView = null
        waveView = null
        chipView = null
        listening = false
        accepting = false
    }

    private fun hasMicPermission(ime: LatinIME): Boolean =
        ContextCompat.checkSelfPermission(ime, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun modelsReady(ime: LatinIME): Boolean =
        ModelStore.isDownloaded(ime)

    /** Password / banking-PIN fields never accept dictation. */
    private fun isSensitiveField(ime: LatinIME): Boolean {
        val inputType = ime.currentInputEditorInfo?.inputType ?: return false
        return SensitiveField.isSensitive(inputType)
    }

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
            runCatching { engine?.stopListening(DictationStopReason.BUTTON) }
            return
        }
        if (isSensitiveField(ime)) {
            statusView?.text = "در فیلد رمز و بانکی دیکته قفل است 🔒"
            return
        }
        if (!hasMicPermission(ime) || !modelsReady(ime)) {
            openSettings(ime)
            return
        }
        val e = engine ?: DictationEngine(ime).also { engine = it }
        stopRequested = false
        accepting = true
        listening = true
        delivery.reset()
        currentSessionId = 0L
        whisperView?.visibility = View.GONE
        waveView?.listening = true
        chipView?.text = "● در حال شنیدن — فقط فارسی"
        micView?.text = "⏹"
        micView?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFFFF3344.toInt())
        }
        statusView?.text = "در حال گوش‌دادن… فارسی صحبت کن"
        // Persian-only, offline dictation (single contract).
        currentSessionId = e.startListening(listener(ime))
    }

    private fun listener(ime: LatinIME) = object : SpeechEngine.Listener {
        override fun onEvent(event: DictationEvent) { mainHandler.post {
            // Stale-session guard: a late event from a dead session
            // must never write into the editor. The id is locked in
            // at start, before any event can arrive.
            if (event.sessionId != currentSessionId) return@post
            when (event) {
                is DictationEvent.Partial -> onLiveText(ime, event.text)
                is DictationEvent.Revised -> onLiveText(ime, event.text)
                is DictationEvent.Committed -> Unit // display follows Partial/Revised
                is DictationEvent.Final -> {
                    if (!accepting) return@post
                    accepting = false
                    listening = false
                    val plan = delivery.planFinal(event.text)
                    val delivered = plan == null || execute(ime, plan)
                    resetMic()
                    statusView?.text = if (delivered) {
                        "متن وارد شد ✅"
                    } else {
                        "متن در ویرایشگر تغییر کرد؛ متن تکراری وارد نشد"
                    }
                    stopRequested = false
                }
                is DictationEvent.Error -> {
                    accepting = false
                    listening = false
                    delivery.planClear()?.let { execute(ime, it) }
                    resetMic()
                    // App-switch cancel is silent; real errors speak.
                    if (event.reason != DictationStopReason.APP_SWITCH) {
                        statusView?.text = event.message
                    }
                    ErrLog.log(ime, "ime", "voice error reason=${event.reason}: ${event.message}")
                }
            }
        } }

        private fun onLiveText(ime: LatinIME, text: String) {
            if (!accepting || !listening) return
            val plan = delivery.planPartial(text)
            if (plan != null && !execute(ime, plan)) {
                statusView?.text = "متن در ویرایشگر تغییر کرد؛ برای جلوگیری از تکرار، دیکته متوقف شد"
                accepting = false
                listening = false
                runCatching { engine?.stopListening(DictationStopReason.APP_SWITCH) }
                return
            }
            if (text.isNotBlank()) statusView?.text = text.take(120)
        }

        override fun onStateChanged(state: SpeechEngine.State) {}
        override fun onWhisperModeChanged(active: Boolean) { mainHandler.post {
            whisperView?.visibility = if (active) View.VISIBLE else View.GONE
        } }
    }

    private fun resetMic() {
        waveView?.listening = false
        chipView?.text = "tinyasr زنده  •  آفلاین روی گوشی  •  فقط فارسی"
        micView?.text = "🎤"
        micView?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF2196F3.toInt())
        }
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

    /**
     * Execute one exact-replacement plan. The previously displayed
     * hypothesis must still be immediately before the cursor; otherwise
     * nothing is written (never append cumulative text blindly).
     */
    private fun execute(ime: LatinIME, plan: VoiceTextDelivery.Plan): Boolean {
        val ic = ime.currentInputConnection ?: return false
        if (plan.oldText.isNotEmpty()) {
            val before = runCatching {
                ic.getTextBeforeCursor(plan.oldText.length, 0)?.toString()
            }.getOrNull()
            if (before == null || before.length != plan.oldText.length ||
                fold(before) != fold(plan.oldText)) {
                ErrLog.log(ime, "voice",
                    "delivery guard kind=${plan.kind} oldChars=${plan.oldText.length} " +
                    "newChars=${plan.newText.length} beforeChars=${before?.length ?: -1} action=skip-append")
                return false
            }
        }
        val ok = runCatching {
            ic.beginBatchEdit()
            try {
                if (plan.oldText.isNotEmpty()) {
                    ic.deleteSurroundingText(plan.oldText.length, 0)
                }
                when {
                    plan.newText.isNotEmpty() && plan.commit ->
                        ic.commitText(plan.newText, 1)
                    plan.newText.isNotEmpty() ->
                        ic.setComposingText(plan.newText, 1)
                    else -> {
                        ic.setComposingText("", 1)
                        ic.finishComposingText()
                    }
                }
            } finally {
                ic.endBatchEdit()
            }
        }.isSuccess
        if (ok) {
            delivery.confirm(plan)
            ErrLog.log(ime, "voice",
                "delivery kind=${plan.kind} oldChars=${plan.oldText.length} " +
                "newChars=${plan.newText.length} commit=${plan.commit}")
        } else {
            ErrLog.log(ime, "voice", "delivery failed kind=${plan.kind} newChars=${plan.newText.length}")
        }
        return ok
    }

    /** One whole word per tap (ZWNJ word = one unit, attached punctuation goes too). */
    fun deleteOneWord(ime: LatinIME) {
        val ic = ime.currentInputConnection ?: return
        // Live partial first: remove exactly one word from it via the
        // same exact-replacement delivery (never blind append/delete).
        if (!delivery.finalDelivered && delivery.displayedText.isNotEmpty()) {
            val cur = delivery.displayedText
            var i = cur.length
            while (i > 0 && cur[i - 1] == ' ') i--
            while (i > 0 && cur[i - 1] in ".,!?؟،؛:…»\"')") i--
            while (i > 0 && cur[i - 1] != ' ' && cur[i - 1] != '\n') i--
            val trimmed = cur.substring(0, i).trimEnd()
            val plan = delivery.planPartial(trimmed)
            if (plan == null || execute(ime, plan)) {
                // Recycle the engine segment keeping the trimmed text
                // as frozen prefix, or the next cumulative partial
                // would resurrect the deleted word.
                if (listening) engine?.restartSegmentKeeping(trimmed)
            }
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
    }
}
