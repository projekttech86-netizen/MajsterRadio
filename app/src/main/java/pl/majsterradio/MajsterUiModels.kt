package pl.majsterradio

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.View
import android.view.inputmethod.InputMethodManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Zakładki głównego ekranu MajsterRadio (K-2049).
 */
enum class MainTab {
    RADIO,
    PODCASTS,
    SEARCH
}

/**
 * Pojedynczy kafelek w siatce dwukolumnowej (Radio lub Kanał Podcastu).
 */
sealed class GridTileEntry {
    data class PresetRadio(val preset: RadioPreset) : GridTileEntry()

    data class OnlineRadio(
        val name: String,
        val subtitle: String,
        val streamUrl: String,
        val artworkUrl: String,
        val variants: List<StreamVariant> = emptyList()
    ) : GridTileEntry()

    data class PodcastChannel(val preset: PodcastPreset) : GridTileEntry()
}

/**
 * Wiersze wyświetlane w głównej liście ListView (MajsterRowsAdapter).
 */
sealed class UiRow {
    data class SectionBanner(
        val title: String,
        val subtitle: String = "",
        val showBackToCategories: Boolean = false,
        val podcastForFavToggle: PodcastPreset? = null
    ) : UiRow()

    data class TwoColumnTiles(
        val left: GridTileEntry,
        val right: GridTileEntry?
    ) : UiRow()

    data class EpisodeCard(
        val podcast: PodcastPreset,
        val episode: EpisodeItem,
        val index: Int
    ) : UiRow()

    data class SavedEpisodeCard(
        val saved: SavedProgress
    ) : UiRow()

    data class OfflineEpisodeCard(
        val entry: OfflineEpisodeEntry
    ) : UiRow()

    data class StatusInfo(
        val message: String
    ) : UiRow()
}

/**
 * Zapamiętany stan przewijania katalogu (dokładny powrót w to samo miejsce listy).
 */
data class SavedScrollState(
    val firstVisiblePos: Int,
    val topOffsetPx: Int,
    val cachedRows: List<UiRow>
)

/**
 * Lekkie funkcje pomocnicze UI współdzielone między modułami widoków.
 */
object MajsterUiUtils {

    fun dp(context: Context, value: Int): Int =
        K2049ClassicPalette.dp(context, value)

    fun dpF(context: Context, value: Float): Float =
        K2049ClassicPalette.dpF(context, value)

    fun formatClockMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%d:%02d", m, s)
        }
    }

    fun formatShortPubDate(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val noDayName = trimmed.substringAfter(", ", trimmed)
        val tokens = noDayName.split(Regex("\\s+")).filter { it.isNotBlank() }
        return if (tokens.size >= 3 && tokens[0].all { it.isDigit() }) {
            "${tokens[0]} ${tokens[1]} ${tokens[2]}"
        } else {
            trimmed.take(16)
        }
    }

    fun hasActiveInternet(context: Context): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork
        val caps = if (net != null) cm.getNetworkCapabilities(net) else null
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: Throwable) {
        true
    }

    fun isCurrentEpisodeOffline(context: Context): Boolean {
        if (!RadioCommander.isPodcastMode) return false
        val url = RadioCommander.currentEpisode?.audioUrl.orEmpty()
        return url.isNotBlank() && MajsterOfflineStore.isDownloaded(context, url)
    }

    fun isEntryCurrentlyActive(entry: GridTileEntry): Boolean {
        return when (entry) {
            is GridTileEntry.PresetRadio -> !RadioCommander.isPodcastMode &&
                RadioCommander.currentStationTitle.equals(entry.preset.name, ignoreCase = true)
            is GridTileEntry.OnlineRadio -> !RadioCommander.isPodcastMode &&
                RadioCommander.currentStationTitle.equals(entry.name, ignoreCase = true)
            is GridTileEntry.PodcastChannel -> RadioCommander.isPodcastMode &&
                (RadioCommander.currentPodcastPreset?.name ?: RadioCommander.currentStationTitle)
                    .equals(entry.preset.name, ignoreCase = true)
        }
    }

    fun pairIntoTwoColumns(entries: List<GridTileEntry>): List<UiRow> {
        val out = ArrayList<UiRow>((entries.size + 1) / 2)
        var i = 0
        while (i < entries.size) {
            val left = entries[i]
            val right = entries.getOrNull(i + 1)
            out.add(UiRow.TwoColumnTiles(left, right))
            i += 2
        }
        return out
    }

    fun hideKeyboard(context: Context, view: View) {
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }
}

/**
 * Natychmiastowy (0 ms) pamiętnik odcinków RAM + SharedPreferences dla płynnego otwierania kanałów.
 */
object MajsterEpisodeUiCache {
    private const val PREF_CORE_RSS = "k2049_rss_episodes_cache_v2"
    private const val PREF_UI_EPISODES = "majster_ep_ui_cache_v1"

    private val ramCache = ConcurrentHashMap<String, List<EpisodeItem>>()

    fun getInstantCachedEpisodes(context: Context, preset: PodcastPreset): List<EpisodeItem> {
        val key = normalizePl(preset.name)
        if (key.isBlank()) return emptyList()
        ramCache[key]?.takeIf { it.isNotEmpty() }?.let { return it }

        return try {
            val raw = context.getSharedPreferences(PREF_CORE_RSS, Context.MODE_PRIVATE)
                .getString("eps_$key", null)
                ?: context.getSharedPreferences(PREF_UI_EPISODES, Context.MODE_PRIVATE)
                    .getString("eps_$key", null)
                ?: return MajsterOfflineStore.getEntriesForPodcast(context, preset.name)
                    .map { it.toEpisodeItem() }

            val arr = JSONArray(raw)
            val out = ArrayList<EpisodeItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val u = o.optString("u")
                if (u.startsWith("http")) {
                    out.add(
                        EpisodeItem(
                            title = o.optString("t", "Odcinek #${i + 1}"),
                            audioUrl = u,
                            pubDate = o.optString("p", ""),
                            durationLabel = o.optString("dl", ""),
                            description = o.optString("desc", ""),
                            durationMs = o.optLong("dm", 0L),
                            artworkUrl = o.optString("art", "")
                        )
                    )
                }
            }
            if (out.isNotEmpty()) {
                ramCache[key] = out
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun saveInstantCachedEpisodes(context: Context, preset: PodcastPreset, list: List<EpisodeItem>) {
        val key = normalizePl(preset.name)
        if (key.isBlank() || list.isEmpty()) return
        ramCache[key] = list
        runCatching {
            val arr = JSONArray()
            list.take(60).forEach { ep ->
                arr.put(
                    JSONObject().apply {
                        put("t", ep.title)
                        put("u", ep.audioUrl)
                        put("p", ep.pubDate)
                        put("dl", ep.durationLabel)
                        put("desc", ep.description.take(1800))
                        put("dm", ep.durationMs)
                        put("art", ep.artworkUrl)
                    }
                )
            }
            context.getSharedPreferences(PREF_UI_EPISODES, Context.MODE_PRIVATE)
                .edit()
                .putString("eps_$key", arr.toString())
                .putLong("ts_$key", System.currentTimeMillis())
                .apply()
        }
    }
}
