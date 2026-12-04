package pl.majsterradio

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

class K2049BackdropView(context: Context) : View(context) {
    private var tick = 0f
    private val bgPaint = Paint()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scanPaint = Paint().apply {
        color = Color.argb(12, 255, 255, 255)
        strokeWidth = 1f
    }
    private val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.2f
        strokeCap = Paint.Cap.ROUND
    }
    private var anim: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        anim = ValueAnimator.ofFloat(0f, 1200f).apply {
            duration = 14000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                tick = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(
                Color.parseColor("#08090C"),
                Color.parseColor("#0B1014"),
                Color.parseColor("#0A171C"),
                Color.parseColor("#07090D")
            ),
            floatArrayOf(0f, 0.35f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        glowPaint.shader = RadialGradient(
            w * 0.2f, h * 0.16f, w * 0.75f,
            intArrayOf(Color.argb(38, 255, 115, 0), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        glowPaint.shader = RadialGradient(
            w * 0.78f, h * 0.68f, w * 0.85f,
            intArrayOf(Color.argb(46, 0, 195, 215), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        var sy = 4f
        while (sy < h) {
            canvas.drawLine(0f, sy, w, sy, scanPaint)
            sy += 8f
        }

        for (i in 0 until 26) {
            val speed = 1.0f + (i % 4) * 0.38f
            val y = ((tick * speed + i * 97f) % (h + 160f)) - 80f
            val x = (w * ((i * 41 + 13) % 100)) / 100f
            val len = 34f + (i % 3) * 22f
            rainPaint.color = if (i % 5 == 0) Color.argb(35, 255, 138, 0) else Color.argb(38, 0, 212, 235)
            canvas.drawLine(x, y, x - len * 0.16f, y + len, rainPaint)
        }
    }
}

class VoightKampffWaveView(context: Context) : View(context) {
    private var phase = 0f
    var activeAudio = false
    var listeningVoice = false

    private val boxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#07090C")
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#161C22")
        strokeWidth = 1.5f
        style = Paint.Style.STROKE
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#242B35")
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }
    private val cyanGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 0, 220, 235)
        strokeWidth = 9f
        style = Paint.Style.STROKE
    }
    private val cyanWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00DCEB")
        strokeWidth = 3.5f
        style = Paint.Style.STROKE
    }
    private val amberGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 255, 125, 0)
        strokeWidth = 9f
        style = Paint.Style.STROKE
    }
    private val amberWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF7A00")
        strokeWidth = 3.8f
        style = Paint.Style.STROKE
    }

    private val pathAmber = Path()
    private val pathCyan = Path()
    private val rect = RectF()
    private var anim: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        anim = ValueAnimator.ofFloat(0f, (Math.PI * 20).toFloat()).apply {
            duration = 20000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 10f || h <= 10f) return

        rect.set(2f, 2f, w - 2f, h - 2f)
        canvas.drawRoundRect(rect, 18f, 18f, boxFill)

        val cols = 9
        for (i in 1 until cols) {
            val gx = w * i / cols
            canvas.drawLine(gx, 4f, gx, h - 4f, gridPaint)
        }
        for (j in 1..3) {
            val gy = h * j / 4f
            canvas.drawLine(4f, gy, w - 4f, gy, gridPaint)
        }

        val midY = h * 0.5f
        val amp = when {
            listeningVoice -> h * 0.30f
            activeAudio -> h * 0.19f
            else -> h * 0.065f
        }
        val speed = if (listeningVoice) 5.5f else if (activeAudio) 3.4f else 1.4f

        pathCyan.reset()
        pathAmber.reset()
        val steps = 70
        for (s in 0..steps) {
            val t = s.toFloat() / steps
            val x = 6f + t * (w - 12f)
            val envelope = sin(t * Math.PI).toFloat()

            val yCyan = midY + amp * envelope * (
                0.65f * sin(t * 8.5f - phase * speed) +
                    0.35f * sin(t * 15.0f + phase * speed * 0.7f)
                )
            val yAmber = midY + amp * envelope * (
                0.75f * sin(t * 7.2f + phase * speed * 1.15f + 0.8f) +
                    0.28f * sin(t * 13.0f - phase * speed * 0.9f)
                )

            if (s == 0) {
                pathCyan.moveTo(x, yCyan)
                pathAmber.moveTo(x, yAmber)
            } else {
                pathCyan.lineTo(x, yCyan)
                pathAmber.lineTo(x, yAmber)
            }
        }

        canvas.drawPath(pathCyan, cyanGlowPaint)
        canvas.drawPath(pathCyan, cyanWavePaint)
        canvas.drawPath(pathAmber, amberGlowPaint)
        canvas.drawPath(pathAmber, amberWavePaint)

        canvas.drawRoundRect(rect, 18f, 18f, borderPaint)
    }
}

