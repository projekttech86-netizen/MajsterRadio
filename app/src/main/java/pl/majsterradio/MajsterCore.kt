package pl.majsterradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.AudioAttributes as SysAudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.text.Normalizer
import java.util.Locale
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin
import kotlin.math.sqrt

const val ACTION_UI_UPDATE = "pl.majsterradio.ACTION_UI_UPDATE"
const val EXTRA_STATUS_TEXT = "status_text"

operator fun Boolean.invoke(): Boolean = this

fun hasBluetoothHeadsetConnected(): Boolean =
    RadioCommander.hasBluetoothHeadsetConnected(RadioCommander.appContext)

fun hasBluetoothHeadsetConnected(ctx: Context?): Boolean =
    RadioCommander.hasBluetoothHeadsetConnected(ctx)

var pausedForActiveJoi: Boolean
    get() = RadioCommander.pausedForActiveJoi
    set(value) { RadioCommander.pausedForActiveJoi = value }

fun normalizePl(text: String): String {
    if (text.isBlank()) return ""
    val replaced = text.lowercase(Locale.ROOT)
        .replace('ł', 'l')
        .replace('ą', 'a')
        .replace('ć', 'c')
        .replace('ę', 'e')
        .replace('ń', 'n')
        .replace('ó', 'o')
        .replace('ś', 's')
        .replace('ź', 'z')
        .replace('ż', 'z')
    val decomposed = Normalizer.normalize(replaced, Normalizer.Form.NFD)
    return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

@JvmName("normalizePlExt")
fun String.normalizePl(): String = normalizePl(this)

data class RadioPreset(
    val code: String = "",
    val name: String,
    val subtitle: String = "",
    val directUrls: List<String> = emptyList(),
    val artworkUrl: String = "",
    val aliases: List<String> = emptyList(),
    val accentHex: String = "#00E5FF"
) {
    val title: String get() = name
    val streamUrl: String get() = directUrls.firstOrNull().orEmpty()
    val keywords: List<String> get() = aliases
}

data class PodcastPreset(
    val name: String,
    val subtitle: String = "",
    val rssUrls: List<String> = emptyList(),
    val artworkUrl: String = "",
    val searchQuery: String = name,
    val appleId: String = "",
    val aliases: List<String> = emptyList(),
    val accentHex: String = "#FFB300",
    val feedUrl: String = rssUrls.firstOrNull().orEmpty(),
    val code: String = ""
) {
    val title: String get() = name
    val keywords: List<String> get() = aliases
    val allFeeds: List<String>
        get() = (listOf(feedUrl) + rssUrls).map { it.trim() }.filter { it.isNotBlank() }.distinct()
}

data class PodcastCategory(
    val id: String,
    val title: String,
    val queries: List<String>,
    val blockedKeywords: List<String> = emptyList(),
    val accentHex: String = "#FFB300"
) {
    val name: String get() = title
    val label: String get() = title
}

data class EpisodeItem(
    val title: String,
    val audioUrl: String,
    val pubDateMillis: Long = 0L,
    val durationSec: Long = 0L,
    val description: String = "",
    val artworkUrl: String = "",
    val episodeNumber: Int? = null,
    val accentHex: String = "#FFB300"
)

data class SavedProgress(
    val episodeKey: String = "",
    val podcastName: String = "",
    val episodeTitle: String = "",
    val audioUrl: String = "",
    val artworkUrl: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val updatedAt: Long = updatedAtMs,
    val accentHex: String = "#FFB300",
    val feedUrl: String = ""
) {
    val title: String get() = episodeTitle
}

data class JoiDecision(
    val action: String,
    val query: String = "",
    val seekDeltaSec: Long = 0L,
    val speed: Float = 1.0f,
    val index: Int = -1
)

object Catalog {
    val radios: List<RadioPreset> = listOf(
        RadioPreset("357", "Radio 357", "Polskie radio autorskie", listOf("https://stream.rcs.revma.com/ye5kghkgcm0uv"), "https://radio357.pl/wp-content/uploads/2020/10/cropped-favicon-192x192.png", listOf("357", "trzysta piecdziesiat siedem")),
        RadioPreset("RNS", "Radio Nowy Świat", "Muzyka i publicystyka", listOf("https://stream.rcs.revma.com/ypqt40u0x1zuv"), "https://nowyswiat.online/favicon.ico", listOf("nowy swiat", "rns")),
        RadioPreset("RMF", "RMF FM", "Fakty i muzyka", listOf("https://rs6-krk2.rmfstream.pl/RMFFM48", "http://195.150.20.242:8000/rmf_fm"), "https://www.rmf.fm/assets/images/favicon/apple-icon-180x180.png", listOf("rmf", "rmf fm")),
        RadioPreset("ZET", "Radio ZET", "Siła muzyki", listOf("https://zt02.cdn.eurozet.pl/zet-net.mp3"), "https://gfx.radiozet.pl/var/radiozet/storage/images/favicon.png", listOf("zet", "zetka")),
        RadioPreset("ANT", "Antyradio", "Najlepszy rock na świecie", listOf("https://an01.cdn.eurozet.pl/ant-waw.mp3"), "", listOf("antyradio", "anty radio", "rock")),
        RadioPreset("TOK", "TOK FM", "Pierwsze radio informacyjne", listOf("https://radiostream.pl/tuba10-1.mp3"), "", listOf("tok", "tok fm")),
        RadioPreset("PR3", "Polskie Radio Trójka", "Program 3 PR", listOf("https://stream3.polskieradio.pl:8954/"), "", listOf("trojka", "program trzeci")),
        RadioPreset("PR24", "Polskie Radio 24", "Informacje 24h", listOf("https://stream3.polskieradio.pl:8080/"), "", listOf("polskie radio 24", "pr24")),
        RadioPreset("ESKAROCK", "Eska ROCK", "Rock i alternatywa", listOf("https://ic1.smcdn.pl/5380-1.mp3"), "", listOf("eska rock")),
        RadioPreset("RMFCL", "RMF Classic", "Muzyka filmowa i klasyczna", listOf("https://rs6-krk2.rmfstream.pl/RMFCLASSIC48"), "", listOf("rmf classic", "klasyka")),
        RadioPreset("RMFMAXX", "RMF MAXX", "Hity na czasie", listOf("https://rs6-krk2.rmfstream.pl/RMFMAXX48"), "", listOf("rmf maxx", "maxx")),
        RadioPreset("CHILLI", "Chillizet", "Chillout & Jazz", listOf("https://ch01.cdn.eurozet.pl/chi-net.mp3"), "", listOf("chillizet", "chilli")),
        RadioPreset("ZLOTE", "Radio Złote Przeboje", "Przeboje lat 80. i 90.", listOf("https://radiostream.pl/tuba9-1.mp3"), "", listOf("zlote przeboje")),
        RadioPreset("KAMPUS", "Radio Kampus", "97,1 FM Warszawa", listOf("https://stream.radiokampus.fm/kampus"), "", listOf("kampus")),
        RadioPreset("ROCKSERWIS", "Rockserwis FM", "Muzyka z klimatem", listOf("https://stream.open.fm/379"), "", listOf("rockserwis"))
    )

    val podcasts: List<PodcastPreset> = listOf(
        PodcastPreset("Przemek Górczyk Podcast", "Rozmowy z ekspertami • Przemek Górczyk", listOf("https://anchor.fm/s/1389535c/podcast/rss"), searchQuery = "Przemek Górczyk Podcast", appleId = "1570490820", aliases = listOf("gorczyk", "przemek gorczyk", "gorczyka")),
        PodcastPreset("Dział Zagraniczny", "Reportaże ze świata • Maciej Okraszewski", listOf("https://feeds.buzzsprout.com/1735217.rss"), searchQuery = "Dział Zagraniczny", appleId = "1478073602", aliases = listOf("dzial zagraniczny", "okraszewski")),
        PodcastPreset("Raport o stanie świata", "Dariusz Rosiak • Wydarzenia na świecie", listOf("https://feeds.megaphone.fm/raportostanieswiata", "https://anchor.fm/s/155d69b8/podcast/rss"), searchQuery = "Raport o stanie świata Dariusz Rosiak", appleId = "1502849623", aliases = listOf("raport o stanie swiata", "rosiak")),
        PodcastPreset("WojewódzkiKędzierski", "Kuba Wojewódzki i Piotr Kędzierski", emptyList(), searchQuery = "WojewódzkiKędzierski", appleId = "1614256958", aliases = listOf("wojewodzki", "kedzierski")),
        PodcastPreset("Podsiadło Kotarski", "Dawid Podsiadło i Radek Kotarski", emptyList(), searchQuery = "Podsiadło Kotarski", appleId = "1554646158", aliases = listOf("podsiadlo", "kotarski")),
        PodcastPreset("Kryminatorium", "Marcin Myszka • Sprawy kryminalne", listOf("https://anchor.fm/s/c61c6e8/podcast/rss"), searchQuery = "Kryminatorium Marcin Myszka", appleId = "1406636619", aliases = listOf("kryminatorium", "myszka")),
        PodcastPreset("Żurnalista - Rozmowy bez kompromisów", "Wywiady • Żurnalista", emptyList(), searchQuery = "Żurnalista", appleId = "1570933537", aliases = listOf("zurnalista")),
        PodcastPreset("didaskalia", "Patrycjusz Wyżga • Geopolityka i gospodarka", emptyList(), searchQuery = "didaskalia Patrycjusz Wyżga", appleId = "1645529050", aliases = listOf("didaskalia", "wyzga")),
        PodcastPreset("Imponderabilia", "Karol Paciorek • Rozmowy bez pośpiechu", emptyList(), searchQuery = "Imponderabilia Karol Paciorek", aliases = listOf("imponderabilia", "paciorek")),
        PodcastPreset("Radio Naukowe", "Karolina Głowacka • Nauka po polsku", listOf("https://radionaukowe.pl/feed/podcast/"), searchQuery = "Radio Naukowe Karolina Głowacka", appleId = "1539884506", aliases = listOf("radio naukowe", "glowacka")),
        PodcastPreset("Nauka XXI wieku", "Borys Kozielski • Nauka i kosmos", emptyList(), searchQuery = "Nauka XXI wieku", appleId = "1163281884", aliases = listOf("nauka xxi wieku")),
        PodcastPreset("Na Wschód od Bliskiego Wschodu", "Dr Wojciech Szewko • Bliski Wschód", emptyList(), searchQuery = "Wojciech Szewko", aliases = listOf("szewko", "wojciech szewko", "na wschod")),
        PodcastPreset("Historia Realna", "Piotr Zychowicz • Historia i geopolityka", emptyList(), searchQuery = "Historia Realna Piotr Zychowicz", aliases = listOf("historia realna", "zychowicz")),
        PodcastPreset("Brzmienie Świata z lotu Drobia", "Jarosław Kociszewski • Sprawy międzynarodowe", emptyList(), searchQuery = "Brzmienie Świata z lotu Drobia", aliases = listOf("brzmienie swiata", "z lotu drobia")),
        PodcastPreset("7 metrów pod ziemią", "Rafał Gębura • Wywiady", emptyList(), searchQuery = "7 metrów pod ziemią Rafał Gębura", aliases = listOf("7 metrow pod ziemia", "gebura")),
        PodcastPreset("Stan Wyjątkowy", "Onet • Kulisy polskiej polityki", emptyList(), searchQuery = "Stan Wyjątkowy Onet", aliases = listOf("stan wyjatkowy")),
        PodcastPreset("Dwie Lewe Ręce", "Jakub Dymek i Marcin Giełzak", emptyList(), searchQuery = "Dwie Lewe Ręce", aliases = listOf("dwie lewe rece", "dymek", "gielzak")),
        PodcastPreset("Ośrodek Studiów Wschodnich", "OSW • Analizy międzynarodowe", emptyList(), searchQuery = "Ośrodek Studiów Wschodnich OSW", aliases = listOf("osw", "osrodek studiow wschodnich"))
    )

    val podcastCategories: List<PodcastCategory> get() = OnlineCatalogRepository.categories
}

object OnlineCatalogRepository {
    val categories: List<PodcastCategory> = listOf(
        PodcastCategory("top_pl", "Top Polska", listOf("polski podcast rozmowy", "wywiady polska", "podcast po polsku")),
        PodcastCategory("wywiady", "Rozmowy i Wywiady", listOf("wywiady rozmowy polska", "przemek gorczyk", "imponderabilia karol paciorek", "zurnalista rozmowy")),
        PodcastCategory("swiat", "Świat i Geopolityka", listOf("geopolityka polska", "dzial zagraniczny", "raport o stanie swiata", "osrodek studiow wschodnich")),
        PodcastCategory("nauka", "Nauka i Kosmos", listOf("radio naukowe", "nauka kosmos fizyka po polsku", "astronomia nauka polska", "wszechnica"), blockedKeywords = listOf("cejrowski", "horoskop", "ezoteryk", "tarot", "astrologia")),
        PodcastCategory("historia", "Historia", listOf("historia polski podcast", "ciekawostki historyczne", "historia realna", "podcast historyczny")),
        PodcastCategory("kryminalne", "Kryminalne", listOf("kryminatorium", "zagadki kryminalne polska", "sprawy kryminalne podcast", "archiwum zbrodni")),
        PodcastCategory("technologia", "Technologia i IT", listOf("technologia po polsku", "cyberbezpieczenstwo polska", "sztuczna inteligencja polska", "programowanie po polsku")),
        PodcastCategory("biznes", "Biznes i Finanse", listOf("finanse osobiste polska", "gospodarka ekonomia podcast", "inwestowanie gielda polska")),
        PodcastCategory("psychologia", "Psychologia i Zdrowie", listOf("strefa psyche swps", "psychologia rozmowy polska", "zdrowie psychiczne podcast"))
    )

    val podcastCategories: List<PodcastCategory> get() = categories

    private val categoryCache = ConcurrentHashMap<String, List<PodcastPreset>>()
    private val resolvedFeedCache = ConcurrentHashMap<String, String>()
    private val episodesCache = ConcurrentHashMap<String, Pair<Long, List<EpisodeItem>>>()
    private val topRadiosCache = ConcurrentHashMap<String, List<RadioPreset>>()
    private val knownRadioStreams = ConcurrentHashMap<String, RadioPreset>()

    private val polishCharsRegex = Regex("[ąćęłńóśźżĄĆĘŁŃÓŚŹŻ]")
    private val foreignNetworks = listOf(
        "new york times", "bbc", "npr", "ted talks", "joe rogan", "huberman", "lex fridman",
        "diary of a ceo", "steven bartlett", "modern wisdom", "tucker carlson", "crime junkie",
        "rotten mango", "call her daddy", "wall street journal", "economist", "financial times",
        "the guardian", "washington post", "wondery", "iheart", "gimlet", "barstool", "al jazeera",
        "duolingo", "6 minute english", "all ears english", "learn english", "luke's english",
        "spiegel", "zeit online", "france inter", "deutschlandfunk", "cadena ser", "el pais"
    )
    private val foreignWordsRegex = Regex(
        "\\b(the|with|your|from|about|daily|weekly|stories|guide|hosted|episode|episodes|murder|unsolved|mindset|wealth|morning|evening|global|english|deutsch|espanol|noticias|actualidad)\\b"
    )
    private val polishIndicatorsRegex = Regex(
        "\\b(polska|polski|polskie|polsce|polak|rozmowy|rozmowa|wywiad|wywiady|swiat|swiata|historia|historie|nauka|naukowe|kosmos|raport|dzial|zagraniczny|kryminalne|kryminatorium|zagadki|sprawy|zbrodni|sledztwo|polityka|stan|gospodarka|finanse|biznes|inwestowanie|psychologia|zdrowie|strefa|zycie|ludzie|kultura|ksiazki|technologia|programowanie|ciekawostki|wojna|wschod|wieku|metrow|ziemia|dwie|lewe|rece|zgrzyt|didaskalia|imponderabilia|zurnalista|radio|kanal|klub|onet|rmf|tok|polskie|przemek|maciej|dariusz|piotr|pawel|michal|krzysztof|tomasz|marcin|lukasz|jakub|kuba|dawid|radek|karol|kamil|bartek|bartosz|mateusz|szymon|wojciech|andrzej|marek|grzegorz|rafal|filip|borys|patrycjusz|jaroslaw|anna|karolina|katarzyna|kasia|magda|magdalena|agnieszka|joanna|marta|paulina|natalia|aleksandra|justyna|zuzanna)\\b"
    )
    private val polishSurnameRegex = Regex("\\b[a-z]{3,}(ski|ska|cki|cka|dzki|dzka|wicz|czyk|czak|niak|owski|owska|ewski|ewska|inski|inska)\\b")

    fun isPolishPodcast(name: String, subtitle: String, feedUrl: String = ""): Boolean {
        val rawCombined = "$name $subtitle"
        val norm = normalizePl(rawCombined)
        if (norm.isBlank()) return false
        if (Catalog.podcasts.any { normalizePl(it.name) == normalizePl(name) }) return true
        for (bad in foreignNetworks) {
            if (norm.contains(bad)) return false
        }
        val feedLower = feedUrl.lowercase(Locale.ROOT)
        if (feedLower.contains(".pl/") || feedLower.endsWith(".pl") ||
            feedLower.contains("polskieradio") || feedLower.contains("tokfm") ||
            feedLower.contains("rmf") || feedLower.contains("onet") || feedLower.contains("newonce")
        ) return true

        val hasPlDiacritics = polishCharsRegex.containsMatchIn(rawCombined)
        val hasPlWords = polishIndicatorsRegex.containsMatchIn(norm) || polishSurnameRegex.containsMatchIn(norm)
        val hasForeignWords = foreignWordsRegex.containsMatchIn(norm)

        if (hasForeignWords && !hasPlDiacritics && !hasPlWords) return false
        return hasPlDiacritics || hasPlWords
    }

    fun getCategoryPodcasts(categoryId: String): List<PodcastPreset> = fetchCategoryPodcasts(categoryId, 80)

    fun fetchCategoryPodcasts(category: PodcastCategory, limit: Int = 80): List<PodcastPreset> =
        fetchCategoryPodcasts(category.id, limit)

    fun fetchCategoryPodcasts(categoryId: String, limit: Int = 80): List<PodcastPreset> {
        categoryCache.get(categoryId)?.let { if (it.size >= 12) return it.take(limit) }
        val result = LinkedHashMap<String, PodcastPreset>()
        if (categoryId == "top_pl") {
            for (p in Catalog.podcasts) result.put(normalizePl(p.name), p)
            for (p in fetchAppleTopPoland(100)) {
                val key = normalizePl(p.name)
                val existing = result.get(key)
                if (existing == null) result.put(key, p)
                else if (existing.artworkUrl.isBlank() && p.artworkUrl.isNotBlank()) {
                    result.put(key, existing.copy(artworkUrl = p.artworkUrl, appleId = p.appleId.ifBlank { existing.appleId }))
                }
            }
            for (q in listOf("podcast polska", "rozmowy polska", "wywiady podcast")) {
                if (result.size >= limit) break
                for (p in queryItunesPodcasts(q, 60, strictPolish = true)) {
                    val key = normalizePl(p.name)
                    if (!result.containsKey(key)) result.put(key, p)
                }
            }
        } else {
            val cat = categories.firstOrNull { it.id == categoryId } ?: categories.first()
            for (q in cat.queries) {
                for (item in queryItunesPodcasts(q, 50, strictPolish = true)) {
                    val normAll = normalizePl("${item.name} ${item.subtitle}")
                    if (cat.blockedKeywords.none { normAll.contains(normalizePl(it)) }) {
                        val key = normalizePl(item.name)
                        if (!result.containsKey(key)) result.put(key, item)
                    }
                }
            }
        }
        val list = result.values.toList()
        if (list.isNotEmpty()) categoryCache.put(categoryId, list)
        return list.ifEmpty { Catalog.podcasts }.take(limit)
    }

    fun fetchAppleTopPoland(limit: Int = 100): List<PodcastPreset> {
        val out = ArrayList<PodcastPreset>()
        val urls = listOf(
            "https://rss.marketingtools.apple.com/api/v2/pl/podcasts/top/100/podcasts.json",
            "https://itunes.apple.com/pl/rss/toppodcasts/limit=100/json"
        )
        for (u in urls) {
            try {
                val req = Request.Builder().url(u).header("User-Agent", "MajsterRadio/2.7").build()
                RadioCommander.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return@use
                    val root = JSONObject(body)
                    if (root.has("feed")) {
                        val feed = root.getJSONObject("feed")
                        if (feed.has("results")) {
                            val arr = feed.getJSONArray("results")
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val name = o.optString("name").trim()
                                val artist = o.optString("artistName").trim()
                                val id = o.optString("id").trim()
                                val art = o.optString("artworkUrl100").replace("100x100", "600x600")
                                if (name.isNotBlank() && isPolishPodcast(name, artist)) {
                                    out.add(PodcastPreset(name = name, subtitle = artist, artworkUrl = art, searchQuery = name, appleId = id))
                                }
                            }
                        } else if (feed.has("entry")) {
                            val arr = feed.getJSONArray("entry")
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val name = o.optJSONObject("im:name")?.optString("label").orEmpty().trim()
                                val artist = o.optJSONObject("im:artist")?.optString("label").orEmpty().trim()
                                val id = o.optJSONObject("id")?.optJSONObject("attributes")?.optString("im:id").orEmpty().trim()
                                val imgs = o.optJSONArray("im:image")
                                val art = if (imgs != null && imgs.length() > 0) imgs.getJSONObject(imgs.length() - 1).optString("label") else ""
                                if (name.isNotBlank() && isPolishPodcast(name, artist)) {
                                    out.add(PodcastPreset(name = name, subtitle = artist, artworkUrl = art, searchQuery = name, appleId = id))
                                }
                            }
                        }
                    }
                }
                if (out.size >= 15) break
            } catch (_: Throwable) {}
        }
        return out.take(limit)
    }

    fun searchPodcastsOnline(query: String): List<PodcastPreset> {
        val qNorm = normalizePl(query)
        if (qNorm.isBlank()) return fetchCategoryPodcasts("top_pl", 80)
        val merged = LinkedHashMap<String, PodcastPreset>()
        for (local in Catalog.podcasts) {
            if (normalizePl(local.name).contains(qNorm) ||
                normalizePl(local.subtitle).contains(qNorm) ||
                local.aliases.any { normalizePl(it).contains(qNorm) }
            ) merged.put(normalizePl(local.name), local)
        }
        for (remote in queryItunesPodcasts(query, 60, strictPolish = false)) {
            val directQueryMatch = normalizePl(remote.name).contains(qNorm) || normalizePl(remote.subtitle).contains(qNorm)
            if (!isPolishPodcast(remote.name, remote.subtitle, remote.feedUrl) && !directQueryMatch) continue
            val key = normalizePl(remote.name)
            val cur = merged.get(key)
            if (cur == null) merged.put(key, remote)
            else if (cur.artworkUrl.isBlank() || cur.allFeeds.isEmpty()) {
                val combinedFeeds = (remote.allFeeds + cur.allFeeds).distinct()
                merged.put(key, cur.copy(
                    rssUrls = combinedFeeds,
                    feedUrl = combinedFeeds.firstOrNull().orEmpty(),
                    artworkUrl = cur.artworkUrl.ifBlank { remote.artworkUrl },
                    appleId = cur.appleId.ifBlank { remote.appleId }
                ))
            }
        }
        return merged.values.toList()
    }

    private fun queryItunesPodcasts(term: String, limit: Int, strictPolish: Boolean): List<PodcastPreset> {
        val list = ArrayList<PodcastPreset>()
        try {
            val url = "https://itunes.apple.com/search?term=${Uri.encode(term)}&country=PL&media=podcast&entity=podcast&limit=$limit"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.7").build()
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return emptyList()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val name = o.optString("collectionName").trim()
                    val artist = o.optString("artistName").trim()
                    val feed = o.optString("feedUrl").trim()
                    val art = o.optString("artworkUrl600").ifBlank { o.optString("artworkUrl100") }
                    val id = o.optLong("collectionId", 0L).let { if (it > 0L) it.toString() else "" }
                    if (name.isNotBlank() && feed.isNotBlank()) {
                        if (strictPolish && !isPolishPodcast(name, artist, feed)) continue
                        resolvedFeedCache.put(normalizePl(name), feed)
                        list.add(PodcastPreset(name = name, subtitle = artist, rssUrls = listOf(feed), feedUrl = feed, artworkUrl = art, searchQuery = name, appleId = id))
                    }
                }
            }
        } catch (_: Throwable) {}
        return list
    }

    private fun lookupAppleFeedById(appleId: String): Pair<String, String>? {
        if (appleId.isBlank()) return null
        try {
            val url = "https://itunes.apple.com/lookup?id=${Uri.encode(appleId)}&country=PL&entity=podcast"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.7").build()
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
                if (arr.length() > 0) {
                    val o = arr.getJSONObject(0)
                    val feed = o.optString("feedUrl").trim()
                    val art = o.optString("artworkUrl600").ifBlank { o.optString("artworkUrl100") }
                    if (feed.isNotBlank()) return feed to art
                }
            }
        } catch (_: Throwable) {}
        return null
    }

    fun fetchEpisodes(preset: PodcastPreset, maxItems: Int = 60): List<EpisodeItem> {
        val cacheKey = normalizePl(preset.name)
        val now = System.currentTimeMillis()
        episodesCache.get(cacheKey)?.let { cached ->
            if (now - cached.first < 5 * 60_000L && cached.second.isNotEmpty()) return cached.second.take(maxItems)
        }
        val candidateFeeds = LinkedHashSet<String>()
        resolvedFeedCache.get(cacheKey)?.let { if (it.isNotBlank()) candidateFeeds.add(it) }
        if (preset.appleId.isNotBlank()) {
            lookupAppleFeedById(preset.appleId)?.let { pair ->
                if (pair.first.isNotBlank()) {
                    candidateFeeds.add(pair.first)
                    resolvedFeedCache.put(cacheKey, pair.first)
                }
            }
        }
        for (u in preset.allFeeds) candidateFeeds.add(u)
        for (s in queryItunesPodcasts(preset.searchQuery.ifBlank { preset.name }, 8, strictPolish = false)) {
            for (u in s.allFeeds) candidateFeeds.add(u)
        }
        for (feedUrl in candidateFeeds) {
            val parsed = parseRssStream(feedUrl, preset.artworkUrl, preset.accentHex, maxItems)
            if (parsed.isNotEmpty()) {
                resolvedFeedCache.put(cacheKey, feedUrl)
                episodesCache.put(cacheKey, now to parsed)
                return parsed
            }
        }
        return emptyList()
    }

    private fun parseRssStream(feedUrl: String, fallbackArt: String, accentHex: String, maxItems: Int): List<EpisodeItem> {
        val items = ArrayList<EpisodeItem>()
        try {
            val req = Request.Builder()
                .url(feedUrl)
                .header("User-Agent", "MajsterRadio/2.7 (Android)")
                .header("Accept", "application/rss+xml, application/xml, text/xml, */*")
                .build()
            RadioCommander.rssHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val stream = resp.body?.byteStream() ?: return emptyList()
                val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }.newPullParser()
                parser.setInput(stream, null)

                var channelArt = fallbackArt
                var inItem = false
                var title = ""
                var audioUrl = ""
                var desc = ""
                var itemArt = ""
                var durationSec = 0L
                var epNum: Int? = null

                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    val rawName = parser.name.orEmpty().lowercase(Locale.ROOT)
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            if (rawName == "item" || rawName == "entry") {
                                inItem = true; title = ""; audioUrl = ""; desc = ""; itemArt = ""; durationSec = 0L; epNum = null
                            } else if (!inItem && (rawName == "itunes:image" || rawName.endsWith(":image"))) {
                                val href = parser.getAttributeValue(null, "href").orEmpty()
                                if (href.isNotBlank() && channelArt.isBlank()) channelArt = href
                            } else if (inItem) {
                                when {
                                    rawName == "title" -> {
                                        val t = safeNextText(parser).trim()
                                        if (title.isBlank()) title = t
                                    }
                                    rawName == "enclosure" -> {
                                        val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                        if (u.isNotBlank()) audioUrl = u
                                    }
                                    rawName == "link" && audioUrl.isBlank() -> {
                                        val rel = parser.getAttributeValue(null, "rel").orEmpty()
                                        val href = parser.getAttributeValue(null, "href").orEmpty()
                                        if (rel == "enclosure" && href.isNotBlank()) audioUrl = href
                                    }
                                    rawName == "media:content" && audioUrl.isBlank() -> {
                                        val u = parser.getAttributeValue(null, "url").orEmpty().trim()
                                        val type = parser.getAttributeValue(null, "type").orEmpty()
                                        if (u.isNotBlank() && (type.contains("audio") || u.contains(".mp3") || u.contains(".m4a"))) audioUrl = u
                                    }
                                    rawName == "description" || rawName == "itunes:summary" || rawName == "content:encoded" -> {
                                        val cleaned = cleanHtml(safeNextText(parser))
                                        if (cleaned.length > desc.length) desc = cleaned.take(1200)
                                    }
                                    rawName == "itunes:duration" || rawName.endsWith(":duration") -> durationSec = parseDurationToSec(safeNextText(parser))
                                    rawName == "itunes:image" || rawName.endsWith(":image") -> {
                                        val href = parser.getAttributeValue(null, "href").orEmpty()
                                        if (href.isNotBlank()) itemArt = href
                                    }
                                    rawName == "itunes:episode" -> epNum = safeNextText(parser).trim().toIntOrNull()
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (inItem && (rawName == "item" || rawName == "entry")) {
                                inItem = false
                                if (title.isNotBlank() && audioUrl.isNotBlank()) {
                                    items.add(EpisodeItem(title = title, audioUrl = audioUrl, durationSec = durationSec, description = desc, artworkUrl = itemArt.ifBlank { channelArt }, episodeNumber = epNum, accentHex = accentHex))
                                    if (items.size >= maxItems) break
                                }
                            }
                        }
                    }
                    event = parser.next()
                }
            }
        } catch (_: Throwable) {}
        return items
    }

    private fun safeNextText(parser: XmlPullParser): String =
        try { parser.nextText().orEmpty() } catch (_: Throwable) { "" }

    private fun cleanHtml(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"")
            .replace("&#39;", "'").replace("&ndash;", "–").replace("&mdash;", "—")
            .replace(Regex("\\s+"), " ").trim()
    }

    private fun parseDurationToSec(raw: String): Long {
        val s = raw.trim()
        if (s.isBlank()) return 0L
        s.toLongOrNull()?.let { return it }
        val parts = s.split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            3 -> parts.get(0) * 3600L + parts.get(1) * 60L + parts.get(2)
            2 -> parts.get(0) * 60L + parts.get(1)
            else -> 0L
        }
    }

    fun findCachedRadio(name: String): RadioPreset? {
        val key = normalizePl(name)
        return Catalog.radios.firstOrNull { normalizePl(it.name) == key }
            ?: knownRadioStreams.get(key)
            ?: topRadiosCache.get("PL")?.firstOrNull { normalizePl(it.name) == key }
    }

    fun fetchTopPolishRadios(limit: Int = 120): List<RadioPreset> {
        topRadiosCache.get("PL")?.let { if (it.size >= 20) return it.take(limit) }
        val out = LinkedHashMap<String, RadioPreset>()
        for (r in Catalog.radios) {
            val k = normalizePl(r.name)
            out.put(k, r)
            knownRadioStreams.put(k, r)
        }
        val mirrors = listOf("de1.api.radio-browser.info", "at1.api.radio-browser.info", "nl1.api.radio-browser.info")
        for (host in mirrors) {
            try {
                val url = "https://$host/json/stations/bycountrycodeexact/PL?hidebroken=true&order=clickcount&reverse=true&limit=$limit"
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.7").build()
                RadioCommander.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val arr = JSONArray(resp.body?.string().orEmpty())
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val name = o.optString("name").trim()
                        val stream = o.optString("url_resolved").ifBlank { o.optString("url") }.trim()
                        val fav = o.optString("favicon").trim()
                        val tags = o.optString("tags").split(",").take(3).joinToString(" • ").trim()
                        if (name.isNotBlank() && stream.startsWith("http")) {
                            val key = normalizePl(name)
                            if (!out.containsKey(key)) {
                                val preset = RadioPreset(code = name.take(4).uppercase(Locale.ROOT), name = name, subtitle = tags.ifBlank { "Polska stacja online" }, directUrls = listOf(stream), artworkUrl = fav)
                                out.put(key, preset)
                                knownRadioStreams.put(key, preset)
                            }
                        }
                    }
                }
                if (out.size >= 25) break
            } catch (_: Throwable) {}
        }
        val list = out.values.toList()
        if (list.size > Catalog.radios.size) topRadiosCache.put("PL", list)
        return list.take(limit)
    }

    fun searchRadiosOnline(query: String): List<RadioPreset> {
        val qNorm = normalizePl(query)
        if (qNorm.isBlank()) return fetchTopPolishRadios(100)
        val out = LinkedHashMap<String, RadioPreset>()
        for (r in Catalog.radios) {
            if (normalizePl(r.name).contains(qNorm) || normalizePl(r.subtitle).contains(qNorm) || r.aliases.any { normalizePl(it).contains(qNorm) }) {
                val k = normalizePl(r.name)
                out.put(k, r)
                knownRadioStreams.put(k, r)
            }
        }
        val mirrors = listOf("de1.api.radio-browser.info", "at1.api.radio-browser.info", "nl1.api.radio-browser.info")
        for (host in mirrors) {
            try {
                val url = "https://$host/json/stations/search?name=${Uri.encode(query)}&countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=50"
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.7").build()
                RadioCommander.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val arr = JSONArray(resp.body?.string().orEmpty())
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val name = o.optString("name").trim()
                        val stream = o.optString("url_resolved").ifBlank { o.optString("url") }.trim()
                        val fav = o.optString("favicon").trim()
                        val tags = o.optString("tags").split(",").take(3).joinToString(" • ").trim()
                        if (name.isNotBlank() && stream.startsWith("http")) {
                            val key = normalizePl(name)
                            if (!out.containsKey(key)) {
                                val preset = RadioPreset(code = name.take(4).uppercase(Locale.ROOT), name = name, subtitle = tags.ifBlank { "Polska stacja online" }, directUrls = listOf(stream), artworkUrl = fav)
                                out.put(key, preset)
                                knownRadioStreams.put(key, preset)
                            }
                        }
                    }
                }
                if (out.size >= 8) break
            } catch (_: Throwable) {}
        }
        return out.values.toList()
    }
}

