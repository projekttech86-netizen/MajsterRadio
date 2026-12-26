Plik 2A: app/src/main/java/pl/majsterradio/MajsterCarHudCoverRenderer.kt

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


Plik 2B: app/src/main/java/pl/majsterradio/MajsterCarCoPilotEngine.kt

package pl.majsterradio

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

data class CarLiveRadarItem(
    val stationName: String,
    val stationSubtitle: String,
    val streamUrl: String,
    val stationArtworkUrl: String,
    val track: RdsTrackInfo,
    val isCatalogPreset: Boolean
)

data class CarRoutePodcastFit(
    val preset: PodcastPreset,
    val episode: EpisodeItem,
    val remainingMinutes: Int,
    val resumeFromMinutes: Int,
    val isOffline: Boolean
)

/**
 * Silnik Co-Pilota K-2049 dla Android Auto (z wbudowanym Hotfixem wątku Main):
 * 1. Startup Android Auto: odtwarza wyłącznie oryginalny dźwięk `res/raw/joi_startup.mp3` (bez mówionego TTS),
 *    a kolejne wywołania Joi w trakcie jazdy grają krótki syntetyczny akord Emanatora.
 * 2. „⏭ Anty-Reklama” — przeskok na stację z muzyką w RDS + powrót po 3,5 min.
 * 3. „Zero Ciszy w Tunelu i Lesie” — bezpieczny wątkowo fallback na pobrany podcast Offline.
 * 4. Skaner „🟢 Teraz na antenie (Live RDS)” oraz filtr „⏱ Dopasuj do trasy”.
 */
object MajsterCarCoPilotEngine {

    private const val PREF_COPILOT = "k2049_car_copilot_prefs"
    private const val KEY_LAST_IGNITION_EPOCH = "last_ignition_epoch_ms"
    private const val ANTI_AD_DURATION_SEC = 210
    private const val IGNITION_COOLDOWN_MS = 25L * 60L * 1000L
    private const val LIVE_RADAR_CACHE_TTL_MS = 35_000L

    private data class SavedStationSnapshot(
        val name: String,
        val subtitle: String,
        val streamUrl: String,
        val artworkUrl: String,
        val preset: RadioPreset?
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val safeErrorHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + safeErrorHandler)

    @Volatile var isCarSessionConnected: Boolean = false
        private set

    @Volatile var antiAdRemainingSec: Int = 0
        private set

    @Volatile var tunnelFallbackActive: Boolean = false
        private set

    var onHudStateChanged: (() -> Unit)? = null

    private var bufferingCheckJob: Job? = null
    private var antiAdOriginStation: SavedStationSnapshot? = null
    private var antiAdCountdownJob: Job? = null

    private var tunnelOriginStation: SavedStationSnapshot? = null
    private var tunnelMonitorJob: Job? = null
    private var attachedPlayer: Player? = null

    @Volatile private var cachedRadarItems: List<CarLiveRadarItem> = emptyList()
    @Volatile private var cachedRadarTimestampMs: Long = 0L

