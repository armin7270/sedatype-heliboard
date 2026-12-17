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
    // Identity of the field the running session belongs to, captured
    // at start. A final may only be append-committed (guard fallback)
    // into this same field; a different target field drops it safely.
    private var sessionFieldKey: String? = null
    private var statusView: TextView? = null
    private var micView: TextView? = null
    private var whisperView: TextView? = null
    private var waveView: WaveformView? = null
    private var chipView: TextView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    // Armed when a voice session ends; the first manual key after
    // it is logged once (positions/state only, never text) so the
    // device log shows manual typing resuming on a clean field.
    private var manualKeysToLog = 0
    private var lastManualKeyAtMs = 0L
    private var deleteStreak = 0

    /**
     * 0.3.6: called from LatinIME.onEvent BEFORE InputLogic sees
     * the key. The panel is a bottom overlay covering the space
     * row; if it is still open while idle, close it first so the
     * space/language/delete keys are reachable again. Diagnostic:
     * kind of the first manual keys after a session (space/zwnj/
     * delete/char/cursor — never text) plus panel state.
     */
    fun onManualKey(ime: LatinIME, codePoint: Int = 0, keyCode: Int = 0) {
        val wasOpen = panel != null
        if (ManualTypingGuard.closePanelOnManualKey(wasOpen, isDictating())) {
            closePanelOverlay(ime, "manual-key")
        }
        // 0.3.7 diagnostic (kinds/timing only, never text): dt between
        // keys and delete streaks show repeat-delete / long-press /
        // accidental-swipe patterns the 0.3.6 log could not explain.
        val kind = ManualTypingGuard.keyKind(codePoint, keyCode)
        val now = System.currentTimeMillis()
        val dtMs = if (lastManualKeyAtMs == 0L) -1 else now - lastManualKeyAtMs
        lastManualKeyAtMs = now
        deleteStreak = if (kind == "delete" || kind == "delete-word") deleteStreak + 1 else 0
        if (manualKeysToLog > 0) {
            manualKeysToLog--
            ErrLog.log(ime, "voice",
                "manual-key kind=$kind dtMs=$dtMs deleteStreak=$deleteStreak " +
                "panelOpen=$wasOpen dictating=${isDictating()} " +
                "finalDelivered=${delivery.finalDelivered} " +
                "closedAfterSend=${delivery.closedAfterSend}")
        }
    }

    /** Remove the bottom overlay so the full keyboard is exposed. */
    private fun closePanelOverlay(ime: LatinIME, reason: String) {
        val p = panel ?: return
        (p.parent as? ViewGroup)?.removeView(p)
        panel = null
        statusView = null
        micView = null
        whisperView = null
        waveView = null
        chipView = null
        ErrLog.log(ime, "voice", "panel-closed reason=$reason")
    }

    /**
     * 0.3.5 manual-typing separation: after any voice session end,
     * finish the composing span in the editor and reset InputLogic
     * state (voice writes bypass it, so it goes stale and manual
     * typing then deletes/adds on its own — Armin's 0.3.4 report).
     */
    private fun cleanComposingForManualTyping(ime: LatinIME, reason: String) {
        runCatching { ime.currentInputConnection?.finishComposingText() }
        runCatching { ime.sedaVoiceSessionEnded() }
        manualKeysToLog = 120
        ErrLog.log(ime, "voice",
            "manual-typing-reset reason=$reason composing=clean")
        // 0.3.6 root fix: the overlay covered the space row after
        // the session ended and manual spaces were lost (17 Dec
        // log + «قاطیدمیکنه احساسذمیکنم»). Session end closes it;
        // the mic key reopens it for the next dictation.
        if (ManualTypingGuard.closePanelOnSessionEnd()) {
            closePanelOverlay(ime, reason)
        }
    }

    fun isShowing(): Boolean = panel != null

    /** True while a dictation session owns the editor text. */
    fun isDictating(): Boolean = listening || accepting

    /**
     * 0.3.4: the user sent the message mid-dictation (the app
     * cleared the field under the live session). Close the session
     * safely right here: delivery refuses every late partial/final
     * of this session, the engine is cancelled, and pressing stop
     * afterwards cannot bring the sent text back.
     */
    fun onSelectionChanged(
        ime: LatinIME,
        newSelStart: Int,
        newSelEnd: Int,
        composingSpanStart: Int,
        composingSpanEnd: Int,
    ) {
        if (!isDictating()) return
        if (!SendClose.isSendClear(
                delivery.displayedText.length,
                newSelStart, newSelEnd, composingSpanStart, composingSpanEnd,
            )
        ) {
            // Diagnostic (0.3.5): a collapse to selection 0 that did
            // not match send-clear is exactly what the next device
            // log must show — positions only, never text.
            if (newSelStart == 0 && delivery.displayedText.isNotEmpty()) {
                ErrLog.log(ime, "voice",
                    "selection-collapse displayedChars=${delivery.displayedText.length} " +
                    "sel=$newSelStart..$newSelEnd " +
                    "composing=$composingSpanStart..$composingSpanEnd " +
                    "action=not-send-clear")
            }
            return
        }
        ErrLog.log(ime, "voice",
            "send-close displayedChars=${delivery.displayedText.length} " +
            "action=close-session drop-late-final")
        delivery.closeAfterSend()
        accepting = false
        listening = false
        stopRequested = false
        currentSessionId = 0L
        runCatching { engine?.stopListening(DictationStopReason.CANCEL) }
        cleanComposingForManualTyping(ime, "send-close")
        resetMic()
        statusView?.text = "پیام ارسال شد؛ ضبط بسته شد ✅"
    }

    fun show(ime: LatinIME) {
        if (panel != null) {
            // Mic key again while the panel is open but idle: start
            // dictation right away (same auto-start as first open).
            autoStart(ime)
            return
        }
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
        // Stepped delete (0.3.9): tap = one grapheme, hold = char
        // steps then one word step per 280 ms (DeleteSteps).
        val deleteBtn = TextView(ctx).apply {
            this.text = "⌫ پاک‌کردن"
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
        BackspaceRepeater(mainHandler, { word -> deleteOneStep(ime, word) },
            log = { ErrLog.log(ime, "delete", it) }).attachTo(deleteBtn)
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
        // 0.3.2 (Armin's request): the keyboard mic key starts
        // recording/dictation immediately — no separate start tap.
        // Guidance above stays when locked/not ready; the stop/cancel
        // button inside the panel is unchanged.
        autoStart(ime)
    }

    private fun autoStart(ime: LatinIME) {
        val decision = VoiceAutoStart.decide(
            sensitiveField = isSensitiveField(ime),
            micPermission = hasMicPermission(ime),
            modelsReady = modelsReady(ime),
            alreadyListening = listening,
            finalInFlight = accepting,
        )
        if (decision == VoiceAutoStart.Decision.START) {
            ErrLog.log(ime, "voice", "auto-start source=mic-key")
            toggleListening(ime)
        }
    }

    fun hide(ime: LatinIME) {
        if (listening || accepting) {
            stopRequested = true
            // 0.3.1 device-log fix: panel close / app switch / opening
            // the log or settings must NOT swallow spoken text. The
            // old code cleared the live partial here and then dropped
            // the engine final (accepting=false), so text the user
            // had just seen disappeared. Now the displayed text is
            // committed exactly once right here; the engine is then
            // cancelled so its late final cannot write twice. If
            // nothing is displayed yet, keep accepting so the engine
            // final (words not shown yet) still commits on arrival.
            val displayed = delivery.displayedText
            val snapshot = delivery.lastNonEmptySnapshot
            if ((displayed.isNotEmpty() || snapshot.isNotEmpty()) &&
                !delivery.finalDelivered
            ) {
                // planFinal("") substitutes the last non-empty
                // snapshot (0.3.2): an empty revision/final must
                // never erase text the user already saw.
                val plan = delivery.planFinal(displayed)
                val committed = plan != null && execute(ime, plan)
                ErrLog.log(ime, "voice",
                    "final-delivery reason=APP_SWITCH committed=$committed " +
                    "chars=${plan?.newText?.length ?: 0} " +
                    "source=${if (displayed.isEmpty()) "last-snapshot" else "panel-hide"}")
                accepting = false
                currentSessionId = 0L
                runCatching { engine?.stopListening(DictationStopReason.CANCEL) }
                cleanComposingForManualTyping(ime, "panel-hide")
            } else if (listening) {
                ErrLog.log(ime, "voice",
                    "final-delivery reason=APP_SWITCH committed=pending " +
                    "chars=0 source=panel-hide-await-final")
                runCatching { engine?.stopListening(DictationStopReason.APP_SWITCH) }
            }
            listening = false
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
        // accepting stays true only while an APP_SWITCH final with
        // not-yet-displayed words is still in flight (see above).
    }

    private fun fieldKey(ime: LatinIME): String? {
        val info = ime.currentInputEditorInfo ?: return null
        return "${info.packageName}|${info.fieldId}|${info.inputType}"
    }

    private fun hasMicPermission(ime: LatinIME): Boolean =
        ContextCompat.checkSelfPermission(ime, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun modelsReady(ime: LatinIME): Boolean =
        ModelStore.isDownloaded(ime)

    /** Password / banking-PIN fields never accept dictation. */
    private fun isSensitiveField(ime: LatinIME): Boolean {
        val inputType = ime.currentInputEditorInfo?.inputType ?: return true // fail-closed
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
        if (accepting) {
            // A final from the previous session is still in flight;
            // starting now would reset delivery and lose it.
            statusView?.text = "در حال پردازش نهایی…"
            return
        }
        val e = engine ?: DictationEngine(ime).also { engine = it }
        stopRequested = false
        accepting = true
        listening = true
        delivery.reset()
        currentSessionId = 0L
        sessionFieldKey = fieldKey(ime)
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
            if (event.sessionId != currentSessionId) {
                // Late partial/final of a closed session: dropped,
                // never writes — logged so the device log proves it
                // (0.3.4 log session 12 partials after final).
                ErrLog.log(ime, "voice",
                    "late-event-dropped kind=${event.javaClass.simpleName} " +
                    "session=${event.sessionId} current=$currentSessionId")
                return@post
            }
            when (event) {
                is DictationEvent.Partial -> onLiveText(ime, event.text)
                is DictationEvent.Revised -> onLiveText(ime, event.text)
                is DictationEvent.Committed -> Unit // display follows Partial/Revised
                is DictationEvent.Final -> {
                    if (!accepting) {
                        ErrLog.log(ime, "voice",
                            "final-delivery reason=${event.reason} committed=false " +
                            "chars=${event.text.length} source=dropped-not-accepting")
                        return@post
                    }
                    accepting = false
                    listening = false
                    // Empty engine final (e.g. LangLock filtered a
                    // Latin-only revision to "") commits the last
                    // non-empty snapshot instead of erasing it. A
                    // final SHORTER than the displayed text (only
                    // the committed prefix, tail missing) keeps the
                    // fuller displayed text (planFinal, 0.3.4).
                    val plan = delivery.planFinal(event.text)
                    if (plan?.keptDisplayedOverShorterFinal == true) {
                        ErrLog.log(ime, "voice",
                            "final-shorter keep-displayed " +
                            "displayedChars=${plan.newText.length} " +
                            "finalChars=${plan.engineFinalChars}")
                    }
                    // Append-rescue only for APP_SWITCH finals; a
                    // BUTTON/SILENCE final with the text gone means
                    // sent/cleared — never put it back (0.3.4).
                    val delivered = plan != null && execute(
                        ime, plan,
                        appendFinalAllowed =
                            event.reason == DictationStopReason.APP_SWITCH,
                    )
                    val fromSnapshot = event.text.isEmpty() &&
                        (plan?.newText?.isNotEmpty() == true)
                    ErrLog.log(ime, "voice",
                        "final-delivery reason=${event.reason} committed=$delivered " +
                        "chars=${plan?.newText?.length ?: 0} " +
                        "source=${when {
                            fromSnapshot -> "last-snapshot final-empty"
                            plan?.keptDisplayedOverShorterFinal == true ->
                                "keep-displayed final-shorter"
                            else -> "engine-final"
                        }}")
                    cleanComposingForManualTyping(ime, "final-${event.reason}")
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
                    // Only an explicit cancel clears the live partial.
                    // Any other close with displayed text commits it
                    // once instead of swallowing what was spoken.
                    val displayed = delivery.displayedText
                    if (event.reason != DictationStopReason.CANCEL &&
                        (displayed.isNotEmpty() ||
                            delivery.lastNonEmptySnapshot.isNotEmpty()) &&
                        !delivery.finalDelivered
                    ) {
                        val plan = delivery.planFinal(displayed)
                        val committed = plan != null && execute(ime, plan)
                        ErrLog.log(ime, "voice",
                            "final-delivery reason=${event.reason} committed=$committed " +
                            "chars=${plan?.newText?.length ?: 0} " +
                            "source=${if (displayed.isEmpty()) "last-snapshot" else "error-close"}")
                    } else {
                        delivery.planClear()?.let { execute(ime, it) }
                    }
                    cleanComposingForManualTyping(ime, "error-${event.reason}")
                    resetMic()
                    // Empty app-switch close is silent; real errors speak.
                    // 0.3.8 audit: panel already closed above, so the
                    // status view is null — use a toast the user sees.
                    if (event.reason != DictationStopReason.APP_SWITCH &&
                        event.reason != DictationStopReason.CANCEL &&
                        event.message.isNotEmpty()
                    ) {
                        android.widget.Toast.makeText(
                            ime, event.message, android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                    ErrLog.log(ime, "ime", "voice error reason=${event.reason}: ${event.message}")
                }
            }
        } }

        private fun onLiveText(ime: LatinIME, text: String) {
            if (!accepting || !listening) {
                ErrLog.log(ime, "voice",
                    "late-partial-dropped chars=${text.length} " +
                    "accepting=$accepting listening=$listening")
                return
            }
            if (text.isEmpty() && delivery.displayedText.isNotEmpty()) {
                // 0.3.2: empty revision (LangLock filtered a
                // Latin-only hypothesis to "") must not clear the
                // text already shown; keep the snapshot on screen.
                ErrLog.log(ime, "voice",
                    "delivery guard kind=PARTIAL " +
                    "oldChars=${delivery.displayedText.length} newChars=0 " +
                    "action=keep-snapshot")
                return
            }
            val plan = delivery.planPartial(text)
            if (plan != null && !execute(ime, plan)) {
                // The displayed text is no longer provably in the
                // field (sent/cleared mid-recording, or user edit).
                // Close the session safely: no late partial/final of
                // this session writes anything, so sent text cannot
                // come back through an APP_SWITCH append (0.3.5).
                ErrLog.log(ime, "voice",
                    "delivery-failed-close displayedChars=${delivery.displayedText.length} " +
                    "action=close-session drop-late-final")
                delivery.closeAfterSend()
                accepting = false
                listening = false
                stopRequested = false
                currentSessionId = 0L
                runCatching { engine?.stopListening(DictationStopReason.CANCEL) }
                cleanComposingForManualTyping(ime, "delivery-failed")
                resetMic()
                statusView?.text = "متن در ویرایشگر تغییر کرد؛ ضبط بسته شد"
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

    /**
     * Execute one exact-replacement plan, with the 0.3.1 guard
     * fallback for finals: when the app switch already finished/
     * cleared the composing span (nothing before the cursor) but the
     * target is still the session's own field, the final is
     * append-committed exactly once instead of being skipped and
     * lost. A different field, a sensitive field, or old text still
     * sitting after the cursor drops the write with a clear log line.
     * Partials never append blindly.
     */
    private fun execute(
        ime: LatinIME,
        plan: VoiceTextDelivery.Plan,
        appendFinalAllowed: Boolean = true,
    ): Boolean {
        val ic = ime.currentInputConnection ?: run {
            ErrLog.log(ime, "voice",
                "delivery guard kind=${plan.kind} oldChars=${plan.oldText.length} " +
                "newChars=${plan.newText.length} action=drop-no-input-connection")
            return false
        }
        val before = if (plan.oldText.isEmpty()) "" else runCatching {
            ic.getTextBeforeCursor(plan.oldText.length, 0)?.toString()
        }.getOrNull()
        val after = runCatching {
            ic.getTextAfterCursor(maxOf(plan.oldText.length, plan.newText.length), 0)?.toString()
        }.getOrNull()
        val sameField = sessionFieldKey == fieldKey(ime)
        val action = DeliveryGuard.decide(
            kind = plan.kind,
            oldText = plan.oldText,
            newText = plan.newText,
            before = before,
            after = after,
            sameField = sameField,
            sensitive = isSensitiveField(ime),
            appendFinalAllowed = appendFinalAllowed,
        )
        if (action != DeliveryGuard.Action.EXACT_REPLACE &&
            action != DeliveryGuard.Action.APPEND_FINAL
        ) {
            ErrLog.log(ime, "voice",
                "delivery guard kind=${plan.kind} oldChars=${plan.oldText.length} " +
                "newChars=${plan.newText.length} beforeChars=${before?.length ?: -1} " +
                "sameField=$sameField action=${action.name.lowercase()}")
            return false
        }
        val ok = runCatching {
            ic.beginBatchEdit()
            try {
                if (action == DeliveryGuard.Action.EXACT_REPLACE &&
                    plan.oldText.isNotEmpty()
                ) {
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
                "newChars=${plan.newText.length} commit=${plan.commit} " +
                "action=${action.name.lowercase()}")
        } else {
            ErrLog.log(ime, "voice",
                "delivery failed kind=${plan.kind} newChars=${plan.newText.length} " +
                "action=${action.name.lowercase()}")
        }
        return ok
    }

    /** One whole word per tap (ZWNJ word = one unit, attached punctuation goes too). */
    /**
     * One stepped delete (0.3.9): [word]=false deletes exactly one
     * grapheme, [word]=true exactly one word step (word OR space
     * run OR punctuation run — DeleteSteps.wordStepLength, ZWNJ
     * inside «نمی‌کنم» keeps it one unit).
     */
    fun deleteOneStep(ime: LatinIME, word: Boolean) {
        val ic = ime.currentInputConnection ?: return
        fun stepLength(text: String): Int = if (word) {
            DeleteSteps.wordStepLength(text)
        } else {
            // One grapheme: surrogate pair and combining marks
            // stay with their base char.
            var len = 1
            if (text.length >= 2 && text[text.length - 1].isLowSurrogate() &&
                text[text.length - 2].isHighSurrogate()
            ) len = 2
            while (text.length > len) {
                val type = Character.getType(text[text.length - len])
                if (type == Character.NON_SPACING_MARK.toInt() ||
                    type == Character.ENCLOSING_MARK.toInt()
                ) len++ else break
            }
            len
        }
        // Live partial first: shrink it via the same
        // exact-replacement delivery (never blind append/delete).
        if (!delivery.finalDelivered && delivery.displayedText.isNotEmpty()) {
            val cur = delivery.displayedText
            val trimmed = cur.dropLast(stepLength(cur))
            // User's own edit: may shrink to "" and moves the
            // snapshot, so the deleted text cannot come back.
            val plan = delivery.planUserEdit(trimmed)
            if (plan == null || execute(ime, plan)) {
                // Recycle the engine segment keeping the trimmed text
                // as frozen prefix, or the next cumulative partial
                // would resurrect the deleted text.
                if (listening) engine?.restartSegmentKeeping(trimmed)
            }
            return
        }
        val before = runCatching { ic.getTextBeforeCursor(200, 0)?.toString() }
            .getOrNull() ?: return
        if (before.isEmpty()) return
        val count = stepLength(before)
        if (count > 0) runCatching { ic.deleteSurroundingText(count, 0) }
    }
}