object FavoritesAndRecentsStore {
    private const val PREFS = "majster_favs_recents_v2"
    private const val KEY_FAV_RADIOS = "fav_radios"
    private const val KEY_REC_RADIOS = "rec_radios"
    private const val KEY_FAV_PODS = "fav_pods"
    private const val KEY_REC_PODS = "rec_pods"

    fun isFavoriteRadio(ctx: Context, preset: RadioPreset): Boolean =
        isFavoriteRadio(ctx, preset.name, preset.streamUrl)

    fun isFavoriteRadio(ctx: Context, name: String, streamUrl: String = ""): Boolean {
        val target = normalizePl(name)
        return getFavoriteRadios(ctx).any {
            normalizePl(it.name) == target || (streamUrl.isNotBlank() && it.streamUrl == streamUrl)
        }
    }

    fun toggleFavoriteRadio(ctx: Context, preset: RadioPreset): Boolean =
        toggleFavoriteRadio(ctx, preset.name, preset.subtitle, preset.streamUrl, preset.artworkUrl, preset.accentHex)

    fun toggleFavoriteRadio(ctx: Context, name: String, subtitle: String = "", streamUrl: String = "", artworkUrl: String = "", accentHex: String = "#00E5FF"): Boolean {
        val list = getFavoriteRadios(ctx).toMutableList()
        val target = normalizePl(name)
        val idx = list.indexOfFirst { normalizePl(it.name) == target || (streamUrl.isNotBlank() && it.streamUrl == streamUrl) }
        return if (idx >= 0) {
            list.removeAt(idx)
            saveRadios(ctx, KEY_FAV_RADIOS, list)
            false
        } else {
            val catalogMatch = OnlineCatalogRepository.findCachedRadio(name)
            val urls = if (streamUrl.isNotBlank()) listOf(streamUrl) else catalogMatch?.directUrls.orEmpty()
            list.add(0, RadioPreset(code = name.take(4).uppercase(Locale.ROOT), name = name, subtitle = subtitle.ifBlank { catalogMatch?.subtitle.orEmpty() }, directUrls = urls, artworkUrl = artworkUrl.ifBlank { catalogMatch?.artworkUrl.orEmpty() }, accentHex = accentHex))
            saveRadios(ctx, KEY_FAV_RADIOS, list)
            true
        }
    }

