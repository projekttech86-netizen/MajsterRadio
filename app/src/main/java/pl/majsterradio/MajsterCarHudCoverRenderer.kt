package pl.majsterradio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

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
 * Generator żywych okładek pokładowych „Dynamic HUD Cover 2049” dla Android Auto
 * oraz ikon nowych folderów samochodowych (Teraz na antenie, Dopasuj do trasy, Zakładki).
 *
 * Nakłada na okładkę utworu / stacji / podcastu czytelny górny pasek statusu
 * oraz dolny dok telemetryczny GPS (km/h, wysokość m n.p.m., kierunek i pozycja N/E)
 * z pamięcią podręczną 0 ms, aby nie obciążać CPU podczas jazdy.
 */
object MajsterCarHudCoverRenderer {

    private const val COVER_SIZE_PX = 480

    const val ICON_LIVE_RADAR = "ICON_LIVE_RADAR"
    const val ICON_ROUTE_TIMER = "ICON_ROUTE_TIMER"
    const val ICON_BOOKMARK = "ICON_BOOKMARK"

    private val baseBitmapCache = object : LruCache<String, Bitmap>(12) {}
    private val tabIconCache = ConcurrentHashMap<String, ByteArray>()

    @Volatile private var lastHudSignature: String = ""
    @Volatile private var lastHudBytes: ByteArray? = null

    /**
     * Renderuje okładkę 480x480 px z nałożonym HUD-em K-2049 dla Android Auto.
     */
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
        val quantSpeed = (snap.speedKmh / 2) * 2
        val quantAlt = snap.altitudeMeters?.let { (it / 4) * 4 } ?: Int.MIN_VALUE
        val quantProg = (progressFraction.coerceIn(0f, 1f) * 50f).toInt()
        val clockStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val antiAdBucket = if (antiAdRemainingSec > 0) (antiAdRemainingSec / 5) else 0

        val signature = buildString {
            append(baseKey).append('|')
            append(isPodcast).append('|').append(isOfflineFile).append('|')
            append(antiAdBucket).append('|').append(tunnelFallbackActive).append('|')
            append(quantProg).append('|').append(remainingMinutes).append('|')
            append(snap.hasFix).append('|').append(quantSpeed).append('|')
            append(quantAlt).append('|').append(snap.formatCoordsHud()).append('|')
            append(clockStr)
        }

        if (signature == lastHudSignature) {
            lastHudBytes?.let { return it }
        }

        val baseBmp = resolveBaseBitmap(baseKey, baseArtworkBytes) ?: return baseArtworkBytes
        val outBmp = Bitmap.createBitmap(COVER_SIZE_PX, COVER_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBmp)
        val w = COVER_SIZE_PX.toFloat()
        val h = COVER_SIZE_PX.toFloat()

        // 1. Tło i wycentrowana okładka bazowa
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