    private val playerWatchdogListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val ctx = RadioCommander.appContext ?: return
            if (!isCarSessionConnected && !RadioCommander.isCarUiMode(ctx)) return
            if (!RadioCommander.hasActiveInternet(ctx)) {
                mainHandler.post { triggerTunnelOfflineFallback(ctx) }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val ctx = RadioCommander.appContext ?: return
            if (!isCarSessionConnected && !RadioCommander.isCarUiMode(ctx)) return

            bufferingCheckJob?.cancel()
            if (playbackState == Player.STATE_BUFFERING && !RadioCommander.isPodcastMode) {
                bufferingCheckJob = scope.launch {
                    delay(8_500L)
                    if (!RadioCommander.hasActiveInternet(ctx)) {
                        withContext(Dispatchers.Main) {
                            val p = RadioCommander.player
                            if (p != null &&
                                p.playbackState == Player.STATE_BUFFERING &&
                                !RadioCommander.isPodcastMode &&
                                !RadioCommander.hasActiveInternet(ctx)
                            ) {
                                triggerTunnelOfflineFallback(ctx)
                            }
                        }
                    }
                }
            }
        }
    }

    fun attachPlayerWatchdog(player: Player) {
        mainHandler.post {
            runCatching {
                if (attachedPlayer === player) return@post
                attachedPlayer?.removeListener(playerWatchdogListener)
                attachedPlayer = player
                player.addListener(playerWatchdogListener)
            }
        }
    }

    /**
     * Wywoływane przy podłączeniu Android Auto: uruchamia telemetrię GPS oraz (raz na trasę)
     * odtwarza oryginalny dźwięk startowy `joi_startup.mp3` bez głosowego powitania TTS.
     */
    fun onCarConnected(context: Context) {
        val app = context.applicationContext
        val wasConnected = isCarSessionConnected
        isCarSessionConnected = true
        MajsterCarTelemetryAndBookmarks.startCarTelemetryIfPermitted(app)

        val prefs = app.getSharedPreferences(PREF_COPILOT, Context.MODE_PRIVATE)
        val lastEpoch = prefs.getLong(KEY_LAST_IGNITION_EPOCH, 0L)
        val nowEpoch = System.currentTimeMillis()

        if (!wasConnected && (lastEpoch == 0L || nowEpoch - lastEpoch > IGNITION_COOLDOWN_MS)) {
            prefs.edit().putLong(KEY_LAST_IGNITION_EPOCH, nowEpoch).apply()
            JoiVoiceEngine.playCarWelcomeStartupSound(app)
        }
    }

    fun onCarDisconnected() {
        isCarSessionConnected = false
        bufferingCheckJob?.cancel()
        MajsterCarTelemetryAndBookmarks.stopCarTelemetry()
    }

    fun toggleAntiAdJump(context: Context) {
        val app = context.applicationContext
        if (antiAdRemainingSec > 0 && antiAdOriginStation != null) {
            val origin = antiAdOriginStation
            cancelAntiAdState()
            if (origin != null) {
                restoreStationSnapshot(origin)
                JoiAssistant.speak(app, "Wracam na ${origin.name}.")
            }
            return
        }

        if (RadioCommander.isPodcastMode) {
            RadioCommander.seekRelativeMs(60_000L)
            JoiAssistant.speak(app, "Pomijam minutę reklamy.")
            return
        }

        val origin = captureCurrentRadioSnapshot(app) ?: return
        antiAdOriginStation = origin
        antiAdRemainingSec = ANTI_AD_DURATION_SEC
        notifyHudChanged()

        scope.launch {
            val musicTarget = findPlayingMusicStationExcluding(app, origin.name)
            withContext(Dispatchers.Main) {
                if (musicTarget != null) {
                    val preset = Catalog.radios.firstOrNull { it.name.equals(musicTarget.stationName, ignoreCase = true) }
                    if (preset != null) {
                        RadioCommander.playRadioPreset(preset, speakConfirm = false)
                    } else {
                        RadioCommander.playOnlineRadioDirect(
                            name = musicTarget.stationName,
                            subtitle = musicTarget.stationSubtitle,
                            streamUrl = musicTarget.streamUrl,
                            artworkUrl = musicTarget.stationArtworkUrl,
                            speakConfirm = false
                        )
                    }
                    JoiAssistant.speak(app, "Przeczekujemy reklamy na ${musicTarget.stationName}.")
                } else {
                    RadioCommander.nextRadioPreset(speakConfirm = false)
                    JoiAssistant.speak(app, "Przełączam na ${RadioCommander.currentStationTitle}.")
                }
            }
            startAntiAdCountdown(app)
        }
    }

    fun cancelAntiAdState() {
        antiAdCountdownJob?.cancel()
        antiAdCountdownJob = null
        antiAdOriginStation = null
        if (antiAdRemainingSec != 0) {
            antiAdRemainingSec = 0
            notifyHudChanged()
        }
    }

    private fun startAntiAdCountdown(app: Context) {
        antiAdCountdownJob?.cancel()
        antiAdCountdownJob = scope.launch {
            var rem = ANTI_AD_DURATION_SEC
            while (isActive && rem > 0) {
                antiAdRemainingSec = rem
                if (rem % 5 == 0 || rem <= 5) notifyHudChanged()
                delay(1_000L)
                rem--
            }
            if (!isActive) return@launch
            val origin = antiAdOriginStation
            antiAdOriginStation = null
            antiAdRemainingSec = 0
            withContext(Dispatchers.Main) {
                notifyHudChanged()
                if (origin != null && !RadioCommander.isPodcastMode) {
                    restoreStationSnapshot(origin)
                    JoiAssistant.speak(app, "Wracam na ${origin.name}.")
                }
            }
        }
    }

    private fun triggerTunnelOfflineFallback(context: Context) {
        if (tunnelFallbackActive) return
        val app = context.applicationContext
        val offlineList = MajsterOfflineStore.getAllEntries(app)
        if (offlineList.isEmpty()) return

        val pickedOffline = offlineList.firstOrNull { entry ->
            !PodcastHistoryStore.isEpisodeCompleted(app, entry.audioUrl, entry.episodeTitle)
        } ?: offlineList.first()

        if (!RadioCommander.isPodcastMode) {
            tunnelOriginStation = captureCurrentRadioSnapshot(app)
        }
        tunnelFallbackActive = true
        notifyHudChanged()

        val preset = pickedOffline.toPodcastPreset(app)
        val ep = pickedOffline.toEpisodeItem()
        RadioCommander.playPodcastEpisode(preset, ep, autoResume = true, speakConfirm = false)
        JoiAssistant.speak(app, "Brak zasięgu. Włączam pobrany odcinek ${preset.name}.")

        tunnelMonitorJob?.cancel()
        tunnelMonitorJob = scope.launch {
            var stableOnlineChecks = 0
            while (isActive && tunnelFallbackActive) {
                delay(6_000L)
                if (RadioCommander.hasActiveInternet(app)) {
                    stableOnlineChecks++
                    if (stableOnlineChecks >= 2) {
                        val origin = tunnelOriginStation
                        tunnelFallbackActive = false
                        tunnelOriginStation = null
                        withContext(Dispatchers.Main) {
                            notifyHudChanged()
                            if (origin != null && RadioCommander.isPodcastMode &&
                                RadioCommander.currentEpisodeItem?.audioUrl == ep.audioUrl
                            ) {
                                restoreStationSnapshot(origin)
                                JoiAssistant.speak(app, "Zasięg wrócił. Przywracam ${origin.name}.")
                            }
                        }
                        break
                    }
                } else {
                    stableOnlineChecks = 0
                }
            }
        }
    }

    suspend fun scanLiveStationsRadar(context: Context): List<CarLiveRadarItem> = coroutineScope {
        val now = System.currentTimeMillis()
        if (cachedRadarItems.isNotEmpty() && now - cachedRadarTimestampMs < LIVE_RADAR_CACHE_TTL_MS) {
            return@coroutineScope cachedRadarItems
        }

        data class ProbeTarget(
            val name: String,
            val sub: String,
            val url: String,
            val artUrl: String,
            val isCatalog: Boolean
        )

        val targets = ArrayList<ProbeTarget>(18)
        val seen = HashSet<String>()

        FavoritesAndRecentsStore.getFavoriteRadios(context).forEach { fav ->
            val cat = Catalog.radios.firstOrNull { it.name.equals(fav.name, ignoreCase = true) }
            val url = cat?.streamUrl ?: fav.streamUrl
            if (url.startsWith("http") && seen.add(normalizePl(fav.name))) {
                targets.add(ProbeTarget(fav.name, fav.subtitle, url, fav.artworkUrl, cat != null))
            }
        }
        Catalog.radios.forEach { r ->
            if (targets.size < 16 && r.streamUrl.startsWith("http") && seen.add(normalizePl(r.name))) {
                targets.add(ProbeTarget(r.name, r.subtitle, r.streamUrl, r.artworkUrl, true))
            }
        }

        val scanned = targets.map { t ->
            async(Dispatchers.IO) {
                val raw = withTimeoutOrNull(2_400L) {
                    RadioRdsAndTrackArtEngine.probeIcyStreamTitleOnce(t.url)
                }
                val cleanTrack = if (!raw.isNullOrBlank()) {
                    RadioRdsAndTrackArtEngine.parseAndCleanRdsTrack(raw, t.name)
                } else null

                if (cleanTrack != null) {
                    val songArt = RadioRdsAndTrackArtEngine.fetchTrackArtworkUrl(cleanTrack.artist, cleanTrack.title)
                    if (songArt.startsWith("https://")) {
                        OnlineArtworkCache.prefetchUrlsInBackground(context, listOf(songArt), 360)
                    }
                    CarLiveRadarItem(
                        stationName = t.name,
                        stationSubtitle = t.sub,
                        streamUrl = t.url,
                        stationArtworkUrl = t.artUrl,
                        track = if (songArt.isNotBlank()) cleanTrack.copy(artworkUrl = songArt) else cleanTrack,
                        isCatalogPreset = t.isCatalog
                    )
                } else null
            }
        }.awaitAll().filterNotNull()

        if (scanned.isNotEmpty()) {
            cachedRadarItems = scanned
            cachedRadarTimestampMs = System.currentTimeMillis()
        }
        scanned
    }

    suspend fun findEpisodesForRouteBucket(context: Context, bucketId: String): List<CarRoutePodcastFit> {
        val rangeMin: IntRange = when (bucketId) {
            "15" -> 3..18
            "30" -> 16..35
            "60" -> 34..65
            else -> 60..420
        }

        val fits = ArrayList<CarRoutePodcastFit>()
        val seenUrls = HashSet<String>()

        MajsterOfflineStore.getAllEntries(context).forEach { off ->
            val saved = PodcastHistoryStore.getForEpisode(context, off.audioUrl, off.episodeTitle)
            if (saved?.isCompleted == true) return@forEach
            val remMin = computeRemainingMinutes(off.toEpisodeItem(), saved)
            if (remMin in rangeMin && seenUrls.add(off.audioUrl)) {
                fits.add(
                    CarRoutePodcastFit(
                        preset = off.toPodcastPreset(context),
                        episode = off.toEpisodeItem(),
                        remainingMinutes = remMin,
                        resumeFromMinutes = ((saved?.positionMs ?: 0L) / 60_000L).toInt(),
                        isOffline = true
                    )
                )
            }
        }

        PodcastHistoryStore.getAll(context).take(25).forEach { s ->
            if (s.isCompleted || s.audioUrl.isBlank()) return@forEach
            val ep = EpisodeItem(s.episodeTitle, s.audioUrl, durationMs = s.durationMs, artworkUrl = s.artworkUrl)
            val remMin = computeRemainingMinutes(ep, s)
            if (remMin in rangeMin && seenUrls.add(s.audioUrl)) {
                val preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(context, s.podcastName, s.artworkUrl)
                fits.add(
                    CarRoutePodcastFit(
                        preset = preset,
                        episode = ep,
                        remainingMinutes = remMin,
                        resumeFromMinutes = (s.positionMs / 60_000L).toInt(),
                        isOffline = MajsterOfflineStore.isDownloaded(context, s.audioUrl)
                    )
                )
            }
        }

        val favChannels = FavoritesAndRecentsStore.getFavoritePodcastsList(context).ifEmpty { Catalog.podcasts.take(5) }
        for (pod in favChannels.take(6)) {
            val eps = RadioCommander.getCachedEpisodesInstant(pod.name)
                ?: if (RadioCommander.hasActiveInternet(context)) RadioCommander.fetchPodcastEpisodesList(pod, maxCount = 18)
                else emptyList()

            for (ep in eps.take(12)) {
                if (!seenUrls.contains(ep.audioUrl)) {
                    val saved = PodcastHistoryStore.getForEpisode(context, ep.audioUrl, ep.title)
                    if (saved?.isCompleted == true) continue
                    val remMin = computeRemainingMinutes(ep, saved)
                    if (remMin in rangeMin && seenUrls.add(ep.audioUrl)) {
                        fits.add(
                            CarRoutePodcastFit(
                                preset = pod,
                                episode = ep,
                                remainingMinutes = remMin,
                                resumeFromMinutes = ((saved?.positionMs ?: 0L) / 60_000L).toInt(),
                                isOffline = MajsterOfflineStore.isDownloaded(context, ep.audioUrl)
                            )
                        )
                    }
                }
            }
            if (fits.size >= 24) break
        }

        return fits.sortedWith(
            compareByDescending<CarRoutePodcastFit> { it.isOffline }
                .thenByDescending { it.resumeFromMinutes > 0 }
                .thenBy { it.remainingMinutes }
        ).take(25)
    }

    private fun computeRemainingMinutes(ep: EpisodeItem, saved: SavedProgress?): Int {
        val totalMs = when {
            ep.durationMs > 0L -> ep.durationMs
            (saved?.durationMs ?: 0L) > 0L -> saved!!.durationMs
            else -> {
                val m = Regex("(\\d{1,3})\\s*min").find(ep.durationLabel.lowercase(Locale.ROOT))
                    ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                m * 60_000L
            }
        }
        if (totalMs <= 0L) return 0
        val posMs = (saved?.positionMs ?: 0L).coerceIn(0L, totalMs)
        return ((totalMs - posMs) / 60_000L).toInt().coerceAtLeast(1)
    }

    private suspend fun findPlayingMusicStationExcluding(context: Context, excludedName: String): CarLiveRadarItem? {
        val radar = scanLiveStationsRadar(context)
        val normEx = normalizePl(excludedName)
        return radar.firstOrNull { normalizePl(it.stationName) != normEx }
    }

    private fun captureCurrentRadioSnapshot(context: Context): SavedStationSnapshot? {
        val curName = RadioCommander.currentStationTitle.trim()
        if (curName.isBlank()) return null
        val preset = Catalog.radios.firstOrNull { it.name.equals(curName, ignoreCase = true) }
        if (preset != null) {
            return SavedStationSnapshot(preset.name, preset.subtitle, preset.streamUrl, preset.artworkUrl, preset)
        }
        val rec = FavoritesAndRecentsStore.getRecentRadios(context).firstOrNull {
            it.name.equals(curName, ignoreCase = true)
        }
        val url = rec?.streamUrl.orEmpty()
        return if (url.startsWith("http")) {
            SavedStationSnapshot(curName, rec?.subtitle.orEmpty(), url, rec?.artworkUrl.orEmpty(), null)
        } else {
            val fallback = Catalog.radios.first()
            SavedStationSnapshot(fallback.name, fallback.subtitle, fallback.streamUrl, fallback.artworkUrl, fallback)
        }
    }

    private fun restoreStationSnapshot(snap: SavedStationSnapshot) {
        if (snap.preset != null) {
            RadioCommander.playRadioPreset(snap.preset, speakConfirm = false)
        } else if (snap.streamUrl.startsWith("http")) {
            RadioCommander.playOnlineRadioDirect(
                name = snap.name,
                subtitle = snap.subtitle,
                streamUrl = snap.streamUrl,
                artworkUrl = snap.artworkUrl,
                speakConfirm = false
            )
        }
    }

    private fun notifyHudChanged() {
        mainHandler.post {
            onHudStateChanged?.invoke()
            RadioCommander.onLiveMetadataChanged?.invoke()
        }
    }
}