    fun recordRecentRadio(ctx: Context, preset: RadioPreset) {
        val list = getRecentRadios(ctx).toMutableList()
        val target = normalizePl(preset.name)
        list.removeAll { normalizePl(it.name) == target }
        list.add(0, preset)
        saveRadios(ctx, KEY_REC_RADIOS, list.take(25))
    }

    fun getFavoriteRadios(ctx: Context): List<RadioPreset> = loadRadios(ctx, KEY_FAV_RADIOS)
    fun getRecentRadios(ctx: Context): List<RadioPreset> = loadRadios(ctx, KEY_REC_RADIOS)

    private fun loadRadios(ctx: Context, key: String): List<RadioPreset> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, "[]").orEmpty()
        val out = ArrayList<RadioPreset>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val u = o.optString("url")
                out.add(RadioPreset(code = o.optString("code"), name = o.optString("name"), subtitle = o.optString("subtitle"), directUrls = if (u.isNotBlank()) listOf(u) else emptyList(), artworkUrl = o.optString("art"), accentHex = o.optString("hex", "#00E5FF")))
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun saveRadios(ctx: Context, key: String, list: List<RadioPreset>) {
        val arr = JSONArray()
        for (r in list) {
            arr.put(JSONObject().apply {
                put("code", r.code); put("name", r.name); put("subtitle", r.subtitle)
                put("url", r.streamUrl); put("art", r.artworkUrl); put("hex", r.accentHex)
            })
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }

    fun isFavoritePodcast(ctx: Context, preset: PodcastPreset): Boolean =
        isFavoritePodcast(ctx, preset.name, preset.feedUrl)

    fun isFavoritePodcast(ctx: Context, name: String, feedUrl: String = ""): Boolean {
        val target = normalizePl(name)
        return getFavoritePodcasts(ctx).any {
            normalizePl(it.name) == target || (feedUrl.isNotBlank() && it.feedUrl == feedUrl)
        }
    }

    fun toggleFavoritePodcast(ctx: Context, preset: PodcastPreset): Boolean {
        val list = getFavoritePodcasts(ctx).toMutableList()
        val target = normalizePl(preset.name)
        val idx = list.indexOfFirst { normalizePl(it.name) == target || (preset.feedUrl.isNotBlank() && it.feedUrl == preset.feedUrl) }
        return if (idx >= 0) {
            list.removeAt(idx)
            savePodcasts(ctx, KEY_FAV_PODS, list)
            false
        } else {
            list.add(0, preset)
            savePodcasts(ctx, KEY_FAV_PODS, list)
            true
        }
    }

    fun toggleFavoritePodcast(ctx: Context, name: String, subtitle: String = "", feedUrl: String = "", artworkUrl: String = "", accentHex: String = "#FFB300"): Boolean =
        toggleFavoritePodcast(ctx, PodcastPreset(name = name, subtitle = subtitle, rssUrls = if (feedUrl.isNotBlank()) listOf(feedUrl) else emptyList(), feedUrl = feedUrl, artworkUrl = artworkUrl, accentHex = accentHex))

    fun recordRecentPodcast(ctx: Context, preset: PodcastPreset) {
        val list = loadPodcasts(ctx, KEY_REC_PODS).toMutableList()
        val target = normalizePl(preset.name)
        list.removeAll { normalizePl(it.name) == target }
        list.add(0, preset)
        savePodcasts(ctx, KEY_REC_PODS, list.take(25))
    }

    fun getFavoritePodcasts(ctx: Context): List<PodcastPreset> = loadPodcasts(ctx, KEY_FAV_PODS)

    fun getRecentPodcasts(ctx: Context, limit: Int = 25): List<PodcastPreset> {
        val stored = loadPodcasts(ctx, KEY_REC_PODS)
        if (stored.isNotEmpty()) return stored.take(limit)
        val fromHistory = LinkedHashMap<String, PodcastPreset>()
        for (sp in PodcastHistoryStore.getRecentEpisodes(ctx, 40)) {
            val key = normalizePl(sp.podcastName)
            if (key.isNotBlank() && !fromHistory.containsKey(key)) {
                fromHistory.put(key, PodcastPreset(name = sp.podcastName, subtitle = sp.episodeTitle, artworkUrl = sp.artworkUrl, feedUrl = sp.feedUrl, accentHex = sp.accentHex))
            }
        }
        return fromHistory.values.take(limit)
    }

    private fun loadPodcasts(ctx: Context, key: String): List<PodcastPreset> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, "[]").orEmpty()
        val out = ArrayList<PodcastPreset>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val feed = o.optString("rss")
                out.add(PodcastPreset(name = o.optString("name"), subtitle = o.optString("subtitle"), rssUrls = if (feed.isNotBlank()) listOf(feed) else emptyList(), feedUrl = feed, artworkUrl = o.optString("art"), searchQuery = o.optString("query").ifBlank { o.optString("name") }, appleId = o.optString("appleId"), accentHex = o.optString("hex", "#FFB300")))
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun savePodcasts(ctx: Context, key: String, list: List<PodcastPreset>) {
        val arr = JSONArray()
        for (p in list) {
            val feed = p.feedUrl.ifBlank { p.rssUrls.firstOrNull().orEmpty() }
            arr.put(JSONObject().apply {
                put("name", p.name); put("subtitle", p.subtitle)
                put("rss", feed); put("art", p.artworkUrl)
                put("query", p.searchQuery); put("appleId", p.appleId); put("hex", p.accentHex)
            })
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }
}

