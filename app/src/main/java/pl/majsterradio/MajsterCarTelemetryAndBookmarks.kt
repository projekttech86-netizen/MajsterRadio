package pl.majsterradio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Snapshot telemetrii GPS dla ekranu Android Auto (Dynamic HUD Cover 2049).
 */
data class CarTelemetrySnapshot(
    val hasFix: Boolean = false,
    val speedKmh: Int = 0,
    val altitudeMeters: Int? = null,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val headingCardinal: String = "",
    val updatedElapsedMs: Long = 0L
) {
    /**
     * Zwraca zwięzłe współrzędne w stylu HUD K-2049, np. "52.23°N 21.01°E".
     */
    fun formatCoordsHud(): String {
        if (!hasFix) return "GPS SZUKANIE..."
        val ns = if (latitude >= 0.0) "N" else "S"
        val ew = if (longitude >= 0.0) "E" else "W"
        val latStr = String.format(Locale.US, "%.2f°%s", abs(latitude), ns)
        val lonStr = String.format(Locale.US, "%.2f°%s", abs(longitude), ew)
        return if (headingCardinal.isNotBlank()) "$latStr $lonStr • $headingCardinal" else "$latStr $lonStr"
    }

    /**
     * Zwraca pełną linię telemetrii dolnego paska okładki HUD.
     */
    fun formatFullHudLine(): String {
        if (!hasFix) return "SAT LINK: OCZEKIWANIE NA FIX GPS"
        val spd = "$speedKmh km/h"
        val alt = altitudeMeters?.let { "$it m n.p.m." } ?: "-- m n.p.m."
        return "$spd  •  $alt  •  ${formatCoordsHud()}"
    }
}

/**
 * Pojedyncza zakładka zapisana jednym dotknięciem na ekranie Android Auto („★ Zakładka z trasy”).
 */
data class CarRouteBookmark(
    val id: String,
    val isPodcast: Boolean,
    val channelName: String,
    val itemTitle: String,
    val audioUrl: String,
    val artworkUrl: String,
    val resumePositionMs: Long,
    val durationMs: Long,
    val createdAtLabel: String,
    val telemetryTag: String
) {
    fun toEpisodeItem(): EpisodeItem = EpisodeItem(
        title = "★ [$createdAtLabel] $itemTitle",
        audioUrl = audioUrl,
        pubDate = telemetryTag,
        durationLabel = if (resumePositionMs > 0L) "od ${resumePositionMs / 60_000L} min" else "LIVE",
        description = "Zapisano w trasie ($createdAtLabel) • $telemetryTag • Kanał: $channelName",
        durationMs = durationMs,
        artworkUrl = artworkUrl
    )
}

/**
 * Lekki moduł telemetrii GPS (prędkość km/h, wysokość m n.p.m., pozycja N/E)
 * oraz magazyn „★ Zakładek z trasy” dla Android Auto w aplikacji 2049.
 *
 * Nasłuch GPS działa wyłącznie wtedy, gdy aktywna jest sesja samochodowa,
 * dzięki czemu poza autem zużycie baterii wynosi dokładnie 0%.
 */
object MajsterCarTelemetryAndBookmarks {

    private const val PREF_BOOKMARKS = "k2049_car_route_bookmarks_v1"
    private const val KEY_ITEMS = "items_json"
    private const val MAX_BOOKMARKS = 80
    private const val UI_NOTIFY_MIN_INTERVAL_MS = 4_500L

    @Volatile
    var latestSnapshot: CarTelemetrySnapshot = CarTelemetrySnapshot()
        private set

    @Volatile
    private var isTracking: Boolean = false

    private var locationManager: LocationManager? = null
    private var smoothedAltitude: Double? = null
    private var lastUiNotifyElapsedMs: Long = 0L
    private var lastNotifiedSpeedKmh: Int = -1
    private var lastNotifiedAltM: Int = Int.MIN_VALUE

