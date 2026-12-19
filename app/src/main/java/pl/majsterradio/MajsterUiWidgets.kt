package pl.majsterradio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.min

/**
 * Szybki binder okładek (0 ms z pamięci RAM / dysku + doładowanie w tle i podmiana na żywo).
 * Współdzielony pomiędzy adapterem listy, mini-odtwarzaczem oraz pełnym ekranem odtwarzacza.
 */
object MajsterArtworkBinder {

    private val fallbackBitmapMemCache = object : LruCache<String, Bitmap>(96) {}

    fun bindArtworkFast(
        context: Context,
        scope: CoroutineScope,
        imageView: ImageView,
        artUrl: String,
        fallbackKey: String,
        fallbackBytesProvider: () -> ByteArray
    ) {
        val appCtx = context.applicationContext
        val cleanUrl = artUrl.trim()
        imageView.tag = cleanUrl

        if (cleanUrl.startsWith("http")) {
            val instantBmp = OnlineArtworkCache.getInstantBitmap(appCtx, cleanUrl)
            if (instantBmp != null && !instantBmp.isRecycled) {
                imageView.setImageBitmap(instantBmp)
                return
            }
        }

        val fallbackBmp = getOrDecodeFallbackBitmap(fallbackKey, fallbackBytesProvider)
        if (fallbackBmp != null) {
            imageView.setImageBitmap(fallbackBmp)
        } else {
            imageView.setImageDrawable(ColorDrawable(Color.parseColor("#1E293B")))
        }

        if (cleanUrl.startsWith("http") && MajsterUiUtils.hasActiveInternet(appCtx)) {
            scope.launch(Dispatchers.IO) {
                OnlineArtworkCache.fetchAndCacheBytes(appCtx, cleanUrl, 300)
                val loaded = OnlineArtworkCache.getInstantBitmap(appCtx, cleanUrl)
                if (loaded != null && !loaded.isRecycled) {
                    withContext(Dispatchers.Main) {
                        if (imageView.tag == cleanUrl) {
                            imageView.setImageBitmap(loaded)
                        }
                    }
                }
            }
        }
    }

    fun refreshVisibleArtworkForUrl(
        context: Context,
        readyUrl: String,
        miniArtIv: ImageView?,
        fullArtIv: ImageView?,
        listView: ListView?
    ) {
        if (readyUrl.isBlank()) return
        val bmp = OnlineArtworkCache.getInstantBitmap(context.applicationContext, readyUrl) ?: return
        if (bmp.isRecycled) return

        if (miniArtIv?.tag == readyUrl) miniArtIv.setImageBitmap(bmp)
        if (fullArtIv?.tag == readyUrl) fullArtIv.setImageBitmap(bmp)

        if (listView != null) {
            for (i in 0 until listView.childCount) {
                val child = listView.getChildAt(i) ?: continue
                updateMatchingImageViewsInTree(child, readyUrl, bmp)
            }
        }
    }

    private fun getOrDecodeFallbackBitmap(key: String, provider: () -> ByteArray): Bitmap? {
        fallbackBitmapMemCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        return runCatching {
            val bytes = provider()
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { bmp ->
                fallbackBitmapMemCache.put(key, bmp)
            }
        }.getOrNull()
    }

    private fun updateMatchingImageViewsInTree(view: View, url: String, bmp: Bitmap) {
        if (view is ImageView && view.tag == url) {
            view.setImageBitmap(bmp)
            return
        }
        if (view is ViewGroup) {
            for (idx in 0 until view.childCount) {
                view.getChildAt(idx)?.let { updateMatchingImageViewsInTree(it, url, bmp) }
            }
        }
    }
}

/**
 * Stylizacja paska postępu SeekBar w motywie CRT HUD.
 */
object MajsterHudSeekBarStyler {