object PodcastHistoryStore {
    private const val PREFS = "majster_pod_history_v2"
    private const val KEY_ITEMS = "items"

    fun saveProgress(ctx: Context, item: SavedProgress) = save(ctx, item)

    fun save(ctx: Context, item: SavedProgress) {
        val list = getRecentEpisodes(ctx, 60).toMutableList()
        val key = item.episodeKey.ifBlank { "${normalizePl(item.podcastName)}::${item.audioUrl}" }
        list.removeAll { (it.episodeKey.ifBlank { "${normalizePl(item.podcastName)}::${item.audioUrl}" }) == key }
        list.add(0, item.copy(episodeKey = key, updatedAtMs = System.currentTimeMillis()))
        val arr = JSONArray()
        for (sp in list.take(50)) {
            arr.put(JSONObject().apply {
                put("key", sp.episodeKey); put("pod", sp.podcastName); put("ep", sp.episodeTitle)
                put("url", sp.audioUrl); put("art", sp.artworkUrl); put("pos", sp.positionMs)
                put("dur", sp.durationMs); put("ts", sp.updatedAtMs); put("hex", sp.accentHex); put("feed", sp.feedUrl)
            })
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    fun findSavedPositionMs(ctx: Context, podcastName: String, audioUrl: String): Long =
        getRecentEpisodes(ctx, 60).firstOrNull { it.audioUrl == audioUrl }?.positionMs ?: 0L

    fun getProgressForPodcast(podcastName: String): SavedProgress? {
        val c = RadioCommander.appContext ?: return null
        return getProgressForPodcast(c, podcastName, "")
    }

    fun getProgressForPodcast(ctx: Context, podcastName: String, feedUrl: String = ""): SavedProgress? {
        val target = normalizePl(podcastName)
        return getRecentEpisodes(ctx, 60).firstOrNull {
            normalizePl(it.podcastName) == target || (feedUrl.isNotBlank() && it.feedUrl == feedUrl)
        }
    }

    fun getRecentEpisodes(ctx: Context, limit: Int = 30): List<SavedProgress> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ITEMS, "[]").orEmpty()
        val out = ArrayList<SavedProgress>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ts = o.optLong("ts", 0L)
                out.add(SavedProgress(episodeKey = o.optString("key"), podcastName = o.optString("pod"), episodeTitle = o.optString("ep"), audioUrl = o.optString("url"), artworkUrl = o.optString("art"), positionMs = o.optLong("pos", 0L), durationMs = o.optLong("dur", 0L), updatedAtMs = ts, updatedAt = ts, accentHex = o.optString("hex", "#FFB300"), feedUrl = o.optString("feed")))
            }
        } catch (_: Throwable) {}
        return out.take(limit)
    }
}

object RadioCommander {
    const val ACTION_UI_UPDATE = pl.majsterradio.ACTION_UI_UPDATE
    const val EXTRA_STATUS_TEXT = pl.majsterradio.EXTRA_STATUS_TEXT

    val mainHandler = Handler(Looper.getMainLooper())
    val ioExecutor: ExecutorService = Executors.newCachedThreadPool()

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    val rssHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    @Volatile var appContext: Context? = null
    @Volatile var player: ExoPlayer? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null

    @Volatile var isPlaying: Boolean = false
    @Volatile var isPodcastMode: Boolean = false
    @Volatile var currentStationTitle: String = "Radio 357"
    @Volatile var channelTitle: String = "Radio 357"
    @Volatile var currentStationSubtitle: String = "Gotowy do odbioru"
    @Volatile var currentLiveTrackTitle: String = ""
    @Volatile var currentStreamUrl: String = Catalog.radios.first().streamUrl
    @Volatile var currentArtworkUrl: String = Catalog.radios.first().artworkUrl
    @Volatile var currentRadioPreset: RadioPreset? = Catalog.radios.first()
    @Volatile var currentPodcastPreset: PodcastPreset? = null
    @Volatile var currentEpisode: EpisodeItem? = null
    var currentEpisodeItem: EpisodeItem?
        get() = currentEpisode
        set(value) { currentEpisode = value }

    @Volatile var statusMessage: String = "SYSTEM K-2049 GOTOWY"
    @Volatile var ttsMuted: Boolean = false
    @Volatile var userGain: Float = 1.0f
    @Volatile private var playbackSpeedState: Float = 1.0f
    val playbackSpeed: Float get() = playbackSpeedState
    @Volatile var isNoirActive: Boolean = false
    private var noirThread: Thread? = null

    @Volatile private var audioDuckedState: Boolean = false
    val audioDucked: Boolean get() = audioDuckedState
    @Volatile var pausedForActiveJoi: Boolean = false
    @Volatile var lastBtVoiceSessionMs: Long = 0L
    @Volatile var lastKnownPositionMs: Long = 0L
    @Volatile var lastKnownDurationMs: Long = 0L
    @Volatile var autoConnected: Boolean = false

    var guardEnabled: Boolean
        get() = VoiceGuardService.guardEnabled
        set(value) { VoiceGuardService.guardEnabled = value }

