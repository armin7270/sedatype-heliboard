package ir.tipstopnetwork.sedatype.theme

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View

/**
 * TipsTopNetwork brand identity (Armin's brand law, 2026-12-11 —
 * skill tipstopnetwork_brand). The ONE logo for every project:
 * pale ice-blue double peak with soft cyan glow on dark blue,
 * exactly like the panel installer screenshot. Darker-blue peak
 * variants were rejected («اصلا شبیه این نیست») — never invent
 * another logo. Geometry/colors copied from brand/svg/logo-peak.svg:
 * small peak #9BE7FB→#35B6E9, big peak #FFFFFF→#C9EFFF,
 * glow #38BDF8, dark bg #0B2A5B→#071A3A.
 * Wordmark = model C white/blue premium (Archivo Black, OFL 1.1,
 * bundled as assets/archivo_black.ttf): TipsTop white, Network
 * blue gradient, red peak dot on the i.
 */
object Brand {
    val PEAK_SMALL_TOP: Int = Color.parseColor("#9BE7FB")
    val PEAK_SMALL_BOT: Int = Color.parseColor("#35B6E9")
    val PEAK_BIG_TOP: Int = Color.parseColor("#FFFFFF")
    val PEAK_BIG_BOT: Int = Color.parseColor("#C9EFFF")
    val GLOW: Int = Color.parseColor("#38BDF8")
    val BG_TOP: Int = Color.parseColor("#0B2A5B")
    val BG_BOT: Int = Color.parseColor("#071A3A")
    val ACCENT: Int = Color.parseColor("#2196F3")
    val RED_DOT: Int = Color.parseColor("#FF2D3F")

    @Volatile private var archivo: Typeface? = null

    /** Archivo Black from assets; falls back to bold sans, never crashes. */
    fun wordmarkTypeface(ctx: Context): Typeface {
        archivo?.let { return it }
        val tf = try {
            Typeface.createFromAsset(ctx.assets, "archivo_black.ttf")
        } catch (t: Throwable) {
            Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        archivo = tf
        return tf
    }

    /**
     * Draw the double peak inside the square (x, y, size) using the
     * exact logo-peak.svg geometry (viewBox 512: small polygon
     * 83.5,406 187,226 269.8,406 — big 200.8,406 283.6,106 428.5,406).
     */
    fun drawPeaks(c: Canvas, x: Float, y: Float, size: Float) {
        val s = size / 512f
        fun px(v: Float) = x + v * s
        fun py(v: Float) = y + v * s
        val small = Path().apply {
            moveTo(px(83.5f), py(406f)); lineTo(px(187f), py(226f))
            lineTo(px(269.8f), py(406f)); close()
        }
        val big = Path().apply {
            moveTo(px(200.8f), py(406f)); lineTo(px(283.6f), py(106f))
            lineTo(px(428.5f), py(406f)); close()
        }
        // Soft cyan glow (SVG feGaussianBlur stdDeviation 27 ≈ 0.053*size).
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = GLOW
            alpha = 190
            maskFilter = BlurMaskFilter(size * 0.055f, BlurMaskFilter.Blur.NORMAL)
        }
        c.drawPath(small, glowPaint)
        c.drawPath(big, glowPaint)
        val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, py(226f), 0f, py(406f),
                PEAK_SMALL_TOP, PEAK_SMALL_BOT, Shader.TileMode.CLAMP
            )
        }
        val bigPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, py(106f), 0f, py(406f),
                PEAK_BIG_TOP, PEAK_BIG_BOT, Shader.TileMode.CLAMP
            )
        }
        c.drawPath(small, smallPaint)
        c.drawPath(big, bigPaint)
    }

    /** Model-C wordmark width at [textSizePx], for centering. */
    fun wordmarkWidth(ctx: Context, textSizePx: Float): Float {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = wordmarkTypeface(ctx)
            textSize = textSizePx
        }
        return p.measureText("TipsTopNetwork")
    }

    /**
     * Draw the model-C wordmark with baseline at [baselineY], starting
     * at [x] (LTR always): TipsTop white, Network blue gradient,
     * red peak dot over the i.
     */
    fun drawWordmark(
        c: Canvas, ctx: Context, x: Float, baselineY: Float, textSizePx: Float
    ) {
        val tf = wordmarkTypeface(ctx)
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf; textSize = textSizePx; color = Color.WHITE
        }
        val wTipsTop = white.measureText("TipsTop")
        c.drawText("TipsTop", x, baselineY, white)
        val blue = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf; textSize = textSizePx
            shader = LinearGradient(
                x + wTipsTop, baselineY - textSizePx,
                x + wTipsTop, baselineY,
                Color.parseColor("#7DD3FC"), ACCENT, Shader.TileMode.CLAMP
            )
        }
        c.drawText("Network", x + wTipsTop, baselineY, blue)
        // Red peak dot on the i (second glyph of "TipsTop").
        val iCenter = x + white.measureText("T") + white.measureText("i") / 2f
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RED_DOT }
        c.drawCircle(
            iCenter, baselineY - textSizePx * 0.78f,
            textSizePx * 0.085f, dotPaint
        )
    }
}

