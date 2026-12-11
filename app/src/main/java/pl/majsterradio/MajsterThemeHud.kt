package pl.majsterradio

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.LinearLayout
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class K2049UiTheme {
    CRT_HUD,
    CLASSIC
}

object K2049HudPalette {
    const val BG_MAIN = "#050911"
    const val BG_PANEL = "#0A1320"
    const val BG_CARD = "#0B1523"
    const val BORDER_SUBTLE = "#1B3B56"
    const val ACCENT_AMBER = "#FF9800"
    const val ACCENT_AMBER_BRIGHT = "#FFB74D"
    const val ACCENT_CYAN = "#00DCEB"
    const val ACCENT_CYAN_SOFT = "#7DD3FC"
    const val TEXT_PRIMARY = "#F8FAFC"
    const val TEXT_SECONDARY = "#94A3B8"

    fun frame(
        context: Context,
        fillTopHex: String,
        fillBottomHex: String,
        strokeHex: String,
        glowHex: String,
        bracketHex: String,
        cutDp: Float = 9f,
        insetDp: Float = 2.5f,
        glowStrength: Float = 0.5f,
        outerBrackets: Boolean = false,
        showPlusCrosshair: Boolean = false,
        showSideSparks: Boolean = false
    ): K2049HudFrameDrawable = K2049HudFrameDrawable(
        density = context.resources.displayMetrics.density,
        fillTopColor = Color.parseColor(fillTopHex),
        fillBottomColor = Color.parseColor(fillBottomHex),
        strokeColor = Color.parseColor(strokeHex),
        glowColor = Color.parseColor(glowHex),
        bracketColor = Color.parseColor(bracketHex),
        cutDp = cutDp,
        insetDp = insetDp,
        glowStrength = glowStrength,
        outerBrackets = outerBrackets,
        showPlusCrosshair = showPlusCrosshair,
        showSideSparks = showSideSparks
    )
}