    var onProgressTick: ((Long, Long) -> Unit)? = null

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app
        if (controllerFuture == null) {
            try {
                val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
                controllerFuture = MediaController.Builder(app, token).buildAsync()
            } catch (_: Throwable) {}
        }
    }

    private fun ensureServiceStarted(ctx: Context) {
        init(ctx)
        try {
            ctx.applicationContext.startService(Intent(ctx.applicationContext, PlaybackService::class.java))
        } catch (_: Throwable) {}
    }

    fun updateStatus(msg: String) {
        statusMessage = msg
        val ctx = appContext ?: return
        try {
            ctx.sendBroadcast(Intent(ACTION_UI_UPDATE).setPackage(ctx.packageName).putExtra(EXTRA_STATUS_TEXT, msg))
            ctx.sendBroadcast(Intent("pl.majsterradio.STATUS").setPackage(ctx.packageName).putExtra("msg", msg).putExtra(EXTRA_STATUS_TEXT, msg))
        } catch (_: Throwable) {}
    }

    fun updateStatus(ctx: Context?, msg: String) {
        if (ctx != null && appContext == null) appContext = ctx.applicationContext
        updateStatus(msg)
    }

    fun notifyUiState() = notifyUiState(appContext)

    fun notifyUiState(ctx: Context?) {
        val c = (ctx ?: appContext)?.applicationContext ?: return
        try {
            c.sendBroadcast(Intent(ACTION_UI_UPDATE).setPackage(c.packageName).putExtra(EXTRA_STATUS_TEXT, statusMessage))
            c.sendBroadcast(Intent("pl.majsterradio.UI_STATE").setPackage(c.packageName))
        } catch (_: Throwable) {}
    }

    fun notifyUiState(status: String) {
        updateStatus(status)
        notifyUiState(appContext)
    }

    fun notifyUiState(ctx: Context?, status: String) {
        updateStatus(ctx, status)
        notifyUiState(ctx)
    }

    fun toggleNoirRain(ctx: Context? = appContext): Boolean {
        if (ctx != null && appContext == null) appContext = ctx.applicationContext
        if (isNoirActive) {
            isNoirActive = false
            noirThread?.interrupt()
            noirThread = null
            updateStatus("TRYB NOIR: WYŁĄCZONY")
            notifyUiState()
            return false
        }
        isNoirActive = true
        updateStatus("TRYB NOIR: DESZCZ K-2049")
        noirThread = Thread({
            val sr = 22050
            val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
            var track: AudioTrack? = null
            try {
                track = AudioTrack.Builder()
                    .setAudioAttributes(SysAudioAttributes.Builder().setUsage(SysAudioAttributes.USAGE_MEDIA).setContentType(SysAudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                val buf = ShortArray(2048)
                val rng = Random()
                var lpL = 0f
                var lpR = 0f
                var phase = 0.0
                while (isNoirActive && !Thread.currentThread().isInterrupted) {
                    var i = 0
                    while (i < buf.size) {
                        lpL = lpL * 0.87f + (rng.nextFloat() * 2f - 1f) * 0.13f
                        lpR = lpL * 0.87f + (rng.nextFloat() * 2f - 1f) * 0.13f
                        val pad = (sin(phase) * 0.035 + sin(phase * 1.498) * 0.022).toFloat()
                        phase += 2.0 * Math.PI * 110.0 / sr.toDouble()
                        buf.set(i, ((lpL * 0.24f + pad) * 14000f).toInt().coerceIn(-32000, 32000).toShort())
                        buf.set(i + 1, ((lpR * 0.24f + pad) * 14000f).toInt().coerceIn(-32000, 32000).toShort())
                        i += 2
                    }
                    track.write(buf, 0, buf.size)
                }
            } catch (_: Throwable) {
            } finally {
                try { track?.stop() } catch (_: Throwable) {}
                try { track?.release() } catch (_: Throwable) {}
            }
        }, "NoirRainSynth").apply { isDaemon = true; start() }
        notifyUiState()
        return true
    }

    fun hasBluetoothHeadsetConnected(): Boolean = hasBluetoothHeadsetConnected(appContext)

    fun hasBluetoothHeadsetConnected(ctx: Context?): Boolean {
        val c = ctx ?: appContext ?: return false
        try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                val t = d.type
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    t == AudioDeviceInfo.TYPE_BLE_HEADSET || t == AudioDeviceInfo.TYPE_BLE_SPEAKER
                ) return true
            }
        } catch (_: Throwable) {}
        return try {
            @Suppress("DEPRECATION")
            val adapter = BluetoothAdapter.getDefaultAdapter()
            adapter != null && adapter.isEnabled &&
                adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
        } catch (_: Throwable) { false }
    }

    fun notifyBtVoiceSessionStarting() = notifyBtVoiceSessionStarting(appContext)

    fun notifyBtVoiceSessionStarting(ctx: Context?) {
        lastBtVoiceSessionMs = System.currentTimeMillis()
        if (ctx != null && appContext == null) appContext = ctx.applicationContext
    }

    fun notifyBtVoiceSessionStarting(reason: String) = notifyBtVoiceSessionStarting(appContext)
    fun notifyBtVoiceSessionStarting(ctx: Context?, reason: String) = notifyBtVoiceSessionStarting(ctx)

    fun setAudioDucked(ducked: Boolean) {
        audioDuckedState = ducked
        mainHandler.post {
            val vol = if (ducked) (userGain * 0.18f).coerceIn(0.05f, 1f) else userGain.coerceIn(0f, 1f)
            try { player?.volume = vol } catch (_: Throwable) {}
        }
    }

    fun setAudioDucked(ctx: Context?, ducked: Boolean) {
        if (ctx != null && appContext == null) appContext = ctx.applicationContext
        setAudioDucked(ducked)
    }

    fun scheduleBluetoothA2dpRestoreIfNeeded() = scheduleBluetoothA2dpRestoreIfNeeded(appContext, 280L, true)
    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context?) = scheduleBluetoothA2dpRestoreIfNeeded(ctx, 280L, true)
    fun scheduleBluetoothA2dpRestoreIfNeeded(delayMs: Long) = scheduleBluetoothA2dpRestoreIfNeeded(appContext, delayMs, true)
    fun scheduleBluetoothA2dpRestoreIfNeeded(reason: String) = scheduleBluetoothA2dpRestoreIfNeeded(appContext, 280L, true)
    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context?, delayMs: Long) = scheduleBluetoothA2dpRestoreIfNeeded(ctx, delayMs, true)
    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context?, resumeIfNeeded: Boolean) = scheduleBluetoothA2dpRestoreIfNeeded(ctx, 280L, resumeIfNeeded)
    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context?, reason: String) = scheduleBluetoothA2dpRestoreIfNeeded(ctx, 280L, true)

    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context?, delayMs: Long, resumeIfNeeded: Boolean) {
        val c = ctx ?: appContext
        mainHandler.postDelayed({
            try {
                val am = c?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am != null) {
                    @Suppress("DEPRECATION")
                    if (am.isBluetoothScoOn) {
                        am.stopBluetoothSco()
                        am.isBluetoothScoOn = false
                    }
                    am.mode = AudioManager.MODE_NORMAL
                }
            } catch (_: Throwable) {}
            val p = player
            if (p != null && (isPlaying || (resumeIfNeeded && pausedForActiveJoi))) {
                try {
                    p.volume = userGain.coerceIn(0f, 1f)
                    if (pausedForActiveJoi) {
                        pausedForActiveJoi = false
                        if (resumeIfNeeded) p.play()
                    } else if (p.isPlaying) {
                        p.pause()
                        mainHandler.postDelayed({ try { p.play() } catch (_: Throwable) {} }, 90L)
                    }
                } catch (_: Throwable) {}
            }
        }, delayMs.coerceAtLeast(80L))
    }

    fun playRadioPreset(preset: RadioPreset, speakConfirm: Boolean = false) {
        val c = appContext ?: return
        playRadioPreset(c, preset, speakConfirm)
    }

    fun playRadioPreset(ctx: Context, preset: RadioPreset, speakConfirm: Boolean = false) {
        ensureServiceStarted(ctx)
        val url = preset.streamUrl
        if (url.isBlank()) {
            searchAndPlayOnlineRadio(ctx, preset.name, speakConfirm)
            return
        }
        isPodcastMode = false
        currentRadioPreset = preset
        currentPodcastPreset = null
        currentEpisode = null
        currentStationTitle = preset.name
        channelTitle = preset.name
        currentStationSubtitle = preset.subtitle.ifBlank { "Radio na żywo" }
        currentLiveTrackTitle = ""
        currentStreamUrl = url
        currentArtworkUrl = preset.artworkUrl
        FavoritesAndRecentsStore.recordRecentRadio(ctx, preset)
        updateStatus("RADIO: ${preset.name}")

        mainHandler.post {
            startPlayerWithItem(buildMediaItem("radio::${preset.name}", url, preset.name, currentStationSubtitle, preset.artworkUrl, live = true), 0L)
        }
        if (speakConfirm && !ttsMuted) JoiAssistant.speak("Włączam ${preset.name}")
    }

    fun searchAndPlayOnlineRadio(query: String, speakConfirm: Boolean = false) {
        val c = appContext ?: return
        searchAndPlayOnlineRadio(c, query, speakConfirm)
    }

    fun searchAndPlayOnlineRadio(ctx: Context, query: String, speakConfirm: Boolean = false) {
        ensureServiceStarted(ctx)
        updateStatus("Szukam stacji: $query...")
        ioExecutor.execute {
            val found = OnlineCatalogRepository.searchRadiosOnline(query).firstOrNull()
            if (found != null) playRadioPreset(ctx, found, speakConfirm)
            else {
                updateStatus("Nie znaleziono stacji: $query")
                if (speakConfirm && !ttsMuted) JoiAssistant.speak("Nie znalazłam stacji $query")
            }
        }
    }

    fun playPodcast(preset: PodcastPreset, speakConfirm: Boolean = false) = playPodcastLatest(preset, speakConfirm)
    fun playPodcast(ctx: Context, preset: PodcastPreset, speakConfirm: Boolean = false) = playPodcastLatest(ctx, preset, speakConfirm)

    fun playPodcastLatest(preset: PodcastPreset, speakConfirm: Boolean = false) {
        val c = appContext ?: return
        playPodcastLatest(c, preset, speakConfirm)
    }

    fun playPodcastLatest(ctx: Context, preset: PodcastPreset, speakConfirm: Boolean = false) {
        ensureServiceStarted(ctx)
        updateStatus("Pobieram odcinki: ${preset.name}...")
        ioExecutor.execute {
            val latest = OnlineCatalogRepository.fetchEpisodes(preset, 30).firstOrNull()
            if (latest != null) playPodcastEpisode(ctx, preset, latest, autoResume = true, speakConfirm = speakConfirm)
            else {
                updateStatus("Brak odcinków dla: ${preset.name}")
                if (speakConfirm && !ttsMuted) JoiAssistant.speak("Nie udało się pobrać odcinków ${preset.name}")
            }
        }
    }

    fun playPodcastEpisode(preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        val c = appContext ?: return
        playPodcastEpisode(c, preset, ep, autoResume, speakConfirm)
    }

    fun playPodcastEpisode(ctx: Context, preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        ensureServiceStarted(ctx)
        isPodcastMode = true
        currentPodcastPreset = preset
        currentEpisode = ep
        currentStationTitle = preset.name
        channelTitle = preset.name
        currentStationSubtitle = ep.title
        currentLiveTrackTitle = ep.title
        currentStreamUrl = ep.audioUrl
        currentArtworkUrl = ep.artworkUrl.ifBlank { preset.artworkUrl }
        FavoritesAndRecentsStore.recordRecentPodcast(ctx, preset.copy(artworkUrl = currentArtworkUrl.ifBlank { preset.artworkUrl }))
        val resumeMs = if (autoResume) PodcastHistoryStore.findSavedPositionMs(ctx, preset.name, ep.audioUrl) else 0L
        updateStatus("PODCAST: ${ep.title}")

        mainHandler.post {
            startPlayerWithItem(
                buildMediaItem("pod_ep::${preset.name}::${ep.audioUrl}", ep.audioUrl, ep.title, preset.name, currentArtworkUrl, live = false, fullDesc = ep.description),
                if (resumeMs > 5_000L) resumeMs else 0L
            )
        }
        if (speakConfirm && !ttsMuted) JoiAssistant.speak("Odtwarzam ${preset.name}")
    }

    fun resumeLastPodcast(): Boolean = resumeLastPodcast(appContext, true)
    fun resumeLastPodcast(ctx: Context?): Boolean = resumeLastPodcast(ctx, true)

    fun resumeLastPodcast(ctx: Context?, speakConfirm: Boolean): Boolean {
        val c = ctx ?: appContext ?: return false
        val last = PodcastHistoryStore.getRecentEpisodes(c, 5).firstOrNull() ?: return false
        playPodcastEpisode(c, PodcastPreset(name = last.podcastName, artworkUrl = last.artworkUrl, feedUrl = last.feedUrl), EpisodeItem(title = last.episodeTitle, audioUrl = last.audioUrl, artworkUrl = last.artworkUrl), autoResume = true, speakConfirm = speakConfirm)
        return true
    }

    fun resumeLastPodcast(query: String): Boolean = resumeLastPodcast(appContext, query, true)
    fun resumeLastPodcast(ctx: Context?, query: String): Boolean = resumeLastPodcast(ctx, query, true)

    fun resumeLastPodcast(ctx: Context?, query: String, speakConfirm: Boolean): Boolean {
        val c = ctx ?: appContext ?: return false
        val qNorm = normalizePl(query)
        val history = PodcastHistoryStore.getRecentEpisodes(c, 40)
        val match = if (qNorm.isBlank()) history.firstOrNull()
        else history.firstOrNull { normalizePl(it.podcastName).contains(qNorm) || normalizePl(it.episodeTitle).contains(qNorm) }
        if (match != null) {
            playPodcastEpisode(c, PodcastPreset(name = match.podcastName, artworkUrl = match.artworkUrl, feedUrl = match.feedUrl), EpisodeItem(title = match.episodeTitle, audioUrl = match.audioUrl, artworkUrl = match.artworkUrl), autoResume = true, speakConfirm = speakConfirm)
            return true
        }
        return false
    }

    private fun startPlayerWithItem(item: MediaItem, startPosMs: Long) {
        val p = player
        if (p != null) {
            p.setMediaItem(item, startPosMs.coerceAtLeast(0L))
            p.prepare()
            p.play()
            isPlaying = true
            notifyUiState()
        } else {
            mainHandler.postDelayed({
                val p2 = player ?: return@postDelayed
                p2.setMediaItem(item, startPosMs.coerceAtLeast(0L))
                p2.prepare()
                p2.play()
                isPlaying = true
                notifyUiState()
            }, 350L)
        }
    }

    fun buildMediaItem(mediaId: String, uri: String, title: String, subtitle: String, artUrl: String, live: Boolean = !isPodcastMode, fullDesc: String = ""): MediaItem {
        val extras = Bundle().apply {
            if (fullDesc.isNotBlank()) {
                putString("full_description", fullDesc)
                putString("short_description", fullDesc.take(220))
            }
        }
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(subtitle)
            .setStation(if (live) title else subtitle)
            .setSubtitle(subtitle)
            .setDescription(fullDesc)
            .setExtras(extras)
            .setIsPlayable(true)
            .setIsBrowsable(false)
        if (artUrl.startsWith("http")) metaBuilder.setArtworkUri(Uri.parse(artUrl))
        else metaBuilder.setArtworkData(CarArtGenerator.getWebpBytes(title, !live), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        return MediaItem.Builder().setMediaId(mediaId).setUri(uri).setMediaMetadata(metaBuilder.build()).build()
    }

    fun togglePlayPause() = togglePlayPause(appContext)
    fun togglePlayPause(reason: String) = togglePlayPause(appContext)
    fun togglePlayPause(ctx: Context?, speakConfirm: Boolean) = togglePlayPause(ctx)
    fun togglePlayPause(ctx: Context?, reason: String) = togglePlayPause(ctx)

    fun togglePlayPause(ctx: Context?) {
        if (ctx != null) ensureServiceStarted(ctx)
        mainHandler.post {
            val p = player
            if (p == null) {
                val r = currentRadioPreset ?: Catalog.radios.first()
                appContext?.let { playRadioPreset(it, r, false) }
                return@post
            }
            if (p.isPlaying) {
                p.pause()
                isPlaying = false
                updateStatus("PAUZA")
            } else {
                if (p.playbackState == Player.STATE_IDLE) p.prepare()
                p.play()
                isPlaying = true
                updateStatus(if (isPodcastMode) "PODCAST: ${currentEpisode?.title.orEmpty()}" else "RADIO: $currentStationTitle")
            }
            notifyUiState()
        }
    }

    fun pause() = pause(appContext)
    fun pause(reason: String) = pause(appContext)
    fun pause(ctx: Context?, speakConfirm: Boolean) = pause(ctx)
    fun pause(ctx: Context?, reason: String) = pause(ctx)

    fun pause(ctx: Context?) {
        mainHandler.post {
            player?.pause()
            isPlaying = false
            notifyUiState(ctx)
        }
    }

    fun resume() = resume(appContext)
    fun resume(reason: String) = resume(appContext)
    fun resume(ctx: Context?, speakConfirm: Boolean) = resume(ctx)
    fun resume(ctx: Context?, reason: String) = resume(ctx)

    fun resume(ctx: Context?) {
        if (ctx != null) ensureServiceStarted(ctx)
        mainHandler.post {
            val p = player ?: return@post
            if (p.playbackState == Player.STATE_IDLE) p.prepare()
            p.play()
            isPlaying = true
            notifyUiState(ctx)
        }
    }

    fun nextStation() = nextStation(appContext, false)
    fun nextStation(ctx: Context?) = nextStation(ctx, false)
    fun nextStation(reason: String) = nextStation(appContext, false)
    fun nextStation(ctx: Context?, reason: String) = nextStation(ctx, false)

    fun nextStation(ctx: Context?, speakConfirm: Boolean) {
        val c = ctx ?: appContext ?: return
        if (isPodcastMode) seekRelativeMs(c, 30_000L)
        else {
            val list = Catalog.radios
            val idx = list.indexOfFirst { normalizePl(it.name) == normalizePl(currentStationTitle) }
            playRadioPreset(c, list.get((if (idx < 0) 0 else idx + 1) % list.size), speakConfirm)
        }
    }

    fun prevStation() = prevStation(appContext, false)
    fun prevStation(ctx: Context?) = prevStation(ctx, false)
    fun prevStation(reason: String) = prevStation(appContext, false)
    fun prevStation(ctx: Context?, reason: String) = prevStation(ctx, false)

    fun prevStation(ctx: Context?, speakConfirm: Boolean) {
        val c = ctx ?: appContext ?: return
        if (isPodcastMode) seekRelativeMs(c, -15_000L)
        else {
            val list = Catalog.radios
            val idx = list.indexOfFirst { normalizePl(it.name) == normalizePl(currentStationTitle) }
            playRadioPreset(c, list.get(if (idx <= 0) list.size - 1 else idx - 1), speakConfirm)
        }
    }

    fun getPositionMs(ctx: Context? = null): Long = try { player?.currentPosition?.coerceAtLeast(0L) ?: lastKnownPositionMs } catch (_: Throwable) { 0L }

    fun getDurationMs(ctx: Context? = null): Long = try {
        val d = player?.duration ?: lastKnownDurationMs
        if (d > 0L) d else 0L
    } catch (_: Throwable) { 0L }

    fun seekToMs(posMs: Long) { appContext?.let { seekToMs(it, posMs) } }

    fun seekToMs(ctx: Context, posMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            p.seekTo(posMs.coerceAtLeast(0L))
        }
    }

    fun seekRelativeMs(deltaMs: Long) { appContext?.let { seekRelativeMs(it, deltaMs) } }

    fun seekRelativeMs(ctx: Context, deltaMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            p.seekTo((p.currentPosition + deltaMs).coerceAtLeast(0L))
        }
    }

    fun setPlaybackSpeed(ctx: Context?, speed: Float) = setPlaybackSpeed(speed)

    fun setPlaybackSpeed(speed: Float) {
        val safe = speed.coerceIn(0.5f, 2.5f)
        playbackSpeedState = safe
        mainHandler.post {
            try { player?.playbackParameters = PlaybackParameters(safe) } catch (_: Throwable) {}
            updateStatus("PRĘDKOŚĆ: ${safe}x")
            notifyUiState()
        }
    }

    fun fetchPodcastEpisodesList(preset: PodcastPreset, limit: Int = 40): List<EpisodeItem> =
        OnlineCatalogRepository.fetchEpisodes(preset, limit)

    fun applyJoiDecision(decision: JoiDecision) {
        val c = appContext ?: return
        applyJoiDecision(c, decision)
    }

    fun applyJoiDecision(ctx: Context, decision: JoiDecision) {
        val q = decision.query.trim()
        when (decision.action) {
            "pause", "stop" -> pause(ctx)
            "resume", "play" -> resume(ctx)
            "next" -> nextStation(ctx, false)
            "prev" -> prevStation(ctx, false)
            "seek" -> seekRelativeMs(ctx, decision.seekDeltaSec * 1000L)
            "speed" -> setPlaybackSpeed(decision.speed)
            "favorite" -> {
                val added = if (isPodcastMode) {
                    val p = currentPodcastPreset ?: PodcastPreset(name = currentStationTitle, artworkUrl = currentArtworkUrl)
                    FavoritesAndRecentsStore.toggleFavoritePodcast(ctx, p)
                } else {
                    FavoritesAndRecentsStore.toggleFavoriteRadio(ctx, currentStationTitle, currentStationSubtitle, currentStreamUrl, currentArtworkUrl)
                }
                JoiAssistant.speak(if (added) "Dodano do ulubionych" else "Usunięto z ulubionych")
                notifyUiState(ctx)
            }
            "play_podcast" -> {
                ioExecutor.execute {
                    val pod = OnlineCatalogRepository.searchPodcastsOnline(q).firstOrNull()
                    if (pod != null) playPodcastLatest(ctx, pod, speakConfirm = true)
                    else JoiAssistant.speak("Nie znalazłam podcastu $q")
                }
            }
            "play_radio" -> searchAndPlayOnlineRadio(ctx, q, speakConfirm = true)
            else -> {
                if (q.isNotBlank()) {
                    ioExecutor.execute {
                        val pod = OnlineCatalogRepository.searchPodcastsOnline(q).firstOrNull()
                        if (pod != null && normalizePl(pod.name).contains(normalizePl(q))) playPodcastLatest(ctx, pod, speakConfirm = true)
                        else searchAndPlayOnlineRadio(ctx, q, speakConfirm = true)
                    }
                }
            }
        }
    }
}