    /**
     * Wywoływane przy istotnej zmianie prędkości / wysokości / pozycji (z throttlingiem co ~4.5 s),
     * aby płynnie odświeżyć żywą okładkę HUD w Android Auto bez przeciążania MediaSession.
     */
    var onTelemetryChangedForHud: ((CarTelemetrySnapshot) -> Unit)? = null

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            handleIncomingLocation(location)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun hasLocationPermission(context: Context): Boolean {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    /**
     * Uruchamia pobór danych GPS + wysokości n.p.m. na czas połączenia z Android Auto.
     */
    @SuppressLint("MissingPermission")
    fun startCarTelemetry(context: Context) {
        if (isTracking) return
        val app = context.applicationContext
        if (!hasLocationPermission(app)) {
            latestSnapshot = CarTelemetrySnapshot(hasFix = false)
            return
        }

        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm
        isTracking = true

        runCatching {
            val providers = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)
                ) {
                    add(LocationManager.FUSED_PROVIDER)
                }
                if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    add(LocationManager.GPS_PROVIDER)
                }
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    add(LocationManager.NETWORK_PROVIDER)
                }
            }.distinct()

            // Szybki odczyt ostatniej znanej pozycji, żeby HUD od razu miał współrzędne na starcie
            providers.mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
                .maxByOrNull { it.time }
                ?.let { handleIncomingLocation(it, forceNotify = true) }

            for (provider in providers) {
                runCatching {
                    lm.requestLocationUpdates(
                        provider,
                        2_500L,
                        5f,
                        locationListener,
                        Looper.getMainLooper()
                    )
                }
            }
        }
    }

    /**
     * Zatrzymuje odbiornik GPS natychmiast po odłączeniu telefonu od samochodu.
     */
    fun stopCarTelemetry() {
        isTracking = false
        val lm = locationManager
        locationManager = null
        smoothedAltitude = null
        if (lm != null) {
            runCatching { lm.removeUpdates(locationListener) }
        }
    }

    private fun handleIncomingLocation(loc: Location, forceNotify: Boolean = false) {
        val rawSpeedKmh = if (loc.hasSpeed()) {
            (loc.speed * 3.6f).roundToInt().coerceAtLeast(0)
        } else {
            latestSnapshot.speedKmh
        }
        val cleanSpeedKmh = if (rawSpeedKmh < 3) 0 else rawSpeedKmh

        val altMeters: Int? = if (loc.hasAltitude()) {
            val rawAlt = loc.altitude
            val prev = smoothedAltitude
            val nextSmooth = if (prev == null) rawAlt else (prev * 0.70 + rawAlt * 0.30)
            smoothedAltitude = nextSmooth
            nextSmooth.roundToInt()
        } else {
            smoothedAltitude?.roundToInt()
        }

        val heading = if (loc.hasBearing() && cleanSpeedKmh >= 5) {
            bearingToCardinal(loc.bearing)
        } else {
            latestSnapshot.headingCardinal
        }

        val snap = CarTelemetrySnapshot(
            hasFix = true,
            speedKmh = cleanSpeedKmh,
            altitudeMeters = altMeters,
            latitude = loc.latitude,
            longitude = loc.longitude,
            headingCardinal = heading,
            updatedElapsedMs = SystemClock.elapsedRealtime()
        )
        latestSnapshot = snap

        val now = SystemClock.elapsedRealtime()
        val speedDelta = abs(cleanSpeedKmh - lastNotifiedSpeedKmh)
        val altDelta = if (altMeters != null && lastNotifiedAltM != Int.MIN_VALUE) {
            abs(altMeters - lastNotifiedAltM)
        } else {
            999
        }

        if (forceNotify ||
            (now - lastUiNotifyElapsedMs >= UI_NOTIFY_MIN_INTERVAL_MS && (speedDelta >= 4 || altDelta >= 8 || lastNotifiedSpeedKmh < 0))
        ) {
            lastUiNotifyElapsedMs = now
            lastNotifiedSpeedKmh = cleanSpeedKmh
            if (altMeters != null) lastNotifiedAltM = altMeters
            onTelemetryChangedForHud?.invoke(snap)
        }
    }

    private fun bearingToCardinal(deg: Float): String {
        val norm = ((deg % 360f) + 360f) % 360f
        val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        val idx = ((norm + 22.5f) / 45f).toInt() % 8
        return dirs[idx]
    }

    // =========================================================================
    // ★ ZAKŁADKI Z TRASY (CAR ROUTE BOOKMARKS)
    // =========================================================================

    /**
     * Zapisuje bieżący moment podcastu (-15 sekund dla zachowania pełnej myśli)
     * lub aktualnie graną piosenkę RDS w radiu wraz z wysokością n.p.m. i pozycją GPS.
     */
    fun saveCurrentMomentBookmark(context: Context): CarRouteBookmark? {
        val app = context.applicationContext
        val dateLabel = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date())
        val snap = latestSnapshot
        val teleTag = if (snap.hasFix) {
            val altPart = snap.altitudeMeters?.let { "$it m n.p.m. • " }.orEmpty()
            "$altPart${snap.formatCoordsHud()}"
        } else {
            "Zapisano w trasie"
        }

        val entry: CarRouteBookmark = if (RadioCommander.isPodcastMode) {
            val pod = RadioCommander.currentPodcastPreset
            val ep = RadioCommander.currentEpisodeItem ?: return null
            val safePos = (RadioCommander.getPositionMs() - 15_000L).coerceAtLeast(0L)
            CarRouteBookmark(
                id = "bm_${System.currentTimeMillis()}",
                isPodcast = true,
                channelName = pod?.name ?: RadioCommander.channelTitle.ifBlank { "Podcast" },
                itemTitle = ep.title,
                audioUrl = ep.audioUrl,
                artworkUrl = ep.artworkUrl.ifBlank { pod?.artworkUrl.orEmpty() },
                resumePositionMs = safePos,
                durationMs = RadioCommander.getDurationMs().coerceAtLeast(ep.durationMs),
                createdAtLabel = dateLabel,
                telemetryTag = teleTag
            )
        } else {
            val stName = RadioCommander.currentStationTitle.ifBlank { "Radio" }
            val rds = RadioCommander.liveRdsTrack.ifBlank { "Transmisja na żywo" }
            CarRouteBookmark(
                id = "bm_${System.currentTimeMillis()}",
                isPodcast = false,
                channelName = stName,
                itemTitle = "$stName — $rds",
                audioUrl = "",
                artworkUrl = "",
                resumePositionMs = 0L,
                durationMs = 0L,
                createdAtLabel = dateLabel,
                telemetryTag = teleTag
            )
        }

        val existing = getAllBookmarks(app).toMutableList()
        existing.add(0, entry)
        persistBookmarks(app, existing.take(MAX_BOOKMARKS))
        return entry
    }

    fun getAllBookmarks(context: Context): List<CarRouteBookmark> {
        return try {
            val raw = context.getSharedPreferences(PREF_BOOKMARKS, Context.MODE_PRIVATE)
                .getString(KEY_ITEMS, null) ?: return emptyList()
            val arr = JSONArray(raw)
            val out = ArrayList<CarRouteBookmark>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    CarRouteBookmark(
                        id = o.optString("id"),
                        isPodcast = o.optBoolean("pod", true),
                        channelName = o.optString("ch"),
                        itemTitle = o.optString("tt"),
                        audioUrl = o.optString("url"),
                        artworkUrl = o.optString("art"),
                        resumePositionMs = o.optLong("pos", 0L),
                        durationMs = o.optLong("dur", 0L),
                        createdAtLabel = o.optString("dt"),
                        telemetryTag = o.optString("gps")
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Odtwarza zapisaną zakładkę z trasy dokładnie od zapamiętanego momentu (-15 s).
     */
    fun playBookmark(context: Context, bookmarkId: String): Boolean {
        val bm = getAllBookmarks(context).firstOrNull { it.id == bookmarkId } ?: return false
        return if (bm.isPodcast && bm.audioUrl.isNotBlank()) {
            val preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
                context,
                bm.channelName,
                bm.artworkUrl
            )
            val ep = EpisodeItem(
                title = bm.itemTitle,
                audioUrl = bm.audioUrl,
                pubDate = bm.telemetryTag,
                durationLabel = "",
                description = bm.telemetryTag,
                durationMs = bm.durationMs,
                artworkUrl = bm.artworkUrl
            )
            PodcastHistoryStore.saveProgress(
                context = context,
                podcastName = preset.name,
                episodeTitle = ep.title,
                audioUrl = ep.audioUrl,
                positionMs = bm.resumePositionMs,
                durationMs = bm.durationMs,
                artworkUrl = bm.artworkUrl
            )
            RadioCommander.playPodcastEpisode(preset, ep, autoResume = true, speakConfirm = false)
            true
        } else {
            RadioCommander.playOnlineRadioByName(bm.channelName, speakConfirm = false)
            true
        }
    }

    private fun persistBookmarks(context: Context, list: List<CarRouteBookmark>) {
        runCatching {
            val arr = JSONArray()
            for (b in list) {
                arr.put(
                    JSONObject().apply {
                        put("id", b.id)
                        put("pod", b.isPodcast)
                        put("ch", b.channelName)
                        put("tt", b.itemTitle)
                        put("url", b.audioUrl)
                        put("art", b.artworkUrl)
                        put("pos", b.resumePositionMs)
                        put("dur", b.durationMs)
                        put("dt", b.createdAtLabel)
                        put("gps", b.telemetryTag)
                    }
                )
            }
            context.getSharedPreferences(PREF_BOOKMARKS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ITEMS, arr.toString())
                .apply()
        }
    }
}
