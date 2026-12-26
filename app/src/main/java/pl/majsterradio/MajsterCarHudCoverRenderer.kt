package pl.majsterradio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

/**
 * Mostek rozszerzający PodcastHistoryStore dla zakładek z trasy (MajsterCarTelemetryAndBookmarks).
 */
fun PodcastHistoryStore.saveProgress(
    context: Context,
    podcastName: String,
    episodeTitle: String,
    audioUrl: String,
    positionMs: Long,
    durationMs: Long,
    artworkUrl: String = ""
) {
    save(
        context,
        SavedProgress(
            audioUrl = audioUrl,
            podcastName = podcastName,
            episodeTitle = episodeTitle,
            positionMs = positionMs,
            durationMs = durationMs,
            artworkUrl = artworkUrl
        )
    )
}

/**
 * Pełnokadrowy renderer okładki Android Auto (720x720 px) dla aplikacji 2049:
 * - Zero ciemnych pasów, ramek i prostokątów tła zasłaniających okładkę albumu lub podcastu,
 * - Powiększona prędkość GPS (km/h) bez tła oraz mniejsza wysokość n.p.m. bez tła,
 *   rysowane z subtelnym obrysem kontrastowym (czytelne zarówno na jasnych, jak i ciemnych okładkach).
 */
object MajsterCarHudCoverRenderer {

    private const val COVER_SIZE_PX = 720

    const val ICON_LIVE_RADAR = "ICON_LIVE_RADAR"
    const val ICON_ROUTE_TIMER = "ICON_ROUTE_TIMER"
    const val ICON_BOOKMARK = "ICON_BOOKMARK"

    private val baseBitmapCache = object : LruCache<String, Bitmap>(12) {}
    private val tabIconCache = ConcurrentHashMap<String, ByteArray>()

    @Volatile private var lastHudSignature: String = ""
    @Volatile private var lastHudBytes: ByteArray? = null

    fun renderCarHudArtwork(
        context: Context,
        baseKey: String,
        baseArtworkBytes: ByteArray?,
        isPodcast: Boolean,
        isOfflineFile: Boolean,
        antiAdRemainingSec: Int = 0,
        tunnelFallbackActive: Boolean = false,
        progressFraction: Float = 0f,
        remainingMinutes: Int = 0
    ): ByteArray? {
        val snap = MajsterCarTelemetryAndBookmarks.latestSnapshot
        val quantSpeed = snap.speedKmh
        val quantAlt = snap.altitudeMeters?.let { (it / 2) * 2 } ?: Int.MIN_VALUE
        val antiAdBucket = if (antiAdRemainingSec > 0) (antiAdRemainingSec / 5) else 0

        val signature = buildString {
            append(baseKey).append('|')
            append(isPodcast).append('|').append(isOfflineFile).append('|')
            append(antiAdBucket).append('|').append(tunnelFallbackActive).append('|')
            append(snap.hasFix).append('|').append(quantSpeed).append('|').append(quantAlt)
        }

        if (signature == lastHudSignature) {
            lastHudBytes?.let { return it }
        }

        val baseBmp = resolveBaseBitmap(baseKey, baseArtworkBytes) ?: return baseArtworkBytes
        val outBmp = Bitmap.createBitmap(COVER_SIZE_PX, COVER_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBmp)
        val w = COVER_SIZE_PX.toFloat()
        val h = COVER_SIZE_PX.toFloat()

        // 1. Pełnokadrowa okładka 1:1 (100% powierzchni, bez ciemnych belek góra/dół)
        canvas.drawColor(Color.parseColor("#070D17"))
        val scale = max(w / baseBmp.width.coerceAtLeast(1), h / baseBmp.height.coerceAtLeast(1))
        val dw = baseBmp.width * scale
        val dh = baseBmp.height * scale
        val left = (w - dw) * 0.5f
        val top = (h - dh) * 0.5f
        canvas.drawBitmap(
            baseBmp,
            null,
            RectF(left, top, left + dw, top + dh),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        )

        // 2. Opcjonalny dyskretny napis statusu bez tła wyłącznie podczas Anty-Reklamy lub Trybu Tunel
        when {
            antiAdRemainingSec > 0 -> {
                val mm = antiAdRemainingSec / 60
                val ss = antiAdRemainingSec % 60
                drawOutlinedText(
                    canvas = canvas,
                    text = "⏭ ANTY-REKLAMA %d:%02d".format(mm, ss),
                    x = 26f,
                    y = 52f,
                    textSizePx = 28f,
                    fillColor = Color.parseColor("#FFD54F"),
                    align = Paint.Align.LEFT,
                    strokeWidthPx = 6.5f
                )
            }
            tunnelFallbackActive -> {
                drawOutlinedText(
                    canvas = canvas,
                    text = "⬇ TRYB TUNEL OFFLINE",
                    x = 26f,
                    y = 52f,
                    textSizePx = 26f,
                    fillColor = Color.parseColor("#34D399"),
                    align = Paint.Align.LEFT,
                    strokeWidthPx = 6f
                )
            }
        }

        // 3. Telemetria GPS całkowicie bez tła:
        //    - Powiększona prędkość (km/h) w lewym dolnym narożniku,
        //    - Mniejsza wysokość n.p.m. w prawym dolnym narożniku.
        if (snap.hasFix) {
            val speedNumber = snap.speedKmh.toString()
            val speedNumberSize = 104f
            val speedUnitSize = 36f
            val baselineY = h - 26f

            val numWidth = drawOutlinedText(
                canvas = canvas,
                text = speedNumber,
                x = 26f,
                y = baselineY,
                textSizePx = speedNumberSize,
                fillColor = Color.WHITE,
                align = Paint.Align.LEFT,
                strokeWidthPx = 9.5f,
                extraBold = true
            )

            drawOutlinedText(
                canvas = canvas,
                text = "km/h",
                x = 26f + numWidth + 10f,
                y = baselineY - 6f,
                textSizePx = speedUnitSize,
                fillColor = Color.parseColor("#7DD3FC"),
                align = Paint.Align.LEFT,
                strokeWidthPx = 6.5f,
                extraBold = false
            )

            snap.altitudeMeters?.let { altM ->
                drawOutlinedText(
                    canvas = canvas,
                    text = "▲ $altM m n.p.m.",
                    x = w - 26f,
                    y = baselineY - 6f,
                    textSizePx = 31f,
                    fillColor = Color.parseColor("#FDE68A"),
                    align = Paint.Align.RIGHT,
                    strokeWidthPx = 6.5f,
                    extraBold = false
                )
            }
        }

        val bos = ByteArrayOutputStream(48 * 1024)
        @Suppress("DEPRECATION")
        val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.JPEG
        }
        outBmp.compress(fmt, 88, bos)
        outBmp.recycle()