object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    fun getWebpBytes(label: String, amberTheme: Boolean): ByteArray {
        val key = "${label.take(16)}_$amberTheme"
        cache.get(key)?.let { return it }
        val size = 220
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.parseColor("#0B131E"))
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (amberTheme) Color.parseColor("#FFB300") else Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        canvas.drawRoundRect(RectF(8f, 8f, size - 8f, size - 8f), 26f, 26f, border)
        val initials = label.split(" ").filter { it.isNotBlank() }.take(2)
            .joinToString("") { it.take(1).uppercase(Locale.ROOT) }.ifBlank { "MR" }
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 72f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(initials, size / 2f, size / 2f + 24f, tp)
        val bos = ByteArrayOutputStream()
        val fmt = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
        bmp.compress(fmt, 75, bos)
        bmp.recycle()
        val bytes = bos.toByteArray()
        if (cache.size > 80) cache.clear()
        cache.put(key, bytes)
        return bytes
    }
}

class MajsterAutoForwardingPlayer(delegate: Player, private val ctx: Context) : ForwardingPlayer(delegate) {
    override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
        .add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        .build()

    override fun isCommandAvailable(command: Int): Boolean {
        if (command == Player.COMMAND_SEEK_TO_NEXT || command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ||
            command == Player.COMMAND_SEEK_TO_PREVIOUS || command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        ) return true
        return super.isCommandAvailable(command)
    }

    override fun seekToNext() = RadioCommander.nextStation(ctx)
    override fun seekToNextMediaItem() = RadioCommander.nextStation(ctx)
    override fun seekToPrevious() = RadioCommander.prevStation(ctx)
    override fun seekToPreviousMediaItem() = RadioCommander.prevStation(ctx)
}

class PlaybackService : MediaLibraryService() {
    companion object {
        var pausedForActiveJoi: Boolean
            get() = RadioCommander.pausedForActiveJoi
            set(value) { RadioCommander.pausedForActiveJoi = value }

        fun hasBluetoothHeadsetConnected(): Boolean = RadioCommander.hasBluetoothHeadsetConnected(RadioCommander.appContext)
        fun hasBluetoothHeadsetConnected(ctx: Context?): Boolean = RadioCommander.hasBluetoothHeadsetConnected(ctx)
    }

    private var mediaSession: MediaLibrarySession? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var pausedByNetworkDrop = false
    private val progressTicker = Handler(Looper.getMainLooper())
    private var activeAutoScope: String = "RADIO"