    fun applyHudSeekBarStyling(context: Context, seekBar: SeekBar) {
        val density = context.resources.displayMetrics.density
        val trackHeight = (3.5f * density).toInt().coerceAtLeast(2)

        val bgTrack = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 4f * density
            setColor(Color.parseColor("#172C40"))
            setSize(-1, trackHeight)
        }
        val fgShape = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor("#00DCEB"), Color.parseColor("#7DD3FC"))
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 4f * density
            setSize(-1, trackHeight)
        }
        val progressClip = ClipDrawable(fgShape, Gravity.START, ClipDrawable.HORIZONTAL)
        val layers = LayerDrawable(arrayOf(bgTrack, progressClip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
        seekBar.progressDrawable = layers
        seekBar.splitTrack = false
        seekBar.thumb = HudGlowingSeekThumbDrawable(density)
    }
}

/**
 * Kompaktowy pasek postępu odsłuchu wewnątrz karty odcinka podcastu.
 */
class EpisodeInlineProgressView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val trackRect = RectF()
    private val fillRect = RectF()
    private var fraction: Float = 0f

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#334155")
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F8FAFC")
    }

    fun setProgressFraction(fraction: Float, accentColor: Int) {
        val clamped = fraction.coerceIn(0f, 1f)
        if (abs(this.fraction - clamped) > 0.004f || fillPaint.color != accentColor) {
            this.fraction = clamped
            fillPaint.color = accentColor
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 2f) return

        val barH = (3.4f * density).coerceAtMost(h)
        val top = (h - barH) * 0.5f
        val r = barH * 0.5f
        trackRect.set(0f, top, w, top + barH)
        canvas.drawRoundRect(trackRect, r, r, trackPaint)

        if (fraction > 0.005f) {
            val fillW = (w * fraction).coerceIn(barH, w)
            fillRect.set(0f, top, fillW, top + barH)
            canvas.drawRoundRect(fillRect, r, r, fillPaint)
        }
    }
}

/**
 * Przycisk / plakietka statusu pobierania Offline na karcie odcinka (+ Offline / ⬇ % / ✓ Offline).
 */
class EpisodeOfflineBadgeView(context: Context) : LinearLayout(context) {
    private val labelTv: TextView
    private var lastSignature: String = ""

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        val padH = K2049ClassicPalette.dp(context, 10)
        val padV = K2049ClassicPalette.dp(context, 5)
        setPadding(padH, padV, padH, padV)

        labelTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setSingleLine(true)
        }
        addView(labelTv)
    }

    fun bindState(downloaded: Boolean, downloading: Boolean, progressPct: Int, classic: Boolean) {
        val sig = "$downloaded|$downloading|$progressPct|$classic"
        if (sig == lastSignature) return
        lastSignature = sig

        when {
            downloading -> {
                labelTv.text = "⬇ ${progressPct.coerceIn(0, 99)}%"
                labelTv.setTextColor(Color.parseColor("#FFB74D"))
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = "#261808",
                    strokeHex = "#FFA726",
                    strokeWidthDp = 1f,
                    radiusDp = 12f
                )
            }
            downloaded -> {
                labelTv.text = "✓ Offline"
                labelTv.setTextColor(Color.parseColor("#38BDF8"))
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = "#0B2436",
                    strokeHex = "#00DCEB",
                    strokeWidthDp = 1f,
                    radiusDp = 12f
                )
            }
            else -> {
                labelTv.text = "+ Offline"
                labelTv.setTextColor(Color.parseColor("#CBD5E1"))
                background = K2049ClassicPalette.roundedShape(
                    context,
                    fillHex = if (classic) "#0D1522" else "#0A1523",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 12f
                )
            }
        }
    }
}

/**
 * Świecący suwak osi czasu dla pełnego odtwarzacza w motywie CRT HUD.
 */
class HudGlowingSeekThumbDrawable(density: Float) : Drawable() {
    private val sizePx = (18f * density).toInt().coerceAtLeast(12)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#4400DCEB")
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#7DD3FC")
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val r = min(b.width(), b.height()) * 0.5f
        canvas.drawCircle(cx, cy, r, haloPaint)
        canvas.drawCircle(cx, cy, r * 0.58f, corePaint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