class K2049BackdropDrawable(private val density: Float) : Drawable() {
    private val basePaint = Paint()
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0D1E30")
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }
    private val topCyanGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val topAmberGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bottomAmberGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val w = bounds.width().toFloat().coerceAtLeast(1f)
        val h = bounds.height().toFloat().coerceAtLeast(1f)

        basePaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(
                Color.parseColor("#07111D"),
                Color.parseColor("#050911"),
                Color.parseColor("#070D17")
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )

        topCyanGlowPaint.shader = RadialGradient(
            w * 0.64f,
            h * 0.07f,
            w * 0.55f,
            intArrayOf(Color.parseColor("#2400DCEB"), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )

        topAmberGlowPaint.shader = RadialGradient(
            w * 0.22f,
            h * 0.08f,
            w * 0.48f,
            intArrayOf(Color.parseColor("#1AFF9800"), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )

        bottomAmberGlowPaint.shader = RadialGradient(
            w * 0.50f,
            h * 0.85f,
            w * 0.68f,
            intArrayOf(Color.parseColor("#24FF9800"), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(b, basePaint)

        val step = (28f * density).coerceAtLeast(16f)
        var x = step * 0.5f
        while (x < w) {
            canvas.drawLine(x, 0f, x, h, gridPaint)
            x += step
        }
        var y = step * 0.5f
        while (y < h) {
            canvas.drawLine(0f, y, w, y, gridPaint)
            y += step
        }

        canvas.drawRect(b, topCyanGlowPaint)
        canvas.drawRect(b, topAmberGlowPaint)
        canvas.drawRect(b, bottomAmberGlowPaint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

class K2049FullPlayerBackdropDrawable(
    private val density: Float,
    private val classicStyle: Boolean = false
) : Drawable() {
    private val classicPaint = Paint().apply {
        color = Color.parseColor("#060A10")
        style = Paint.Style.FILL
    }
    private val basePaint = Paint()
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0D1E30")
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }
    private val centerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bottomGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var isPodcastMode: Boolean = false

    fun setPodcastMode(podcast: Boolean) {
        if (isPodcastMode != podcast) {
            isPodcastMode = podcast
            if (!classicStyle) {
                rebuildShaders(bounds)
                invalidateSelf()
            }
        }
    }

    private fun rebuildShaders(bounds: Rect) {
        val w = bounds.width().toFloat().coerceAtLeast(1f)
        val h = bounds.height().toFloat().coerceAtLeast(1f)

        basePaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(
                Color.parseColor("#07111E"),
                Color.parseColor("#050911"),
                Color.parseColor("#060C16")
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )

        val centerGlowColor = if (isPodcastMode) Color.parseColor("#2600DCEB") else Color.parseColor("#28FF9800")
        centerGlowPaint.shader = RadialGradient(
            w * 0.50f,
            h * 0.30f,
            w * 0.68f,
            intArrayOf(centerGlowColor, Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )

        bottomGlowPaint.shader = RadialGradient(
            w * 0.50f,
            h * 0.88f,
            w * 0.65f,
            intArrayOf(Color.parseColor("#1800DCEB"), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        if (!classicStyle) rebuildShaders(bounds)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        if (classicStyle) {
            canvas.drawRect(b, classicPaint)
            return
        }

        canvas.drawRect(b, basePaint)

        val step = (28f * density).coerceAtLeast(16f)
        var x = step * 0.5f
        while (x < w) {
            canvas.drawLine(x, 0f, x, h, gridPaint)
            x += step
        }
        var y = step * 0.5f
        while (y < h) {
            canvas.drawLine(0f, y, w, y, gridPaint)
            y += step
        }

        canvas.drawRect(b, centerGlowPaint)
        canvas.drawRect(b, bottomGlowPaint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

class K2049FullArtReticleDrawable(
    private val density: Float,
    private val classicStyle: Boolean = false
) : Drawable() {
    private val framePath = Path()
    private val bracketPath = Path()
    private val crossPath = Path()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0A1422")
    }
    private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 8f * density
    }
    private val innerFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 1.3f * density
        color = Color.parseColor("#246C91")
    }
    private val bracketGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 6.5f * density
    }
    private val bracketCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 2.8f * density
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
        color = Color.parseColor("#557DD3FC")
    }

    private var isPodcastMode: Boolean = false

    init {
        applyPalette()
    }

    fun setPodcastMode(podcast: Boolean) {
        if (isPodcastMode != podcast) {
            isPodcastMode = podcast
            applyPalette()
            if (!classicStyle) invalidateSelf()
        }
    }

    private fun applyPalette() {
        if (isPodcastMode) {
            outerHaloPaint.color = Color.parseColor("#2800DCEB")
            bracketGlowPaint.color = Color.parseColor("#4400DCEB")
            bracketCorePaint.color = Color.parseColor("#38BDF8")
            innerFramePaint.color = Color.parseColor("#22668A")
        } else {
            outerHaloPaint.color = Color.parseColor("#2CFF9800")
            bracketGlowPaint.color = Color.parseColor("#4CFF9800")
            bracketCorePaint.color = Color.parseColor("#FFB74D")
            innerFramePaint.color = Color.parseColor("#26759C")
        }
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        if (classicStyle) return
        val inset = 5f * density
        val l = bounds.left + inset
        val t = bounds.top + inset
        val r = bounds.right - inset
        val b = bounds.bottom - inset
        val w = (r - l).coerceAtLeast(1f)
        val h = (b - t).coerceAtLeast(1f)
        val cut = min(22f * density, min(w, h) * 0.14f)
        val arm = min(28f * density, min(w, h) * 0.16f)

        framePath.reset()
        framePath.moveTo(l + cut, t)
        framePath.lineTo(r - cut, t)
        framePath.lineTo(r, t + cut)
        framePath.lineTo(r, b - cut)
        framePath.lineTo(r - cut, b)
        framePath.lineTo(l + cut, b)
        framePath.lineTo(l, b - cut)
        framePath.lineTo(l, t + cut)
        framePath.close()

        bracketPath.reset()
        bracketPath.moveTo(l, t + cut + arm)
        bracketPath.lineTo(l, t + cut)
        bracketPath.lineTo(l + cut, t)
        bracketPath.lineTo(l + cut + arm, t)

        bracketPath.moveTo(r - cut - arm, t)
        bracketPath.lineTo(r - cut, t)
        bracketPath.lineTo(r, t + cut)
        bracketPath.lineTo(r, t + cut + arm)

        bracketPath.moveTo(r, b - cut - arm)
        bracketPath.lineTo(r, b - cut)
        bracketPath.lineTo(r - cut, b)
        bracketPath.lineTo(r - cut - arm, b)

        bracketPath.moveTo(l + cut + arm, b)
        bracketPath.lineTo(l + cut, b)
        bracketPath.lineTo(l, b - cut)
        bracketPath.lineTo(l, b - cut - arm)

        crossPath.reset()
        val cx = (l + r) * 0.5f
        val cy = (t + b) * 0.5f
        val cr = 4f * density
        crossPath.moveTo(cx - cr, t + 4f * density)
        crossPath.lineTo(cx + cr, t + 4f * density)
        crossPath.moveTo(cx, t + 4f * density - cr)
        crossPath.lineTo(cx, t + 4f * density + cr)

        crossPath.moveTo(cx - cr, b - 4f * density)
        crossPath.lineTo(cx + cr, b - 4f * density)
        crossPath.moveTo(cx, b - 4f * density - cr)
        crossPath.lineTo(cx, b - 4f * density + cr)

        crossPath.moveTo(l + 4f * density - cr, cy)
        crossPath.lineTo(l + 4f * density + cr, cy)
        crossPath.moveTo(l + 4f * density, cy - cr)
        crossPath.lineTo(l + 4f * density, cy + cr)

        crossPath.moveTo(r - 4f * density - cr, cy)
        crossPath.lineTo(r - 4f * density + cr, cy)
        crossPath.moveTo(r - 4f * density, cy - cr)
        crossPath.lineTo(r - 4f * density, cy + cr)
    }

    override fun draw(canvas: Canvas) {
        if (classicStyle) return
        canvas.drawPath(framePath, outerHaloPaint)
        canvas.drawPath(framePath, fillPaint)
        canvas.drawPath(framePath, innerFramePaint)
        canvas.drawPath(bracketPath, bracketGlowPaint)
        canvas.drawPath(bracketPath, bracketCorePaint)
        canvas.drawPath(crossPath, crossPaint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class K2049DualCornerEpgDrawable(private val density: Float) : Drawable() {
    private val mainPath = Path()
    private val amberBracketsPath = Path()
    private val cyanBracketsPath = Path()
    private val plusPath = Path()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val cyanHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f * density
        color = Color.parseColor("#1E00DCEB")
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 1.2f * density
        color = Color.parseColor("#1E5578")
    }
    private val amberGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 6f * density
        color = Color.parseColor("#48FF9800")
    }
    private val amberCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 2.5f * density
        color = Color.parseColor("#FFB74D")
    }
    private val cyanCornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 1.8f * density
        color = Color.parseColor("#38BDF8")
    }
    private val plusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
        color = Color.parseColor("#6638BDF8")
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val inset = 3.5f * density
        val l = bounds.left + inset
        val t = bounds.top + inset
        val r = bounds.right - inset
        val b = bounds.bottom - inset
        val w = (r - l).coerceAtLeast(1f)
        val h = (b - t).coerceAtLeast(1f)
        val cut = min(13f * density, min(w, h) * 0.22f)
        val armH = min(22f * density, w * 0.18f)
        val armV = min(18f * density, h * 0.22f)

        fillPaint.shader = LinearGradient(
            0f, t, 0f, b,
            Color.parseColor("#0D1A2B"),
            Color.parseColor("#08101C"),
            Shader.TileMode.CLAMP
        )

        mainPath.reset()
        mainPath.moveTo(l + cut, t)
        mainPath.lineTo(r - cut, t)
        mainPath.lineTo(r, t + cut)
        mainPath.lineTo(r, b - cut)
        mainPath.lineTo(r - cut, b)
        mainPath.lineTo(l + cut, b)
        mainPath.lineTo(l, b - cut)
        mainPath.lineTo(l, t + cut)
        mainPath.close()

        amberBracketsPath.reset()
        amberBracketsPath.moveTo(l, t + cut + armV)
        amberBracketsPath.lineTo(l, t + cut)
        amberBracketsPath.lineTo(l + cut, t)
        amberBracketsPath.lineTo(l + cut + armH, t)

        amberBracketsPath.moveTo(r, b - cut - armV)
        amberBracketsPath.lineTo(r, b - cut)
        amberBracketsPath.lineTo(r - cut, b)
        amberBracketsPath.lineTo(r - cut - armH, b)

        cyanBracketsPath.reset()
        cyanBracketsPath.moveTo(r - cut - armH * 0.7f, t)
        cyanBracketsPath.lineTo(r - cut, t)
        cyanBracketsPath.lineTo(r, t + cut)
        cyanBracketsPath.lineTo(r, t + cut + armV * 0.7f)

        cyanBracketsPath.moveTo(l + cut + armH * 0.7f, b)
        cyanBracketsPath.lineTo(l + cut, b)
        cyanBracketsPath.lineTo(l, b - cut)
        cyanBracketsPath.lineTo(l, b - cut - armV * 0.7f)

        plusPath.reset()
        val px = r - 12f * density
        val pyTop = t + 22f * density
        val pyBot = b - 20f * density
        val pr = 3.2f * density
        plusPath.moveTo(px - pr, pyTop)
        plusPath.lineTo(px + pr, pyTop)
        plusPath.moveTo(px, pyTop - pr)
        plusPath.lineTo(px, pyTop + pr)

        if (pyBot > pyTop + 16f * density) {
            plusPath.moveTo(px - pr, pyBot)
            plusPath.lineTo(px + pr, pyBot)
            plusPath.moveTo(px, pyBot - pr)
            plusPath.lineTo(px, pyBot + pr)
        }
    }

    override fun draw(canvas: Canvas) {
        canvas.drawPath(mainPath, cyanHaloPaint)
        canvas.drawPath(mainPath, fillPaint)
        canvas.drawPath(mainPath, borderPaint)
        canvas.drawPath(cyanBracketsPath, cyanCornerPaint)
        canvas.drawPath(amberBracketsPath, amberGlowPaint)
        canvas.drawPath(amberBracketsPath, amberCorePaint)
        canvas.drawPath(plusPath, plusPaint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class K2049HudFrameDrawable(
    private val density: Float,
    private val fillTopColor: Int,
    private val fillBottomColor: Int,
    private val strokeColor: Int,
    private val glowColor: Int,
    private val bracketColor: Int,
    private val cutDp: Float = 9f,
    private val insetDp: Float = 2.5f,
    private val glowStrength: Float = 0.5f,
    private val outerBrackets: Boolean = false,
    private val showPlusCrosshair: Boolean = false,
    private val showSideSparks: Boolean = false
) : Drawable() {

    private val mainPath = Path()
    private val bracketPath = Path()
    private val decorPath = Path()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.MITER
        color = glowColor
        strokeWidth = 6.2f * density
        alpha = (34f * glowStrength).toInt().coerceIn(0, 120)
    }
    private val midGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.MITER
        color = glowColor
        strokeWidth = 3.2f * density
        alpha = (76f * glowStrength).toInt().coerceIn(0, 180)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.MITER
        color = strokeColor
        strokeWidth = 1.15f * density
    }
    private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
        color = bracketColor
        strokeWidth = 1.9f * density
    }
    private val decorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        color = bracketColor
        strokeWidth = 1.1f * density
        alpha = 145
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val inset = insetDp * density
        val l = bounds.left + inset
        val t = bounds.top + inset
        val r = bounds.right - inset
        val b = bounds.bottom - inset
        val w = (r - l).coerceAtLeast(1f)
        val h = (b - t).coerceAtLeast(1f)
        val cut = min(cutDp * density, min(w, h) * 0.28f)

        fillPaint.shader = LinearGradient(
            0f, t, 0f, b,
            fillTopColor, fillBottomColor,
            Shader.TileMode.CLAMP
        )

        mainPath.reset()
        mainPath.moveTo(l + cut, t)
        mainPath.lineTo(r - cut, t)
        mainPath.lineTo(r, t + cut)
        mainPath.lineTo(r, b - cut)
        mainPath.lineTo(r - cut, b)
        mainPath.lineTo(l + cut, b)
        mainPath.lineTo(l, b - cut)
        mainPath.lineTo(l, t + cut)
        mainPath.close()

        bracketPath.reset()
        if (outerBrackets) {
            val pad = 1.6f * density
            val arm = min(8.5f * density, min(w, h) * 0.26f)
            val ol = (l - pad).coerceAtLeast(bounds.left + 1f)
            val ot = (t - pad).coerceAtLeast(bounds.top + 1f)
            val orx = (r + pad).coerceAtMost(bounds.right - 1f)
            val ob = (b + pad).coerceAtMost(bounds.bottom - 1f)

            bracketPath.moveTo(ol, ot + arm)
            bracketPath.lineTo(ol, ot)
            bracketPath.lineTo(ol + arm, ot)

            bracketPath.moveTo(orx - arm, ot)
            bracketPath.lineTo(orx, ot)
            bracketPath.lineTo(orx, ot + arm)

            bracketPath.moveTo(orx, ob - arm)
            bracketPath.lineTo(orx, ob)
            bracketPath.lineTo(orx - arm, ob)

            bracketPath.moveTo(ol + arm, ob)
            bracketPath.lineTo(ol, ob)
            bracketPath.lineTo(ol, ob - arm)
        } else {
            val armH = min(8f * density, w * 0.16f)
            val armV = min(7f * density, h * 0.16f)

            bracketPath.moveTo(l, t + cut + armV)
            bracketPath.lineTo(l, t + cut)
            bracketPath.lineTo(l + cut, t)
            bracketPath.lineTo(l + cut + armH, t)

            bracketPath.moveTo(r - cut - armH, t)
            bracketPath.lineTo(r - cut, t)
            bracketPath.lineTo(r, t + cut)
            bracketPath.lineTo(r, t + cut + armV)

            bracketPath.moveTo(r, b - cut - armV)
            bracketPath.lineTo(r, b - cut)
            bracketPath.lineTo(r - cut, b)
            bracketPath.lineTo(r - cut - armH, b)

            bracketPath.moveTo(l + cut + armH, b)
            bracketPath.lineTo(l + cut, b)
            bracketPath.lineTo(l, b - cut)
            bracketPath.lineTo(l, b - cut - armV)
        }

        decorPath.reset()
        if (showPlusCrosshair) {
            val cx = r - 11f * density
            val cy = t + 11f * density
            val rad = 3.2f * density
            decorPath.moveTo(cx - rad, cy)
            decorPath.lineTo(cx + rad, cy)
            decorPath.moveTo(cx, cy - rad)
            decorPath.lineTo(cx, cy + rad)
        }
        if (showSideSparks) {
            val midY = (t + b) * 0.5f
            val tick = 4.5f * density
            decorPath.moveTo(l + 3f * density, midY)
            decorPath.lineTo(l + 3f * density + tick, midY)
            decorPath.moveTo(r - 3f * density - tick, midY)
            decorPath.lineTo(r - 3f * density, midY)
        }
    }

    override fun draw(canvas: Canvas) {
        if (glowStrength > 0.05f) {
            canvas.drawPath(mainPath, outerHaloPaint)
            canvas.drawPath(mainPath, midGlowPaint)
        }
        canvas.drawPath(mainPath, fillPaint)
        canvas.drawPath(mainPath, borderPaint)
        canvas.drawPath(bracketPath, bracketPaint)
        if (showPlusCrosshair || showSideSparks) {
            canvas.drawPath(decorPath, decorPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        borderPaint.alpha = alpha
        bracketPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
        bracketPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class K2049TopHeaderFrame(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val topLinePath = Path()
    private val bottomLinePath = Path()
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.15f * density
        color = Color.parseColor("#1D4E6E")
    }
    private val accentTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.2f * density
        color = Color.parseColor("#00DCEB")
    }
    private val amberTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.2f * density
        color = Color.parseColor("#FFA726")
    }

    init {
        setWillNotDraw(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val pad = 10f * density
        val step = 6f * density

        topLinePath.reset()
        topLinePath.moveTo(pad, 4f * density)
        topLinePath.lineTo(wf * 0.50f, 4f * density)
        topLinePath.lineTo(wf * 0.50f + step, 1.5f * density)
        topLinePath.lineTo(wf - pad, 1.5f * density)

        bottomLinePath.reset()
        bottomLinePath.moveTo(pad, hf - 2f * density)
        bottomLinePath.lineTo(wf - pad, hf - 2f * density)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val wf = width.toFloat()
        val hf = height.toFloat()
        if (wf <= 0f || hf <= 0f) return

        canvas.drawPath(topLinePath, linePaint)
        canvas.drawPath(bottomLinePath, linePaint)

        val y = hf - 2f * density
        canvas.drawLine(12f * density, y, 36f * density, y, amberTickPaint)
        canvas.drawLine(wf - 68f * density, y, wf - 46f * density, y, accentTickPaint)
        canvas.drawLine(wf - 38f * density, y, wf - 28f * density, y, accentTickPaint)
    }
}

class K2049BottomHorizonView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val horizonPath = Path()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * density
        color = Color.parseColor("#2A00DCEB")
    }
    private val crispPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = Color.parseColor("#1E5D82")
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val bevel = min(10f * density, hf * 0.85f)

        horizonPath.reset()
        horizonPath.moveTo(2f * density, hf - 1f)
        horizonPath.lineTo(2f * density + bevel, hf - 1f - bevel)
        horizonPath.lineTo(wf - 2f * density - bevel, hf - 1f - bevel)
        horizonPath.lineTo(wf - 2f * density, hf - 1f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawPath(horizonPath, glowPaint)
        canvas.drawPath(horizonPath, crispPaint)
    }
}

class K2049TimelinePulseDecorView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.2f * density
        color = Color.parseColor("#3838BDF8")
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 20f || h <= 6f) return

        val midY = h * 0.34f
        for (i in 0 until 14) {
            val xLeft = 26f * density + i * 3.8f * density
            val ampL = (sin(i * 0.55) * 3.8f * density).toFloat()
            val hhL = abs(ampL).coerceAtLeast(0.8f * density)
            canvas.drawLine(xLeft, midY - hhL, xLeft, midY + hhL, tickPaint)

            val xRight = w - 20f * density - i * 3.8f * density
            val ampR = (cos(i * 0.6) * 4.2f * density).toFloat()
            val hhR = abs(ampR).coerceAtLeast(0.8f * density)
            canvas.drawLine(xRight, midY - hhR, xRight, midY + hhR, tickPaint)
        }
    }
}