    private val progressRunnable = object : Runnable {
        override fun run() {
            val p = RadioCommander.player
            if (p != null) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.let { if (it > 0L && it != C.TIME_UNSET) it else 0L }
                RadioCommander.lastKnownPositionMs = pos
                RadioCommander.lastKnownDurationMs = dur
                RadioCommander.onProgressTick?.invoke(pos, dur)
                if (RadioCommander.isPodcastMode && p.isPlaying && pos > 3_000L) {
                    val ep = RadioCommander.currentEpisode
                    val pod = RadioCommander.currentPodcastPreset
                    if (ep != null && pod != null) {
                        PodcastHistoryStore.save(this@PlaybackService, SavedProgress(podcastName = pod.name, episodeTitle = ep.title, audioUrl = ep.audioUrl, artworkUrl = RadioCommander.currentArtworkUrl, positionMs = pos, durationMs = dur, feedUrl = pod.feedUrl))
                    }
                }
            }
            progressTicker.postDelayed(this, 4_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        RadioCommander.appContext = applicationContext
        JoiAssistant.init(applicationContext)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 180_000, 2_000, 4_000)
            .build()

        val exo = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setAudioAttributes(AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).setUsage(C.USAGE_MEDIA).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                RadioCommander.isPlaying = isPlaying
                RadioCommander.notifyUiState(this@PlaybackService)
                refreshCustomLayout()
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                val icy = mediaMetadata.title?.toString().orEmpty().trim()
                if (!RadioCommander.isPodcastMode && icy.isNotBlank() && icy != RadioCommander.currentStationTitle) {
                    RadioCommander.currentLiveTrackTitle = icy
                    RadioCommander.notifyUiState(this@PlaybackService)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (RadioCommander.isPlaying) pausedByNetworkDrop = true
                RadioCommander.updateStatus("Oczekiwanie na sygnał sieci...")
            }
        })

        RadioCommander.player = exo
        val wrapped = MajsterAutoForwardingPlayer(exo, this)
        val sessionIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        mediaSession = MediaLibrarySession.Builder(this, wrapped, LibraryCallback())
            .setSessionActivity(sessionIntent)
            .build()

        refreshCustomLayout()
        registerNetworkResilience()
        progressTicker.postDelayed(progressRunnable, 4_000L)
    }

    private fun refreshCustomLayout() {
        val session = mediaSession ?: return
        val isFav = if (RadioCommander.isPodcastMode) FavoritesAndRecentsStore.isFavoritePodcast(this, RadioCommander.currentStationTitle)
        else FavoritesAndRecentsStore.isFavoriteRadio(this, RadioCommander.currentStationTitle)
        val favBtn = CommandButton.Builder()
            .setDisplayName(if (isFav) "Usuń z ulubionych" else "Dodaj do ulubionych")
            .setIconResId(if (isFav) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off)
            .setSessionCommand(SessionCommand("CMD_TOGGLE_FAV", Bundle.EMPTY))
            .build()
        val joiBtn = CommandButton.Builder()
            .setDisplayName("Joi Głos")
            .setIconResId(android.R.drawable.ic_btn_speak_now)
            .setSessionCommand(SessionCommand("CMD_JOI_TRIGGER", Bundle.EMPTY))
            .build()
        session.setCustomLayout(ImmutableList.of(favBtn, joiBtn))
    }

    private fun registerNetworkResilience() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (pausedByNetworkDrop) {
                        pausedByNetworkDrop = false
                        RadioCommander.mainHandler.postDelayed({
                            val p = RadioCommander.player ?: return@postDelayed
                            p.prepare()
                            p.play()
                            RadioCommander.updateStatus("Sygnał przywrócony – wznawiam")
                        }, 1_200L)
                    }
                }
            }
            cm.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
            networkCallback = cb
        } catch (_: Throwable) {}
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        if (controllerInfo.packageName.contains("projection.gearhead")) RadioCommander.autoConnected = true
        return mediaSession
    }

    override fun onDestroy() {
        progressTicker.removeCallbacksAndMessages(null)
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            networkCallback?.let { cm?.unregisterNetworkCallback(it) }
        } catch (_: Throwable) {}
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        RadioCommander.player = null
        super.onDestroy()
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val base = super.onConnect(session, controller)
            val cmds = base.availableSessionCommands.buildUpon()
                .add(SessionCommand("CMD_TOGGLE_FAV", Bundle.EMPTY))
                .add(SessionCommand("ACTION_TOGGLE_FAVORITE", Bundle.EMPTY))
                .add(SessionCommand("CMD_JOI_TRIGGER", Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.accept(cmds, base.availablePlayerCommands)
        }

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                "CMD_TOGGLE_FAV", "ACTION_TOGGLE_FAVORITE" -> {
                    val added = if (RadioCommander.isPodcastMode) {
                        val p = RadioCommander.currentPodcastPreset ?: PodcastPreset(name = RadioCommander.currentStationTitle, artworkUrl = RadioCommander.currentArtworkUrl)
                        FavoritesAndRecentsStore.toggleFavoritePodcast(this@PlaybackService, p)
                    } else {
                        FavoritesAndRecentsStore.toggleFavoriteRadio(this@PlaybackService, RadioCommander.currentStationTitle, RadioCommander.currentStationSubtitle, RadioCommander.currentStreamUrl, RadioCommander.currentArtworkUrl)
                    }
                    RadioCommander.updateStatus(if (added) "Dodano do ulubionych" else "Usunięto z ulubionych")
                    refreshCustomLayout()
                }
                "CMD_JOI_TRIGGER" -> RadioCommander.mainHandler.post { JoiAssistant.toggleManualSession(this@PlaybackService) }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
            val ev = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
            if (ev != null && ev.action == KeyEvent.ACTION_DOWN) {
                val isCar = controllerInfo.packageName.contains("gearhead")
                if (!isCar && RadioCommander.hasBluetoothHeadsetConnected(this@PlaybackService)) {
                    if (ev.keyCode == KeyEvent.KEYCODE_HEADSETHOOK || ev.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                        ev.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || ev.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
                    ) {
                        RadioCommander.mainHandler.post { JoiAssistant.toggleManualSession(this@PlaybackService) }
                        return true
                    }
                }
            }
            return super.onMediaButtonEvent(session, controllerInfo, intent)
        }

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> {
            val root = MediaItem.Builder().setMediaId("ROOT")
                .setMediaMetadata(MediaMetadata.Builder().setTitle("MajsterRadio K-2049").setIsBrowsable(true).setIsPlayable(false).build())
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(root, params))
        }

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            return when (parentId) {
                "ROOT" -> Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(
                    folderItem("TAB_FAV", "★ Ulubione", "Ulubione stacje radiowe"),
                    folderItem("TAB_RECENT", "Ostatnio", "Ostatnio słuchane radia"),
                    folderItem("TAB_RADIOS", "Radio", "Polskie stacje radiowe"),
                    folderItem("TAB_PODCASTS", "Podcasty", "Polskie podcasty")
                ), params))
                "TAB_FAV" -> {
                    activeAutoScope = "RADIO"
                    val favs = FavoritesAndRecentsStore.getFavoriteRadios(this@PlaybackService).ifEmpty { Catalog.radios.take(6) }
                    Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(favs.map { radioToAutoItem(it) }), params))
                }
                "TAB_RECENT" -> {
                    activeAutoScope = "RADIO"
                    val recs = FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService).ifEmpty { Catalog.radios.take(8) }
                    Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(recs.map { radioToAutoItem(it) }), params))
                }
                "TAB_RADIOS" -> {
                    activeAutoScope = "RADIO"
                    Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(
                        folderItem("RAD_CAT::polecane", "Polecane PL", "Najpopularniejsze polskie stacje"),
                        folderItem("RAD_CAT::top_online", "Katalog PL (100+)", "Polskie stacje internetowe"),
                        folderItem("RAD_CAT::rock", "Rock i Alternatywa", "Antyradio, Eska ROCK, 357, Trójka"),
                        folderItem("RAD_CAT::info", "Informacje i Publicystyka", "TOK FM, PR24, RMF, RNŚ"),
                        folderItem("RAD_CAT::muzyka", "Muzyka, Pop i Chill", "Chillizet, RMF Classic, Złote Przeboje")
                    ), params))
                }
                "TAB_PODCASTS" -> {
                    activeAutoScope = "PODCAST"
                    Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(
                        folderItem("POD_FAV", "★ Ulubione", "Zapisane polskie podcasty"),
                        folderItem("POD_REC", "↺ Wznów odcinki", "Ostatnio słuchane odcinki"),
                        folderItem("POD_CATALOG", "Katalog", "Kategorie polskich podcastów")
                    ), params))
                }
                "POD_CATALOG" -> {
                    activeAutoScope = "PODCAST"
                    val cats = OnlineCatalogRepository.categories.map { cat ->
                        folderItem("POD_CAT::${cat.id}", cat.title, "Polskie podcasty")
                    }
                    Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(cats), params))
                }
                "POD_FAV" -> {
                    activeAutoScope = "PODCAST"
                    Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(FavoritesAndRecentsStore.getFavoritePodcasts(this@PlaybackService).map { podToFolderItem(it) }), params))
                }
                "POD_REC" -> {
                    activeAutoScope = "PODCAST"
                    val recs = PodcastHistoryStore.getRecentEpisodes(this@PlaybackService, 25).map { sp ->
                        val minPos = (sp.positionMs / 60_000L).coerceAtLeast(0L)
                        val meta = "↺ Wznów od ${minPos} min"
                        playableEpisodeItem("pod_saved::${sp.podcastName}::${sp.audioUrl}", sp.episodeTitle, sp.podcastName, meta, "", sp.artworkUrl)
                    }
                    Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(recs), params))
                }
                else -> {
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    RadioCommander.ioExecutor.execute {
                        val list = when {
                            parentId.startsWith("RAD_CAT::") -> {
                                activeAutoScope = "RADIO"
                                val sub = parentId.removePrefix("RAD_CAT::")
                                val stations = when (sub) {
                                    "polecane" -> Catalog.radios
                                    "rock" -> OnlineCatalogRepository.fetchTopPolishRadios(120).filter {
                                        val n = normalizePl("${it.name} ${it.subtitle}")
                                        n.contains("rock") || n.contains("anty") || n.contains("357") || n.contains("trojka") || n.contains("kampus")
                                    }.ifEmpty { Catalog.radios }
                                    "info" -> OnlineCatalogRepository.fetchTopPolishRadios(120).filter {
                                        val n = normalizePl("${it.name} ${it.subtitle}")
                                        n.contains("tok") || n.contains("24") || n.contains("info") || n.contains("news") || n.contains("rmf") || n.contains("swiat")
                                    }.ifEmpty { Catalog.radios }
                                    "muzyka" -> OnlineCatalogRepository.fetchTopPolishRadios(120).filter {
                                        val n = normalizePl("${it.name} ${it.subtitle}")
                                        n.contains("chill") || n.contains("classic") || n.contains("jazz") || n.contains("zlote") || n.contains("zet") || n.contains("maxx")
                                    }.ifEmpty { Catalog.radios }
                                    else -> OnlineCatalogRepository.fetchTopPolishRadios(120)
                                }
                                stations.map { radioToAutoItem(it) }
                            }
                            parentId.startsWith("POD_CAT::") -> {
                                activeAutoScope = "PODCAST"
                                OnlineCatalogRepository.fetchCategoryPodcasts(parentId.removePrefix("POD_CAT::"), 90).map { podToFolderItem(it) }
                            }
                            parentId.startsWith("POD_SHOW::") -> {
                                activeAutoScope = "PODCAST"
                                val name = parentId.removePrefix("POD_SHOW::")
                                val pod = Catalog.podcasts.firstOrNull { normalizePl(it.name) == normalizePl(name) }
                                    ?: FavoritesAndRecentsStore.getFavoritePodcasts(this@PlaybackService).firstOrNull { normalizePl(it.name) == normalizePl(name) }
                                    ?: OnlineCatalogRepository.searchPodcastsOnline(name).firstOrNull()
                                    ?: PodcastPreset(name = name)
                                OnlineCatalogRepository.fetchEpisodes(pod, 50).map { ep ->
                                    val savedMs = PodcastHistoryStore.findSavedPositionMs(this@PlaybackService, pod.name, ep.audioUrl)
                                    val durLabel = if (ep.durationSec > 0L) "${(ep.durationSec / 60L).coerceAtLeast(1L)} min" else "Odcinek podcastu"
                                    val metaLine = if (savedMs > 15_000L) "↺ Wznów (${savedMs / 60_000L} min) • $durLabel" else durLabel
                                    playableEpisodeItem(
                                        id = "pod_ep::${pod.name}::${ep.audioUrl}",
                                        title = ep.title,
                                        showName = pod.name,
                                        metaLine = metaLine,
                                        fullDesc = ep.description,
                                        artUrl = ep.artworkUrl.ifBlank { pod.artworkUrl }
                                    )
                                }
                            }
                            else -> emptyList()
                        }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(list), params))
                    }
                    future
                }
            }
        }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
            session.notifySearchResultChanged(browser, query, 40, params)
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            RadioCommander.ioExecutor.execute {
                val results = when {
                    query.startsWith("RADIO::") -> OnlineCatalogRepository.searchRadiosOnline(query.removePrefix("RADIO::").trim()).map { radioToAutoItem(it) }
                    query.startsWith("PODCAST::") -> OnlineCatalogRepository.searchPodcastsOnline(query.removePrefix("PODCAST::").trim()).map { podToFolderItem(it) }
                    browser.packageName.contains("gearhead") && activeAutoScope == "RADIO" ->
                        OnlineCatalogRepository.searchRadiosOnline(query).map { radioToAutoItem(it) }
                    browser.packageName.contains("gearhead") && activeAutoScope == "PODCAST" ->
                        OnlineCatalogRepository.searchPodcastsOnline(query).map { podToFolderItem(it) }
                    else -> {
                        val radios = OnlineCatalogRepository.searchRadiosOnline(query).take(20).map { radioToAutoItem(it) }
                        val pods = OnlineCatalogRepository.searchPodcastsOnline(query).take(25).map { podToFolderItem(it) }
                        radios + pods
                    }
                }
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(results), params))
            }
            return future
        }

        override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            RadioCommander.ioExecutor.execute {
                val first = mediaItems.firstOrNull()
                if (first == null) {
                    future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                    return@execute
                }
                val resolvedPair = resolvePlayableItem(first)
                future.set(MediaSession.MediaItemsWithStartPosition(listOf(resolvedPair.first), 0, resolvedPair.second))
            }
            return future
        }

        override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> {
            val future = SettableFuture.create<MutableList<MediaItem>>()
            RadioCommander.ioExecutor.execute {
                val out = mediaItems.map { resolvePlayableItem(it).first }.toMutableList()
                future.set(out)
            }
            return future
        }

        private fun resolvePlayableItem(item: MediaItem): Pair<MediaItem, Long> {
            val id = item.mediaId
            val md = item.mediaMetadata
            if (id.startsWith("pod_ep::") || id.startsWith("pod_saved::")) {
                val clean = id.removePrefix("pod_ep::").removePrefix("pod_saved::")
                val idx = clean.indexOf("::")
                val podName = if (idx > 0) clean.substring(0, idx) else (md.artist?.toString().orEmpty().ifBlank { "Podcast" })
                val audioUrl = if (idx > 0) clean.substring(idx + 2) else id
                val epTitle = md.title?.toString().orEmpty().ifBlank { podName }
                val art = md.artworkUri?.toString().orEmpty()
                val fullDesc = md.extras?.getString("full_description") ?: md.description?.toString().orEmpty()
                val podPreset = PodcastPreset(name = podName, artworkUrl = art)
                val epItem = EpisodeItem(title = epTitle, audioUrl = audioUrl, description = fullDesc, artworkUrl = art)

                RadioCommander.isPodcastMode = true
                RadioCommander.currentPodcastPreset = podPreset
                RadioCommander.currentEpisode = epItem
                RadioCommander.currentStationTitle = podName
                RadioCommander.channelTitle = podName
                RadioCommander.currentStationSubtitle = epTitle
                RadioCommander.currentLiveTrackTitle = epTitle
                RadioCommander.currentStreamUrl = audioUrl
                RadioCommander.currentArtworkUrl = art
                FavoritesAndRecentsStore.recordRecentPodcast(this@PlaybackService, podPreset)
                val resumeMs = PodcastHistoryStore.findSavedPositionMs(this@PlaybackService, podName, audioUrl)
                val built = RadioCommander.buildMediaItem(id, audioUrl, epTitle, podName, art, live = false, fullDesc = fullDesc)
                return built to (if (resumeMs > 5_000L) resumeMs else 0L)
            }

            val name = id.removePrefix("radio::").ifBlank { md.title?.toString().orEmpty() }
            val preset = OnlineCatalogRepository.findCachedRadio(name)
                ?: FavoritesAndRecentsStore.getFavoriteRadios(this@PlaybackService).firstOrNull { normalizePl(it.name) == normalizePl(name) }
                ?: FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService).firstOrNull { normalizePl(it.name) == normalizePl(name) }
                ?: OnlineCatalogRepository.searchRadiosOnline(name).firstOrNull()
                ?: Catalog.radios.first()

            RadioCommander.isPodcastMode = false
            RadioCommander.currentRadioPreset = preset
            RadioCommander.currentPodcastPreset = null
            RadioCommander.currentEpisode = null
            RadioCommander.currentStationTitle = preset.name
            RadioCommander.channelTitle = preset.name
            RadioCommander.currentStationSubtitle = preset.subtitle.ifBlank { "Radio na żywo" }
            RadioCommander.currentLiveTrackTitle = ""
            RadioCommander.currentStreamUrl = preset.streamUrl
            RadioCommander.currentArtworkUrl = preset.artworkUrl
            FavoritesAndRecentsStore.recordRecentRadio(this@PlaybackService, preset)
            val built = RadioCommander.buildMediaItem("radio::${preset.name}", preset.streamUrl, preset.name, RadioCommander.currentStationSubtitle, preset.artworkUrl, live = true)
            return built to 0L
        }

        private fun folderItem(id: String, title: String, subtitle: String): MediaItem =
            MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setIsBrowsable(true).setIsPlayable(false).build()).build()

        private fun radioToAutoItem(r: RadioPreset): MediaItem {
            val mb = MediaMetadata.Builder()
                .setTitle(r.name)
                .setArtist(r.subtitle)
                .setStation(r.name)
                .setSubtitle(r.subtitle)
                .setIsBrowsable(false)
                .setIsPlayable(true)
            if (r.artworkUrl.startsWith("http")) mb.setArtworkUri(Uri.parse(r.artworkUrl))
            else mb.setArtworkData(CarArtGenerator.getWebpBytes(r.name, false), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            return MediaItem.Builder().setMediaId("radio::${r.name}").setMediaMetadata(mb.build()).build()
        }

        private fun podToFolderItem(p: PodcastPreset): MediaItem {
            val mb = MediaMetadata.Builder().setTitle(p.name).setSubtitle(p.subtitle).setArtist(p.subtitle).setIsBrowsable(true).setIsPlayable(false)
            if (p.artworkUrl.startsWith("http")) mb.setArtworkUri(Uri.parse(p.artworkUrl))
            else mb.setArtworkData(CarArtGenerator.getWebpBytes(p.name, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            return MediaItem.Builder().setMediaId("POD_SHOW::${p.name}").setMediaMetadata(mb.build()).build()
        }

        private fun playableEpisodeItem(id: String, title: String, showName: String, metaLine: String, fullDesc: String, artUrl: String): MediaItem {
            val extras = Bundle().apply {
                if (fullDesc.isNotBlank()) {
                    putString("full_description", fullDesc)
                    putString("short_description", fullDesc.take(220))
                }
            }
            val mb = MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(showName)
                .setAlbumTitle(showName)
                .setSubtitle(metaLine)
                .setDescription(fullDesc)
                .setExtras(extras)
                .setIsBrowsable(false)
                .setIsPlayable(true)
            if (artUrl.startsWith("http")) mb.setArtworkUri(Uri.parse(artUrl))
            else mb.setArtworkData(CarArtGenerator.getWebpBytes(showName.ifBlank { title }, true), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            return MediaItem.Builder().setMediaId(id).setMediaMetadata(mb.build()).build()
        }
    }
}

class VoiceGuardService : Service() {
    companion object {
        private const val CHANNEL_ID = "joi_guard_bg_v2"
        private const val NOTIF_ID = 2049

        @Volatile var guardEnabled: Boolean = false

        var pausedForActiveJoi: Boolean
            get() = RadioCommander.pausedForActiveJoi
            set(value) { RadioCommander.pausedForActiveJoi = value }

        fun hasBluetoothHeadsetConnected(): Boolean = RadioCommander.hasBluetoothHeadsetConnected(RadioCommander.appContext)
        fun hasBluetoothHeadsetConnected(ctx: Context?): Boolean = RadioCommander.hasBluetoothHeadsetConnected(ctx)

        fun start(ctx: Context) {
            guardEnabled = true
            val app = ctx.applicationContext
            app.getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("voice_guard_active", true).apply()
            val intent = Intent(app, VoiceGuardService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
            } catch (_: Throwable) {}
            try { app.sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(app.packageName)) } catch (_: Throwable) {}
            RadioCommander.notifyUiState(app)
        }

        fun stop(ctx: Context) {
            guardEnabled = false
            val app = ctx.applicationContext
            app.getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("voice_guard_active", false).apply()
            try { app.stopService(Intent(app, VoiceGuardService::class.java)) } catch (_: Throwable) {}
            try { app.sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(app.packageName)) } catch (_: Throwable) {}
            RadioCommander.notifyUiState(app)
        }
    }

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        guardEnabled = true
        getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("voice_guard_active", true).apply()
        startForeground(NOTIF_ID, buildNotification())
        acquireWakeLock()
        try { sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(packageName)) } catch (_: Throwable) {}
        if (running.compareAndSet(false, true)) {
            worker = Thread({ standbyLoop() }, "JoiStandbyGuard").apply { start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        guardEnabled = false
        running.set(false)
        getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).edit().putBoolean("voice_guard_active", false).apply()
        worker?.interrupt()
        worker = null
        releaseWakeLock()
        try { sendBroadcast(Intent("pl.majsterradio.VOICE_GUARD_CHANGED").setPackage(packageName)) } catch (_: Throwable) {}
        RadioCommander.notifyUiState(applicationContext)
        super.onDestroy()
    }

    private fun standbyLoop() {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
        val buffer = ShortArray(1600)
        var lastTriggerMs = 0L

        while (running.get() && guardEnabled) {
            if (JoiAssistant.isSessionActive) {
                try { Thread.sleep(350L) } catch (_: InterruptedException) { break }
                continue
            }
            var rec: AudioRecord? = null
            try {
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    Thread.sleep(1_200L)
                    continue
                }
                rec.startRecording()
                var noiseFloor = 550.0
                var voicedFrames = 0

                while (running.get() && guardEnabled && !JoiAssistant.isSessionActive) {
                    val readCount = rec?.read(buffer, 0, buffer.size) ?: 0
                    if (readCount <= 0) {
                        Thread.sleep(60L)
                        continue
                    }
                    var sumSq = 0.0
                    for (i in 0 until readCount) {
                        val v = buffer.get(i).toDouble()
                        sumSq += v * v
                    }
                    val rms = sqrt(sumSq / readCount.toDouble())
                    noiseFloor = (noiseFloor * 0.96 + rms * 0.04).coerceIn(280.0, 3800.0)
                    val threshold = (noiseFloor * 3.2).coerceAtLeast(1950.0)

                    val now = System.currentTimeMillis()
                    if (rms > threshold && now - lastTriggerMs > 5_500L) {
                        voicedFrames++
                        if (voicedFrames >= 2) {
                            lastTriggerMs = now
                            voicedFrames = 0
                            try { rec?.stop() } catch (_: Throwable) {}
                            try { rec?.release() } catch (_: Throwable) {}
                            rec = null
                            RadioCommander.mainHandler.post { JoiAssistant.onBackgroundWakeDetected(applicationContext) }
                            Thread.sleep(1_500L)
                            break
                        }
                    } else {
                        voicedFrames = 0
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) {
                try { Thread.sleep(900L) } catch (_: InterruptedException) { break }
            } finally {
                try { rec?.stop() } catch (_: Throwable) {}
                try { rec?.release() } catch (_: Throwable) {}
            }
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajsterRadio:JoiGuardLock")
            if (wakeLock?.isHeld == false) wakeLock?.acquire(6 * 60 * 60 * 1000L)
        } catch (_: Throwable) {}
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Joi Czuwanie w Tle", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Joi • Tryb Tło Aktywny")
            .setContentText("Czuwanie głosowe włączone")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