        // 2. Górna winieta + plakietka statusu systemu 2049
        val topGradPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, h * 0.19f,
                Color.argb(215, 5, 10, 20),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w, h * 0.19f, topGradPaint)

        val (badgeText, badgeColorHex) = when {
            antiAdRemainingSec > 0 -> {
                val mm = antiAdRemainingSec / 60
                val ss = antiAdRemainingSec % 60
                "⏭ ANTY-REKLAMA • %d:%02d".format(mm, ss) to "#FFB300"
            }
            tunnelFallbackActive -> "⬇ TRYB TUNEL / OFFLINE" to "#34D399"
            isPodcast && isOfflineFile -> "⬇ OFFLINE • PODCAST" to "#38BDF8"
            isPodcast -> "▶ PODCAST • 2049" to "#38BDF8"
            else -> "● LIVE RDS • 2049" to "#00DCEB"
        }
        val accentColor = Color.parseColor(badgeColorHex)

        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(205, 8, 15, 28)
            style = Paint.Style.FILL
        }
        val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            textSize = 18.5f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        }
        val pillWidth = (badgeTextPaint.measureText(badgeText) + 28f).coerceAtMost(w * 0.72f)
        val pillRect = RectF(16f, 14f, 16f + pillWidth, 48f)
        canvas.drawRoundRect(pillRect, 17f, 17f, pillPaint)
        canvas.drawRoundRect(pillRect, 17f, 17f, pillStroke)
        canvas.drawText(badgeText, 30f, 37.5f, badgeTextPaint)

        // Zegar w prawym górnym rogu HUD
        val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E2E8F0")
            textSize = 20f
            textAlign = Paint.Align.RIGHT
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        canvas.drawText(clockStr, w - 18f, 38f, clockPaint)

        // 3. Dolny dok telemetryczny GPS + wysokość n.p.m. + pasek postępu
        val dockTop = h * 0.79f
        val dockBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, dockTop - 22f, 0f, h,
                intArrayOf(Color.TRANSPARENT, Color.argb(232, 6, 12, 24), Color.argb(248, 4, 8, 17)),
                floatArrayOf(0f, 0.24f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, dockTop - 22f, w, h, dockBgPaint)

        // Linia odcięcia HUD / pasek postępu odcinka podcastu
        val lineY = dockTop + 4f
        val trackLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(95, 56, 189, 248)
            strokeWidth = if (isPodcast) 5f else 2f
        }
        canvas.drawLine(16f, lineY, w - 16f, lineY, trackLinePaint)

        if (isPodcast && progressFraction > 0.005f) {
            val progPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = accentColor
                strokeWidth = 5f
            }
            val fillEnd = 16f + (w - 32f) * progressFraction.coerceIn(0f, 1f)
            canvas.drawLine(16f, lineY, fillEnd, lineY, progPaint)
        }

        // Dane GPS: prędkość km/h + wysokość n.p.m. (wiersz 1) oraz współrzędne / pozostały czas (wiersz 2)
        val primaryTelemetryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 24f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        }
        val altPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFD54F")
            textSize = 22.5f
            textAlign = Paint.Align.RIGHT
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        }
        val secondaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#94A3B8")
            textSize = 17.5f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        if (snap.hasFix) {
            val speedLabel = "⚡ ${snap.speedKmh} km/h"
            val altLabel = snap.altitudeMeters?.let { "▲ $it m n.p.m." } ?: "▲ -- m n.p.m."
            canvas.drawText(speedLabel, 18f, dockTop + 37f, primaryTelemetryPaint)
            canvas.drawText(altLabel, w - 18f, dockTop + 37f, altPaint)

            val bottomLine = buildString {
                append(snap.formatCoordsHud())
                if (isPodcast && remainingMinutes > 0) {
                    append("  •  -${remainingMinutes} min")
                }
            }
            canvas.drawText(bottomLine, 18f, dockTop + 66f, secondaryPaint)
        } else {
            val noFixLeft = if (MajsterCarTelemetryAndBookmarks.hasLocationPermission(context)) {
                "📡 GPS: SZUKANIE SATELITÓW..."
            } else {
                "📡 GPS: ZEZWÓL W TELEFONIE"
            }
            canvas.drawText(noFixLeft, 18f, dockTop + 37f, primaryTelemetryPaint)
            val rightInfo = if (isPodcast && remainingMinutes > 0) {
                "POZOSTAŁO: ${remainingMinutes} MIN"
            } else {
                "K-2049 TELEMETRY"
            }
            canvas.drawText(rightInfo, 18f, dockTop + 66f, secondaryPaint)
        }

        // Narożne znaczniki celownika HUD
        drawHudCornerBrackets(canvas, w, h, accentColor)

        val bos = ByteArrayOutputStream(32 * 1024)
        @Suppress("DEPRECATION")
        val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.JPEG
        }
        outBmp.compress(fmt, 86, bos)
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
     * Generuje czyste, białe ikony 144x144 px dla nowych zakładek Android Auto.
     */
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

    private fun drawHudCornerBrackets(c: Canvas, w: Float, h: Float, accentColor: Int) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(170, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        val m = 8f
        val len = 20f
        // Lewy dół i prawy dół
        c.drawLine(m, h - m - len, m, h - m, p)
        c.drawLine(m, h - m, m + len, h - m, p)
        c.drawLine(w - m - len, h - m, w - m, h - m, p)
        c.drawLine(w - m, h - m - len, w - m, h - m, p)
    }

    private fun unusedMathGuard(): Float = (cos(0.0) + sin(0.0)).toFloat()
}
