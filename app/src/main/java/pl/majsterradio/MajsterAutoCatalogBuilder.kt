package pl.majsterradio

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/**
 * Mostek zgodności dla MajsterJoiUiBridge (uruchamia telemetrię GPS po nadaniu uprawnień).
 */
fun MajsterCarTelemetryAndBookmarks.startCarTelemetryIfPermitted(context: Context) {
    startCarTelemetry(context)
}

/**
 * Budowniczy drzewa katalogów, zakładek pokładowych „W Trasę 2049” (Teraz na antenie Live RDS,
 * Dopasuj do trasy, Zakładki GPS z wysokości n.p.m.) oraz wyszukiwarki dla Android Auto.
 *
 * Wydzielony z MajsterPlaybackService.kt, aby utrzymać małe i przejrzyste moduły.
 */
object MajsterAutoCatalogBuilder {

    const val ROOT_ID = "root_majster_auto"

    // 4 główne zakładki na górnym pasku Android Auto (gwarancja natywnego paska zakładek)
    const val TAB_FAV_RADIOS = "tab_fav_radios"
    const val TAB_COCKPIT_2049 = "tab_cockpit_2049"
    const val TAB_ALL_RADIOS = "tab_all_radios"
    const val TAB_PODCASTS_ROOT = "tab_podcasts_root"

    // Podfoldery zakładki pokładowej „W Trasę 2049”
    const val COCKPIT_LIVE_ON_AIR = "cockpit_live_on_air"
    const val COCKPIT_ROUTE_MATCH = "cockpit_route_match"
    const val COCKPIT_BOOKMARKS = "cockpit_bookmarks"
    const val TAB_RECENT_RADIOS = "tab_recent_radios"

    // Przedziały czasowe „Dopasuj do trasy”
    const val ROUTE_BUCKET_SHORT = "route_bucket:short"
    const val ROUTE_BUCKET_MEDIUM = "route_bucket:medium"
    const val ROUTE_BUCKET_LONG = "route_bucket:long"

    // Podfoldery zakładki „Podcasty”
    const val POD_SUB_FAVORITES = "pod_sub_favorites"
    const val POD_SUB_OFFLINE = "pod_sub_offline"
    const val POD_SUB_RECENT = "pod_sub_recent"
    const val POD_SUB_CATALOG = "pod_sub_catalog"

    const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
    const val EXTRA_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
    const val EXTRA_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
    const val EXTRA_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
    const val EXTRA_GROUP_TITLE_HINT = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"

    const val STYLE_LIST = 1
    const val STYLE_GRID = 2

