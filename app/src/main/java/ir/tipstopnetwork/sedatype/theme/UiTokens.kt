package ir.tipstopnetwork.sedatype.theme

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface

/**
 * TipsTopNetwork UI design system (skill tipstopnetwork_ui,
 * extracted 2026-12-11 from the real Android app code Armin
 * loves). Exact tokens — never invent others. "Glass" in the
 * app code = solid surface + 1dp hairline border + layered
 * soft shadow + subtle vertical surface gradient + radial
 * accent glow behind hero. No backdrop blur, no rainbow mesh,
 * never childish. Applied together with the brand skill
 * (ice peak + wordmark C). No VPN functional elements copied.
 */
data class UiPalette(
    val bg: Int,
    val surface: Int,
    val text: Int,
    val muted: Int,
    val accent: Int,
    val connected: Int,
    val connecting: Int,
    val error: Int,
    val cardBorder: Int,
    val divider: Int
)

object UiTokens {
    val Dark = UiPalette(
        bg = Color.parseColor("#0B1220"),
        surface = Color.parseColor("#131C2E"),
        text = Color.parseColor("#E8EEF7"),
        muted = Color.parseColor("#8CA3BF"),
        accent = Color.parseColor("#2196F3"),
        connected = Color.parseColor("#22C55E"),
        connecting = Color.parseColor("#F59E0B"),
        error = Color.parseColor("#FF3344"),
        cardBorder = Color.argb(26, 255, 255, 255), // white 10%
        divider = Color.argb(20, 255, 255, 255)     // white 8%
    )

    val Light = UiPalette(
        bg = Color.parseColor("#F6F8FB"),
        surface = Color.parseColor("#FFFFFF"),
        text = Color.parseColor("#0E1A2B"),
        muted = Color.parseColor("#5B718C"),
        accent = Color.parseColor("#2196F3"),
        connected = Color.parseColor("#16A34A"),
        connecting = Color.parseColor("#F59E0B"),
        error = Color.parseColor("#FF3344"),
        cardBorder = Color.argb(20, 14, 26, 43),    // #0E1A2B 8%
        divider = Color.argb(15, 14, 26, 43)        // #0E1A2B 6%
    )

    @Volatile private var vazirRegular: Typeface? = null
    @Volatile private var vazirBold: Typeface? = null

    /** Vazirmatn UI FD for Persian text (OFL 1.1, bundled assets). */
    fun vazirmatn(ctx: Context, bold: Boolean): Typeface {
        val cached = if (bold) vazirBold else vazirRegular
        cached?.let { return it }
        val tf = try {
            Typeface.createFromAsset(
                ctx.assets,
                if (bold) "vazirmatn_bold.ttf" else "vazirmatn_regular.ttf"
            )
        } catch (t: Throwable) {
            Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
        }
        if (bold) vazirBold = tf else vazirRegular = tf
        return tf
    }
}