/** Just the peak mark (header rows, about section). */
class PeakMarkView(ctx: Context) : View(ctx) {
    init { setLayerType(LAYER_TYPE_SOFTWARE, null) } // BlurMaskFilter glow
    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val size = minOf(width, height).toFloat()
        Brand.drawPeaks(c, (width - size) / 2f, (height - size) / 2f, size)
    }
}

/** Standalone model-C wordmark, sized by [textSizeDp]. */
class WordmarkView(ctx: Context, private val textSizeDp: Float = 15f) : View(ctx) {
    private val density = resources.displayMetrics.density
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = Brand.wordmarkWidth(context, textSizeDp * density).toInt() + 2
        val h = (textSizeDp * density * 1.35f).toInt()
        setMeasuredDimension(w, h)
    }
    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        Brand.drawWordmark(c, context, 1f, textSizeDp * density, textSizeDp * density)
    }
}

/**
 * Home header (v0.9.34 brand pass): dark-blue brand card
 * (#0B2A5B→#071A3A) with the ice peak at the RTL start side,
 * «صدای من» + subtitle, and the model-C wordmark under the title.
 * Inspiration/language only — no VPN functional elements.
 */
class BrandHeaderView(ctx: Context) : View(ctx) {
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = MeasureSpec.getSize(wSpec)
        setMeasuredDimension(w, dp(132f).toInt())
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, width.toFloat(), height.toFloat(),
                Brand.BG_TOP, Brand.BG_BOT, Shader.TileMode.CLAMP
            )
        }
        c.drawRoundRect(rect, dp(24f), dp(24f), bg)
        val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1f)
            color = Color.argb(110, 56, 189, 248) // #38BDF8 glow edge
        }
        c.drawRoundRect(rect, dp(24f), dp(24f), edge)

        // Peak at the RTL start (right side), vertically centered.
        val peakSize = dp(104f)
        val peakX = width - dp(14f) - peakSize
        Brand.drawPeaks(c, peakX, (height - peakSize) / 2f, peakSize)

        // Title + subtitle, right-aligned before the peak.
        val textRight = peakX - dp(14f)
        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = dp(30f)
            color = Color.WHITE
            textAlign = Paint.Align.RIGHT
        }
        c.drawText("صدای من", textRight, dp(52f), title)
        val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(13f)
            color = Color.argb(200, 201, 239, 255) // ice tint
            textAlign = Paint.Align.RIGHT
        }
        c.drawText("تایپ صوتی فارسی — آفلاین روی دستگاه", textRight, dp(78f), sub)

        // Model-C wordmark, LTR, under the subtitle (right-aligned block).
        val wmSize = dp(15f)
        val wmW = Brand.wordmarkWidth(context, wmSize)
        Brand.drawWordmark(c, context, textRight - wmW, dp(110f), wmSize)
    }
}