class K2049MiniSignalBarsView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#00DCEB")
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val barW = (w / 5.2f).coerceAtLeast(1.2f * density)
        val gap = (w - barW * 3f) * 0.5f
        canvas.drawRect(0f, h * 0.58f, barW, h, barPaint)
        canvas.drawRect(barW + gap, h * 0.30f, barW * 2f + gap, h, barPaint)
        canvas.drawRect((barW + gap) * 2f, 0f, w, h, barPaint)
    }
}

class K2049MiniSpectrumView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = Color.parseColor("#2400DCEB")
    }

    private var isAnimating: Boolean = false
    private var phase: Double = 0.0

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isAnimating || !isAttachedToWindow) return
            phase += 0.42
            postInvalidateOnAnimation()
            postDelayed(this, 60L)
        }
    }

    fun setPlaybackActive(active: Boolean) {
        if (isAnimating == active) return
        isAnimating = active
        removeCallbacks(tickRunnable)
        if (active && isAttachedToWindow) {
            post(tickRunnable)
        } else {
            postInvalidateOnAnimation()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isAnimating) {
            removeCallbacks(tickRunnable)
            post(tickRunnable)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tickRunnable)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            barPaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                intArrayOf(
                    Color.parseColor("#00DCEB"),
                    Color.parseColor("#38BDF8"),
                    Color.parseColor("#FFB74D"),
                    Color.parseColor("#00DCEB")
                ),
                floatArrayOf(0f, 0.38f, 0.68f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val midY = h * 0.5f
        canvas.drawLine(0f, midY, w, midY, glowLinePaint)

        val count = 30
        val step = w / count.toFloat()
        val barW = (step * 0.52f).coerceAtLeast(1.4f * density)

        for (i in 0 until count) {
            val norm = (i.toFloat() + 0.5f) / count.toFloat()
            val env = sin(norm * PI).toFloat()
            val waveA = abs(sin(i * 0.65 + phase)).toFloat()
            val waveB = abs(cos(i * 0.37 - phase * 0.7)).toFloat()
            val amp = if (isAnimating) {
                (0.18f + (waveA * 0.58f + waveB * 0.36f) * env).coerceIn(0.12f, 0.96f)
            } else {
                (0.12f + 0.22f * env * abs(sin(i * 0.8)).toFloat()).coerceIn(0.10f, 0.36f)
            }
            val halfH = (h * 0.48f * amp).coerceAtLeast(1.2f * density)
            val left = i * step + (step - barW) * 0.5f
            canvas.drawRoundRect(left, midY - halfH, left + barW, midY + halfH, barW * 0.5f, barW * 0.5f, barPaint)
        }
    }
}