    fun buildRootTabs(context: Context): List<MediaItem> {
        val favIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_STAR)
        val radarIcon = MajsterCarHudCoverRenderer.getCarFolderIconBytes(MajsterCarHudCoverRenderer.ICON_LIVE_RADAR)
        val radioIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RADIO)
        val podIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_PODCAST)
        val bmCount = MajsterCarTelemetryAndBookmarks.getAllBookmarks(context).size

        return listOf(
            browsableTabOrFolder(
                id = TAB_FAV_RADIOS,
                title = "Ulubione",
                sub = "Ulubione stacje radiowe",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                browsableChildStyle = STYLE_GRID,
                playableChildStyle = STYLE_GRID,
                artBytes = favIcon
            ),
            browsableTabOrFolder(
                id = TAB_COCKPIT_2049,
                title = "W Trasę",
                sub = "Live RDS • Dopasuj czas • Zakładki ($bmCount)",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                browsableChildStyle = STYLE_LIST,
                playableChildStyle = STYLE_LIST,
                artBytes = radarIcon
            ),
            browsableTabOrFolder(
                id = TAB_ALL_RADIOS,
                title = "Radio",
                sub = "Polskie stacje i kategorie",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                browsableChildStyle = STYLE_LIST,
                playableChildStyle = STYLE_LIST,
                artBytes = radioIcon
            ),
            browsableTabOrFolder(
                id = TAB_PODCASTS_ROOT,
                title = "Podcasty",
                sub = "Ulubione • Offline • Ostatnio • Katalog",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                browsableChildStyle = STYLE_LIST,
                playableChildStyle = STYLE_LIST,
                artBytes = podIcon
            )
        )
    }

    fun buildCockpit2049Subfolders(context: Context): List<MediaItem> {
        val liveIcon = MajsterCarHudCoverRenderer.getCarFolderIconBytes(MajsterCarHudCoverRenderer.ICON_LIVE_RADAR)
        val timerIcon = MajsterCarHudCoverRenderer.getCarFolderIconBytes(MajsterCarHudCoverRenderer.ICON_ROUTE_TIMER)
        val bmIcon = MajsterCarHudCoverRenderer.getCarFolderIconBytes(MajsterCarHudCoverRenderer.ICON_BOOKMARK)
        val recentIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RECENT)
        val bmCount = MajsterCarTelemetryAndBookmarks.getAllBookmarks(context).size

        return listOf(
            browsableTabOrFolder(
                id = COCKPIT_LIVE_ON_AIR,
                title = "🟢 Teraz na antenie (Live RDS)",
                sub = "Sprawdź jakie piosenki grają w tej chwili w polskich stacjach",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                browsableChildStyle = STYLE_LIST,
                playableChildStyle = STYLE_LIST,
                artBytes = liveIcon,
                groupTitle = "Pokład K-2049"
            ),
            browsableTabOrFolder(
                id = COCKPIT_ROUTE_MATCH,
                title = "⏱ Dopasuj podcast do trasy",
                sub = "Krótki dojazd (do 22 min) • Średnia trasa • Długa trasa (50+ min)",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                browsableChildStyle = STYLE_LIST,
                playableChildStyle = STYLE_LIST,
                artBytes = timerIcon,
                groupTitle = "Pokład K-2049"
            ),
            browsableTabOrFolder(
                id = COCKPIT_BOOKMARKS,
                title = "★ Zakładki z trasy ($bmCount)",
                sub = "Zapisane myśli z podcastów (-15 s) i utwory z wysokością n.p.m.",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                browsableChildStyle = STYLE_LIST,
                playableChildStyle = STYLE_LIST,
                artBytes = bmIcon,
                groupTitle = "Pokład K-2049"
            ),
            browsableTabOrFolder(
                id = TAB_RECENT_RADIOS,
                title = "Ostatnio słuchane stacje",
                sub = "Szybki powrót do ostatnich rozgłośni",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                browsableChildStyle = STYLE_GRID,
                playableChildStyle = STYLE_GRID,
                artBytes = recentIcon,
                groupTitle = "Historia radia"
            )
        )
    }

    fun buildRouteDurationBuckets(): List<MediaItem> {
        val timerIcon = MajsterCarHudCoverRenderer.getCarFolderIconBytes(MajsterCarHudCoverRenderer.ICON_ROUTE_TIMER)
        return listOf(
            browsableTabOrFolder(
                id = ROUTE_BUCKET_SHORT,
                title = "⏱ Krótka trasa — do 22 minut",
                sub = "Odcinki i końcówki w sam raz na szybki dojazd",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                browsableChildStyle = STYLE_LIST,
                playableChildStyle = STYLE_LIST,
                artBytes = timerIcon
            ),
            browsableTabOrFolder(
                id = ROUTE_BUCKET_MEDIUM,
                title = "🚗 Średnia trasa — 22 do 50 minut",
                sub = "Odcinki dopasowane do półgodzinnej lub 45-minutowej jazdy",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                browsableChildStyle = STYLE_LIST,
                playableChildStyle = STYLE_LIST,
                artBytes = timerIcon
            ),
            browsableTabOrFolder(
                id = ROUTE_BUCKET_LONG,
                title = "🛣 Długa trasa — powyżej 50 minut",
                sub = "Długie rozmowy, reportaże i wywiady na autostradę",
                mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                browsableChildStyle = STYLE_LIST,
                playableChildStyle = STYLE_LIST,
                artBytes = timerIcon
            )
        )
    }

    /**
     * Równolegle sonduje polskie stacje (Ulubione + Katalog) i wystawia listę aktualnie granych utworów
     * z pominięciem stacji, na których leci blok reklamowy.
     */
    suspend fun scanLiveOnAirItems(context: Context): List<MediaItem> = coroutineScope {
        data class ProbeTarget(val name: String, val sub: String, val url: String, val artUrl: String, val preset: RadioPreset?)

        val targets = ArrayList<ProbeTarget>(18)
        val seen = HashSet<String>()

        FavoritesAndRecentsStore.getFavoriteRadios(context).forEach { fav ->
            val preset = Catalog.radios.firstOrNull { it.name.equals(fav.name, ignoreCase = true) }
            val url = preset?.streamUrl ?: fav.streamUrl
            if (url.startsWith("http") && seen.add(normalizePl(fav.name))) {
                targets.add(ProbeTarget(fav.name, fav.subtitle, url, fav.artworkUrl, preset))
            }
        }
        Catalog.radios.forEach { r ->
            if (targets.size < 16 && r.streamUrl.startsWith("http") && seen.add(normalizePl(r.name))) {
                targets.add(ProbeTarget(r.name, r.subtitle, r.streamUrl, r.artworkUrl, r))
            }
        }

        val scanned = targets.map { t ->
            async(Dispatchers.IO) {
                val raw = withTimeoutOrNull(2_400L) { RadioRdsAndTrackArtEngine.probeIcyStreamTitleOnce(t.url) }
                val track = if (!raw.isNullOrBlank()) {
                    RadioRdsAndTrackArtEngine.parseAndCleanRdsTrack(raw, t.name)
                } else null
                t to track
            }
        }.awaitAll()

        val itemsWithMusic = ArrayList<MediaItem>()
        val itemsFallback = ArrayList<MediaItem>()

        for ((t, track) in scanned) {
            if (track != null) {
                val artBytes = t.preset?.let { CarArtGenerator.getRadioLogoBytes(it) }
                    ?: OnlineArtworkCache.getCachedBytes(context, t.artUrl)
                    ?: CarArtGenerator.getOnlineStationFallbackBytes(t.name)
                val mediaId = if (t.preset != null) {
                    "radio:${t.preset.name}"
                } else {
                    val eN = URLEncoder.encode(t.name, "UTF-8")
                    val eS = URLEncoder.encode(t.sub, "UTF-8")
                    val eU = URLEncoder.encode(t.url, "UTF-8")
                    val eA = URLEncoder.encode(t.artUrl, "UTF-8")
                    "online_radio:$eN:::$eS:::$eU:::$eA"
                }
                val meta = MediaMetadata.Builder()
                    .setTitle("🎵 ${track.displayLine}")
                    .setSubtitle("🟢 Teraz w: ${t.name}")
                    .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setExtras(Bundle().apply {
                        putBoolean("is_podcast", false)
                        putString(EXTRA_GROUP_TITLE_HINT, "Grają teraz muzykę (bez reklam)")
                    })
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .build()
                itemsWithMusic.add(MediaItem.Builder().setMediaId(mediaId).setMediaMetadata(meta).build())
            } else if (t.preset != null) {
                itemsFallback.add(buildRadioPlayableItem(t.preset, groupTitle = "Pozostałe stacje na żywo"))
            }
        }
        itemsWithMusic + itemsFallback
    }

    /**
     * Buduje listę odcinków dopasowanych do pozostałego czasu jazdy (Offline + rozpoczęte + ulubione kanały).
     */
    suspend fun buildRouteMatchedItems(context: Context, bucketId: String): List<MediaItem> {
        val minMinutes: Int
        val maxMinutes: Int
        when (bucketId) {
            ROUTE_BUCKET_SHORT -> { minMinutes = 2; maxMinutes = 22 }
            ROUTE_BUCKET_MEDIUM -> { minMinutes = 22; maxMinutes = 50 }
            else -> { minMinutes = 50; maxMinutes = 600 }
        }

        data class Candidate(
            val preset: PodcastPreset,
            val ep: EpisodeItem,
            val remainingMin: Int,
            val isOffline: Boolean,
            val isResumed: Boolean
        )

        val candidates = ArrayList<Candidate>()
        val seenUrls = HashSet<String>()

        // 1. Pobrane odcinki Offline (priorytet na trasę bez zasięgu)
        for (off in MajsterOfflineStore.getAllEntries(context)) {
            val saved = PodcastHistoryStore.getForEpisode(context, off.audioUrl, off.episodeTitle)
            if (saved?.isCompleted == true) continue
            val remMs = when {
                saved != null && saved.remainingMs > 0L -> saved.remainingMs
                off.durationMs > 0L -> off.durationMs - (saved?.positionMs ?: 0L)
                else -> 0L
            }
            val remMin = (remMs / 60_000L).toInt()
            if (remMin in minMinutes..maxMinutes && seenUrls.add(off.audioUrl)) {
                candidates.add(
                    Candidate(
                        preset = off.toPodcastPreset(context),
                        ep = off.toEpisodeItem(),
                        remainingMin = remMin,
                        isOffline = true,
                        isResumed = (saved?.positionMs ?: 0L) > 15_000L
                    )
                )
            }
        }

        // 2. Rozpoczęte odcinki z historii słuchania
        for (saved in PodcastHistoryStore.getAll(context)) {
            if (saved.isCompleted || saved.remainingMs <= 0L) continue
            val remMin = (saved.remainingMs / 60_000L).toInt()
            if (remMin in minMinutes..maxMinutes && seenUrls.add(saved.audioUrl)) {
                val preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(context, saved.podcastName, saved.artworkUrl)
                candidates.add(
                    Candidate(
                        preset = preset,
                        ep = EpisodeItem(saved.episodeTitle, saved.audioUrl, durationMs = saved.durationMs, artworkUrl = saved.artworkUrl),
                        remainingMin = remMin,
                        isOffline = MajsterOfflineStore.isDownloaded(context, saved.audioUrl),
                        isResumed = true
                    )
                )
            }
        }

        // 3. Świeże odcinki z ulubionych kanałów
        val favPods = FavoritesAndRecentsStore.getFavoritePodcastsList(context).take(5)
        for (pod in favPods) {
            val eps = MajsterStreamAndRssFetcher.getCachedEpisodesInstant(pod.name)
                ?: if (RadioCommander.hasActiveInternet(context)) RadioCommander.fetchPodcastEpisodesList(pod, maxCount = 15) else emptyList()
            for (ep in eps.take(12)) {
                if (PodcastHistoryStore.isEpisodeCompleted(context, ep.audioUrl, ep.title)) continue
                val saved = PodcastHistoryStore.getForEpisode(context, ep.audioUrl, ep.title)
                val remMs = if (saved != null && saved.remainingMs > 0L) saved.remainingMs else ep.durationMs
                val remMin = (remMs / 60_000L).toInt()
                if (remMin in minMinutes..maxMinutes && seenUrls.add(ep.audioUrl)) {
                    candidates.add(
                        Candidate(
                            preset = pod,
                            ep = ep,
                            remainingMin = remMin,
                            isOffline = MajsterOfflineStore.isDownloaded(context, ep.audioUrl),
                            isResumed = (saved?.positionMs ?: 0L) > 15_000L
                        )
                    )
                }
            }
        }

        return candidates.sortedWith(
            compareByDescending<Candidate> { it.isOffline }
                .thenByDescending { it.isResumed }
                .thenBy { it.remainingMin }
        ).take(30).map { c ->
            val encPod = encodePodcastChannelToken(c.preset)
            val encUrl = URLEncoder.encode(c.ep.audioUrl, "UTF-8")
            val encTitle = URLEncoder.encode(c.ep.title, "UTF-8")
            val sub = buildString {
                if (c.isOffline) append("⬇ Offline • ")
                if (c.isResumed) append("↺ Pozostało ${c.remainingMin} min • ")
                else append("⏱ ${c.remainingMin} min • ")
                append(c.preset.name)
            }
            val artBytes = OnlineArtworkCache.getCachedBytes(context, c.ep.artworkUrl.ifBlank { c.preset.artworkUrl })
                ?: CarArtGenerator.getPodcastLogoBytes(c.preset)

            val meta = MediaMetadata.Builder()
                .setTitle(c.ep.title)
                .setArtist(c.preset.name)
                .setSubtitle(sub)
                .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .setExtras(Bundle().apply { putBoolean("is_podcast", true) })
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .build()

            MediaItem.Builder()
                .setMediaId("route_ep:$encPod:::$encUrl:::$encTitle:::${c.ep.durationMs}")
                .setMediaMetadata(meta)
                .build()
        }
    }

    fun buildRouteBookmarksItems(context: Context): List<MediaItem> {
        val list = MajsterCarTelemetryAndBookmarks.getAllBookmarks(context)
        val bmIcon = MajsterCarHudCoverRenderer.getCarFolderIconBytes(MajsterCarHudCoverRenderer.ICON_BOOKMARK)
        return list.map { bm ->
            val cachedArt = OnlineArtworkCache.getCachedBytes(context, bm.artworkUrl)
            val sub = buildString {
                if (bm.isPodcast && bm.resumePositionMs > 0L) {
                    append("↺ od ${bm.resumePositionMs / 60_000L} min • ")
                }
                append(bm.createdAtLabel)
                if (bm.telemetryTag.isNotBlank()) append(" • ${bm.telemetryTag}")
            }
            val meta = MediaMetadata.Builder()
                .setTitle("★ ${bm.itemTitle}")
                .setArtist(bm.channelName)
                .setSubtitle(sub)
                .setArtworkData(cachedArt ?: bmIcon, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .setExtras(Bundle().apply { putBoolean("is_podcast", bm.isPodcast) })
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .build()
            MediaItem.Builder()
                .setMediaId("car_bm:${bm.id}")
                .setMediaMetadata(meta)
                .build()
        }
    }

    fun encodePodcastChannelToken(p: PodcastPreset): String {
        OnlineCatalogRepository.registerPodcast(p)
        return listOf(p.name, p.rssUrls.firstOrNull().orEmpty(), p.artworkUrl, p.itunesId)
            .joinToString("|") { URLEncoder.encode(it, "UTF-8") }
    }

    fun decodePodcastChannelId(context: Context, token: String): PodcastPreset {
        if (!token.contains("|")) {
            return OnlineCatalogRepository.findPodcastByName(context, token)
                ?: OnlineCatalogRepository.buildDynamicPodcastPreset(token, "Polski Podcast", "")
        }
        val parts = token.split("|")
        val name = URLDecoder.decode(parts.getOrNull(0).orEmpty(), "UTF-8").ifBlank { "Podcast" }
        val rss = URLDecoder.decode(parts.getOrNull(1).orEmpty(), "UTF-8")
        val art = URLDecoder.decode(parts.getOrNull(2).orEmpty(), "UTF-8")
        val id = URLDecoder.decode(parts.getOrNull(3).orEmpty(), "UTF-8")
        OnlineCatalogRepository.findPodcastByName(context, name)?.let { existing ->
            if (existing.rssUrls.isNotEmpty() || existing.itunesId.isNotBlank() || rss.isBlank()) return existing
        }
        return OnlineCatalogRepository.buildDynamicPodcastPreset(name, "Polski Podcast", rss, art, id).also {
            OnlineCatalogRepository.registerPodcast(it)
        }
    }

    fun buildRadioPlayableItem(r: RadioPreset, groupTitle: String? = null): MediaItem {
        val art = CarArtGenerator.getRadioLogoBytes(r)
        val extras = Bundle().apply {
            putBoolean("is_podcast", false)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(r.name)
            .setSubtitle(r.subtitle)
            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setExtras(extras)
            .setIsBrowsable(false)
            .setIsPlayable(true)
        return MediaItem.Builder().setMediaId("radio:${r.name}").setMediaMetadata(meta.build()).build()
    }

    fun buildOnlineRadioPlayableItem(
        context: Context,
        name: String,
        subtitle: String,
        streamUrl: String,
        artworkUrl: String = "",
        groupTitle: String? = null
    ): MediaItem {
        val encName = URLEncoder.encode(name, "UTF-8")
        val encSub = URLEncoder.encode(subtitle, "UTF-8")
        val encUrl = URLEncoder.encode(streamUrl, "UTF-8")
        val encArt = URLEncoder.encode(artworkUrl, "UTF-8")
        val extras = Bundle().apply {
            putBoolean("is_podcast", false)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(name)
            .setSubtitle(subtitle.ifBlank { "Polskie Radio Online" })
            .setExtras(extras)
            .setIsBrowsable(false)
            .setIsPlayable(true)
        val cachedBytes = OnlineArtworkCache.getCachedBytes(context, artworkUrl)
        when {
            cachedBytes != null -> {
                meta.setArtworkData(cachedBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                if (artworkUrl.startsWith("https://")) meta.setArtworkUri(Uri.parse(artworkUrl))
            }
            artworkUrl.startsWith("https://") -> meta.setArtworkUri(Uri.parse(artworkUrl))
            else -> meta.setArtworkData(CarArtGenerator.getOnlineStationFallbackBytes(name), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder().setMediaId("online_radio:$encName:::$encSub:::$encUrl:::$encArt").setMediaMetadata(meta.build()).build()
    }

    fun buildPodcastChannelBrowsableItem(context: Context, p: PodcastPreset, groupTitle: String? = null): MediaItem {
        val extras = Bundle().apply {
            putBoolean("is_podcast", true)
            putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(p.name)
            .setSubtitle(p.subtitle)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setExtras(extras)
        val cachedBytes = OnlineArtworkCache.getCachedBytes(context, p.artworkUrl)
        when {
            cachedBytes != null -> {
                meta.setArtworkData(cachedBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                if (p.artworkUrl.startsWith("https://")) meta.setArtworkUri(Uri.parse(p.artworkUrl))
            }
            p.artworkUrl.startsWith("https://") -> meta.setArtworkUri(Uri.parse(p.artworkUrl))
            else -> meta.setArtworkData(CarArtGenerator.getPodcastLogoBytes(p), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder().setMediaId("pod_chan:${encodePodcastChannelToken(p)}").setMediaMetadata(meta.build()).build()
    }

    fun browsableTabOrFolder(
        id: String,
        title: String,
        sub: String,
        mediaType: Int,
        browsableChildStyle: Int,
        playableChildStyle: Int,
        artBytes: ByteArray,
        groupTitle: String? = null
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_BROWSABLE_HINT, browsableChildStyle)
            putInt(EXTRA_PLAYABLE_HINT, playableChildStyle)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(sub)
                    .setMediaType(mediaType)
                    .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    fun performAutoLibrarySearch(context: Context, rawQuery: String): List<MediaItem> {
        val q = rawQuery.trim()
        val norm = normalizePl(q)
        if (norm.isBlank()) {
            return Catalog.radios.take(8).map { buildRadioPlayableItem(it, groupTitle = "Stacje radiowe") }
        }
        val out = mutableListOf<MediaItem>()

        Catalog.radios.filter { r ->
            normalizePl(r.name).contains(norm) || normalizePl(r.subtitle).contains(norm) ||
                r.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { out.add(buildRadioPlayableItem(it, groupTitle = "Stacje radiowe")) }

        RadioCommander.searchRadioBrowserStations(q, limit = 16).forEach { hit ->
            val exists = out.any { normalizePl(it.mediaMetadata.title?.toString()) == normalizePl(hit.name) }
            if (!exists) {
                out.add(buildOnlineRadioPlayableItem(context, hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl, groupTitle = "Stacje radiowe"))
            }
        }

        Catalog.podcasts.filter { p ->
            normalizePl(p.name).contains(norm) || normalizePl(p.subtitle).contains(norm) ||
                p.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { p -> out.add(buildPodcastChannelBrowsableItem(context, p, groupTitle = "Polskie Podcasty")) }

        OnlineCatalogRepository.searchItunesPodcastsOnline(q, limit = 16, strictPolishOnly = true).forEach { pod ->
            val exists = out.any { normalizePl(it.mediaMetadata.title?.toString()) == normalizePl(pod.name) }
            if (!exists) {
                out.add(buildPodcastChannelBrowsableItem(context, pod, groupTitle = "Polskie Podcasty"))
            }
        }

        OnlineArtworkCache.prefetchUrlsInBackground(context, out.mapNotNull { it.mediaMetadata.artworkUri?.toString() })
        return out.take(40)
    }

    fun paginate(list: List<MediaItem>, page: Int, pageSize: Int): List<MediaItem> {
        if (pageSize <= 0) return list
        val from = (page.coerceAtLeast(0) * pageSize).coerceAtMost(list.size)
        val to = (from + pageSize).coerceAtMost(list.size)
        return list.subList(from, to)
    }
}