class BrandBadgeView(
    context: Context,
    private val style: String,
    private val topText: String,
    private val botText: String,
    private val bgStartHex: String,
    private val bgEndHex: String,
    private val fgHex: String
) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private val innerRect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val pad = 3f
        rect.set(pad, pad, w - pad, h - pad)

        when (style) {
            "ESKA" -> {
                innerRect.set(pad, h * 0.14f, w - pad, h * 0.86f)
                bgPaint.shader = null
                bgPaint.color = Color.parseColor("#F2F5F8")
                canvas.drawRoundRect(innerRect, h * 0.36f, h * 0.36f, bgPaint)
                borderPaint.color = Color.parseColor("#CBD5E1")
                canvas.drawRoundRect(innerRect, h * 0.36f, h * 0.36f, borderPaint)

                textPaint.color = Color.parseColor("#0066CC")
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.27f
                canvas.drawText("eska", w * 0.57f, h * 0.58f, textPaint)

                subPaint.color = Color.parseColor("#FF7A00")
                subPaint.strokeWidth = 4f
                canvas.drawLine(w * 0.35f, h * 0.65f, w * 0.80f, h * 0.65f, subPaint)

                canvas.save()
                canvas.rotate(-90f, w * 0.21f, h * 0.5f)
                subPaint.color = Color.parseColor("#1E293B")
                subPaint.typeface = Typeface.DEFAULT_BOLD
                subPaint.textSize = h * 0.13f
                canvas.drawText("RADIO", w * 0.21f, h * 0.54f, subPaint)
                canvas.restore()
            }
            "ZET" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#EF101D"), Color.parseColor("#B8000B"), Shader.TileMode.CLAMP)
                canvas.drawRoundRect(rect, h * 0.24f, h * 0.24f, bgPaint)

                subPaint.color = Color.WHITE
                subPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                subPaint.textSize = h * 0.18f
                canvas.drawText("radio", w * 0.5f, h * 0.37f, subPaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC)
                textPaint.textSize = h * 0.34f
                canvas.drawText("ZET", w * 0.5f, h * 0.72f, textPaint)
            }
            "VOX" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#0072FF"), Color.parseColor("#0037B3"), Shader.TileMode.CLAMP)
                canvas.drawRoundRect(rect, h * 0.26f, h * 0.26f, bgPaint)
                borderPaint.color = Color.parseColor("#40C4FF")
                canvas.drawRoundRect(rect, h * 0.26f, h * 0.26f, borderPaint)

                subPaint.color = Color.WHITE
                subPaint.typeface = Typeface.DEFAULT_BOLD
                subPaint.textSize = h * 0.16f
                canvas.drawText("RADIO", w * 0.5f, h * 0.31f, subPaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.30f
                canvas.drawText("VOX", w * 0.5f, h * 0.60f, textPaint)

                subPaint.color = Color.parseColor("#FF2A85")
                subPaint.textSize = h * 0.15f
                canvas.drawText("DANCE", w * 0.5f, h * 0.82f, subPaint)
            }
            "MELO" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#D4FF00"), Color.parseColor("#9EEA00"), Shader.TileMode.CLAMP)
                canvas.drawRoundRect(rect, h * 0.32f, h * 0.32f, bgPaint)

                textPaint.color = Color.parseColor("#3A2DB8")
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.28f
                canvas.drawText("melo.", w * 0.5f, h * 0.57f, textPaint)
                subPaint.color = Color.parseColor("#3A2DB8")
                subPaint.strokeWidth = 4f
                canvas.drawLine(w * 0.22f, h * 0.65f, w * 0.78f, h * 0.65f, subPaint)
            }
            else -> {
                val accent = Color.parseColor(fgHex)
                bgPaint.shader = LinearGradient(
                    0f, 0f, w, h,
                    Color.parseColor(bgStartHex),
                    Color.parseColor(bgEndHex),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(rect, h * 0.26f, h * 0.26f, bgPaint)

                borderPaint.color = Color.argb(190, Color.red(accent), Color.green(accent), Color.blue(accent))
                canvas.drawRoundRect(rect, h * 0.26f, h * 0.26f, borderPaint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = if (topText.length >= 5) h * 0.21f else h * 0.27f
                canvas.drawText(topText, w * 0.5f, if (botText.isBlank()) h * 0.58f else h * 0.46f, textPaint)

                if (botText.isNotBlank()) {
                    subPaint.color = Color.parseColor("#CBD5E1")
                    subPaint.typeface = Typeface.MONOSPACE
                    subPaint.isFakeBoldText = true
                    subPaint.textSize = h * 0.17f
                    subPaint.letterSpacing = 0.08f
                    canvas.drawText(botText, w * 0.5f, h * 0.74f, subPaint)
                }
            }
        }
    }
}