        val encoded = bos.toByteArray()
        if (encoded.isNotEmpty()) {
            lastHudSignature = signature
            lastHudBytes = encoded
            return encoded
        }
        return baseArtworkBytes
    }

    /**
     * Rysuje tekst bez żadnego prostokątnego tła — używa obrysu wokół samych liter oraz miękkiego cienia,
     * dzięki czemu cyfry są ostre jak brzytwa nawet na jasnej okładce i nie zasłaniają grafiki.
     */
    private fun drawOutlinedText(
        canvas: Canvas,
        text: String,
        x: Float,
        y: Float,
        textSizePx: Float,
        fillColor: Int,
        align: Paint.Align,
        strokeWidthPx: Float,
        extraBold: Boolean = false
    ): Float {
        val tf = Typeface.create(
            if (extraBold) "sans-serif-black" else "sans-serif-condensed",
            Typeface.BOLD
        )

        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = textSizePx
            textAlign = align
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(215, 4, 9, 18)
            setShadowLayer(8f, 0f, 2f, Color.argb(190, 0, 0, 0))
        }

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = textSizePx
            textAlign = align
            style = Paint.Style.FILL
            color = fillColor
        }

        canvas.drawText(text, x, y, strokePaint)
        canvas.drawText(text, x, y, fillPaint)
        return fillPaint.measureText(text)
    }

    fun getCarFolderIconBytes(type: String): ByteArray {
        tabIconCache[type]?.let { return it }
        val size = 144
        val f = size.toFloat()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)

        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = f * 0.072f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        when (type) {
            ICON_LIVE_RADAR -> {
                val cx = f * 0.5f
                val cy = f * 0.52f
                c.drawCircle(cx, cy, f * 0.09f, fill)
                c.drawArc(RectF(cx - f * 0.22f, cy - f * 0.22f, cx + f * 0.22f, cy + f * 0.22f), -50f, 100f, false, stroke)
                c.drawArc(RectF(cx - f * 0.22f, cy - f * 0.22f, cx + f * 0.22f, cy + f * 0.22f), 130f, 100f, false, stroke)
                c.drawArc(RectF(cx - f * 0.36f, cy - f * 0.36f, cx + f * 0.36f, cy + f * 0.36f), -55f, 110f, false, stroke)
                c.drawArc(RectF(cx - f * 0.36f, cy - f * 0.36f, cx + f * 0.36f, cy + f * 0.36f), 125f, 110f, false, stroke)
            }
            ICON_ROUTE_TIMER -> {
                val cx = f * 0.5f
                val cy = f * 0.54f
                val r = f * 0.31f
                c.drawCircle(cx, cy, r, stroke)
                c.drawLine(f * 0.40f, f * 0.15f, f * 0.60f, f * 0.15f, stroke)
                c.drawLine(cx, cy, cx, cy - r * 0.52f, stroke)
                c.drawLine(cx, cy, cx + r * 0.46f, cy + r * 0.20f, stroke)
            }
            ICON_BOOKMARK -> {
                val p = Path().apply {
                    moveTo(f * 0.28f, f * 0.18f)
                    lineTo(f * 0.72f, f * 0.18f)
                    lineTo(f * 0.72f, f * 0.84f)
                    lineTo(f * 0.50f, f * 0.67f)
                    lineTo(f * 0.28f, f * 0.84f)
                    close()
                }
                c.drawPath(p, stroke)
            }
        }

        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        bmp.recycle()
        return bos.toByteArray().also { tabIconCache[type] = it }
    }

    private fun resolveBaseBitmap(key: String, bytes: ByteArray?): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        val cacheKey = "${key}_${bytes.size}"
        baseBitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }
        return runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { bmp ->
                baseBitmapCache.put(cacheKey, bmp)
            }
        }.getOrNull()
    }
}