class GainSliderView(context: Context) : View(context) {
    var progress: Float = 0.78f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }
    var onGainChanged: ((Float) -> Unit)? = null

    private val trackBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#222831")
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }
    private val trackActive = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B85D00")
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF8A00")
    }
    private val knobLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFE0B2")
        strokeWidth = 2f
    }
    private val knobRect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 20f || h <= 10f) return

        val padX = 28f
        val cy = h * 0.5f
        val usable = w - padX * 2f
        val kx = padX + usable * progress

        canvas.drawLine(padX, cy, w - padX, cy, trackBg)
        canvas.drawLine(padX, cy, kx, cy, trackActive)

        glowPaint.shader = RadialGradient(
            kx, cy, h * 0.55f,
            intArrayOf(Color.argb(135, 255, 138, 0), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(kx, cy, h * 0.55f, glowPaint)

        val kw = 16f
        val kh = h * 0.36f
        knobRect.set(kx - kw, cy - kh, kx + kw, cy + kh)
        canvas.drawRoundRect(knobRect, 6f, 6f, knobPaint)
        canvas.drawLine(kx, cy - kh + 5f, kx, cy + kh - 5f, knobLine)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val padX = 28f
                val frac = ((event.x - padX) / (width - padX * 2f)).coerceIn(0f, 1f)
                progress = frac
                onGainChanged?.invoke(frac)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

class NoirSwitchPillView(context: Context) : View(context) {
    var checked: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ridgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2f
    }
    private val r = RectF()
    private val tr = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        r.set(2f, 2f, w - 2f, h - 2f)
        trackPaint.color = if (checked) Color.parseColor("#2D1908") else Color.parseColor("#181C22")
        borderPaint.color = if (checked) Color.parseColor("#FF8A00") else Color.parseColor("#38414E")
        canvas.drawRoundRect(r, 12f, 12f, trackPaint)
        canvas.drawRoundRect(r, 12f, 12f, borderPaint)

        val tw = w * 0.52f
        val left = if (checked) w - tw - 5f else 5f
        tr.set(left, 5f, left + tw, h - 5f)
        thumbPaint.color = if (checked) Color.parseColor("#FF8A00") else Color.parseColor("#94A3B8")
        canvas.drawRoundRect(tr, 8f, 8f, thumbPaint)

        ridgePaint.color = if (checked) Color.parseColor("#4A2500") else Color.parseColor("#334155")
        val cx = tr.centerX()
        for (dy in listOf(-6f, 0f, 6f)) {
            canvas.drawLine(cx - 8f, tr.centerY() + dy, cx + 8f, tr.centerY() + dy, ridgePaint)
        }
    }
}
