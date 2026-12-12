package pl.majsterradio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.LruCache
import android.util.Xml
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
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
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

operator fun Boolean.invoke(): Boolean = this

private val MAJSTER_DIACRITICS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
private val HTML_TAG_REGEX = Regex("<[^>]+>")

fun normalizePl(input: String?): String {
    if (input.isNullOrBlank()) return ""
    val lower = input.lowercase(Locale.forLanguageTag("pl-PL"))
    val sb = StringBuilder(lower.length)
    for (ch in lower) {
        when (ch) {
            'ą' -> sb.append('a'); 'ć' -> sb.append('c'); 'ę' -> sb.append('e')
            'ł' -> sb.append('l'); 'ń' -> sb.append('n'); 'ó' -> sb.append('o')
            'ś' -> sb.append('s'); 'ź', 'ż' -> sb.append('z')
            else -> sb.append(ch)
        }
    }
    return Normalizer.normalize(sb.toString(), Normalizer.Form.NFD)
        .replace(MAJSTER_DIACRITICS_REGEX, "")
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

@JvmName("normalizePlExt")
fun String.normalizePl(): String = normalizePl(this as String?)

private fun cleanHtmlDesc(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    return raw.replace("<![CDATA[", "").replace("]]>", "")
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("(?i)</p>"), "\n\n")
        .replace(HTML_TAG_REGEX, " ")
        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\n\\s*\\n+"), "\n\n")
        .trim()
}

data class StreamVariant(
    val label: String,
    val url: String,
    val bitrateKbps: Int = 128,
    val codec: String = "MP3"
)

data class RadioPreset(
    val name: String,
    val code: String,
    val badgeStyle: String = "BOX",
    val badgeBgHex: String = "#1E293B",
    val badgeFgHex: String = "#FFFFFF",
    val subtitle: String = "Polska • Na żywo",
    val subtitleHex: String = "#00DCEB",
    val searchQuery: String = name,
    val directUrls: List<String> = emptyList(),
    val keywords: List<String> = listOf(normalizePl(name)),
    val artworkUrl: String = "",
    val streamVariants: List<StreamVariant> = emptyList()
) {
    val title: String get() = name
    val streamUrl: String get() = streamVariants.firstOrNull()?.url ?: directUrls.firstOrNull().orEmpty()
    val accentHex: String get() = subtitleHex

    fun resolvedVariants(): List<StreamVariant> {
        if (streamVariants.isNotEmpty()) return streamVariants
        return directUrls.mapIndexed { idx, u ->
            val low = u.lowercase(Locale.ROOT)
            val codec = when {
                low.contains(".aac") || low.contains("m3u8") -> "AAC"
                low.contains(".ogg") || low.contains("opus") -> "OGG"
                else -> "MP3"
            }
            val kbps = when {
                low.contains("320") -> 320
                low.contains("256") -> 256
                low.contains("192") -> 192
                low.contains("64") || codec == "AAC" -> 96
                idx == 0 -> 128
                else -> 96
            }
            val suffix = if (idx > 0) " #${idx + 1}" else ""
            StreamVariant("${kbps}k $codec$suffix", u, kbps, codec)
        }
    }
}

data class PodcastPreset(
    val name: String,
    val topLine: String = "PODCAST",
    val botLine: String = "POLSKA",
    val badgeBgStart: String = "#1E293B",
    val badgeBgEnd: String = "#0F172A",
    val accentHex: String = "#38BDF8",
    val subtitle: String = "Podcast • Polska",
    val rssUrls: List<String> = emptyList(),
    val itunesQuery: String = name,
    val keywords: List<String> = listOf(normalizePl(name)),
    val artworkUrl: String = "",
    val itunesId: String = "",
    val categoryTag: String = "p_talks"
) {
    val title: String get() = name
    val feedUrl: String get() = rssUrls.firstOrNull().orEmpty()
}

data class EpisodeItem(
    val title: String,
    val audioUrl: String,
    val pubDate: String = "",
    val durationLabel: String = "",
    val description: String = "",
    val durationMs: Long = 0L,
    val artworkUrl: String = ""
)

data class SavedProgress(
    val audioUrl: String,
    val podcastName: String,
    val episodeTitle: String,
    val positionMs: Long,
    val durationMs: Long,
    val accentHex: String = "#FF8A00",
    val updatedAt: Long = System.currentTimeMillis(),
    val artworkUrl: String = "",
    val episodeKey: String = audioUrl
) {
    val updatedAtMs: Long get() = updatedAt
}

data class SavedRadioItem(
    val name: String,
    val subtitle: String,
    val streamUrl: String,
    val artworkUrl: String,
    val isCatalogPreset: Boolean,
    val timestamp: Long
)

data class OnlineRadioHit(
    val name: String,
    val streamUrl: String,
    val subtitle: String,
    val artworkUrl: String = "",
    val variants: List<StreamVariant> = listOf(StreamVariant("128k MP3", streamUrl, 128, "MP3"))
)

data class CatalogCategorySpec(
    val id: String,
    val title: String,
    val subtitle: String,
    val queryOrTag: String
)

object Catalog {
    val radios = listOf(
        RadioPreset(
            "Radio Eska", "eska", "ESKA", "#FF5E00", "#FFFFFF", "eska.pl, Hity na czasie", "#FF8A00", "Radio Eska Warszawa",
            listOf("https://ic1.smcdn.pl/2380-1.mp3", "https://radio.stream.smcdn.pl/icradio-p/2380-1.aac/playlist.m3u8", "https://ic2.smcdn.pl/2380-1.mp3"),
            listOf("eska", "eske", "eski", "radio eska"),
            streamVariants = listOf(
                StreamVariant("128k MP3 (HQ)", "https://ic1.smcdn.pl/2380-1.mp3", 128, "MP3"),
                StreamVariant("96k AAC+ (Oszczędny)", "https://radio.stream.smcdn.pl/icradio-p/2380-1.aac/playlist.m3u8", 96, "AAC"),
                StreamVariant("128k MP3 (Zapasowy)", "https://ic2.smcdn.pl/2380-1.mp3", 128, "MP3")
            )
        ),
        RadioPreset(
            "Radio ZET", "ZET", "ZET", "#E30613", "#FFFFFF", "radiozet.pl, Siła Muzyki", "#FF5252", "Radio ZET",
            listOf("https://zt.cdn.eurozet.pl/zet-net.mp3", "https://zet-net-01.cdn.eurozet.pl/zet-net.mp3", "https://n-15-12.dcs.redcdn.pl/sc/o2/Eurozet/live/audio.livx"),
            listOf("zet", "zetka", "zetke", "radio zet"),
            streamVariants = listOf(
                StreamVariant("128k MP3 (Główny)", "https://zt.cdn.eurozet.pl/zet-net.mp3", 128, "MP3"),
                StreamVariant("128k MP3 (Serwer 2)", "https://zet-net-01.cdn.eurozet.pl/zet-net.mp3", 128, "MP3"),
                StreamVariant("64k AAC (Mobilny)", "https://n-15-12.dcs.redcdn.pl/sc/o2/Eurozet/live/audio.livx", 64, "AAC")
            )
        ),
        RadioPreset(
            "VOX FM", "VOX", "VOX", "#FF9800", "#FFFFFF", "voxfm.pl, W rytmie hitów", "#00DCEB", "VOX FM",
            listOf("https://ic1.smcdn.pl/3990-1.mp3", "https://radio.stream.smcdn.pl/icradio-p/3990-1.aac/playlist.m3u8", "https://ic2.smcdn.pl/3990-1.mp3"),
            listOf("vox", "woks", "voks", "vox fm"),
            streamVariants = listOf(
                StreamVariant("128k MP3 (HQ)", "https://ic1.smcdn.pl/3990-1.mp3", 128, "MP3"),
                StreamVariant("96k AAC+ (Mobilny)", "https://radio.stream.smcdn.pl/icradio-p/3990-1.aac/playlist.m3u8", 96, "AAC"),
                StreamVariant("128k MP3 (Zapasowy)", "https://ic2.smcdn.pl/3990-1.mp3", 128, "MP3")
            )
        ),
        RadioPreset(
            "Meloradio", "melo", "MELO", "#9C27B0", "#FFD54F", "meloradio.pl, Łagodne przeboje", "#AEEA00", "Meloradio",
            listOf("https://ml.cdn.eurozet.pl/mel-net.mp3", "https://n-4-2.dcs.redcdn.pl/sc/o2/Eurozet/live/meloradio.livx"),
            listOf("melo", "meloradio", "melo radio"),
            streamVariants = listOf(
                StreamVariant("128k MP3 (HQ)", "https://ml.cdn.eurozet.pl/mel-net.mp3", 128, "MP3"),
                StreamVariant("64k AAC (Mobilny)", "https://n-4-2.dcs.redcdn.pl/sc/o2/Eurozet/live/meloradio.livx", 64, "AAC")
            )
        ),
        RadioPreset(
            "Złote Przeboje", "ZŁOTE", "ZLOTE", "#FFB300", "#1A1200", "zloteprzeboje.pl, Największe klasyki", "#FFD54F", "Złote Przeboje",
            listOf("https://radiostream.pl/tuba9-1.mp3", "https://radiostream.pl/tuba8920-1.mp3"),
            listOf("zlote", "zlote przeboje", "klasyki"),
            streamVariants = listOf(
                StreamVariant("128k MP3 (HQ)", "https://radiostream.pl/tuba9-1.mp3", 128, "MP3"),
                StreamVariant("96k MP3 (Zapasowy)", "https://radiostream.pl/tuba8920-1.mp3", 96, "MP3")
            )
        ),
        RadioPreset(
            "Radio 357", "357", "BOX", "#1D130B", "#FF8A00", "radio357.pl, Audycje autorskie", "#FF8A00", "Radio 357",
            listOf("https://stream.rcs.revma.com/ye5kghkgcm0uv", "https://n17a-eu.rcs.revma.com/ye5kghkgcm0uv"),
            listOf("357", "trzysta piecdziesiat", "radio 357"),
            streamVariants = listOf(
                StreamVariant("128k AAC/MP3 (Główny)", "https://stream.rcs.revma.com/ye5kghkgcm0uv", 128, "AAC"),
                StreamVariant("128k AAC (Mirror EU)", "https://n17a-eu.rcs.revma.com/ye5kghkgcm0uv", 128, "AAC")
            )
        ),
        RadioPreset(
            "Radio Nowy Świat", "RNŚ", "BOX", "#0B1D26", "#00DCEB", "nowyswiat.online, Warszawa, PL", "#00DCEB", "Radio Nowy Świat",
            listOf("https://stream.rcs.revma.com/ypqt40u0x1zuv", "https://n07a-eu.rcs.revma.com/ypqt40u0x1zuv"),
            listOf("nowy swiat", "rns", "radio nowy swiat"),
            streamVariants = listOf(
                StreamVariant("128k MP3 (HQ)", "https://stream.rcs.revma.com/ypqt40u0x1zuv", 128, "MP3"),
                StreamVariant("128k MP3 (Mirror EU)", "https://n07a-eu.rcs.revma.com/ypqt40u0x1zuv", 128, "MP3")
            )
        ),
        RadioPreset(
            "TOK FM", "TOK", "BOX", "#0D3746", "#40C4FF", "tokfm.pl, Pierwsze Radio Informacyjne", "#00DCEB", "TOK FM",
            listOf("https://radiostream.pl/tuba10-1.mp3", "https://radiostream.pl/tuba10-2.mp3"),
            listOf("tok", "tok fm", "radio tok"),
            streamVariants = listOf(
                StreamVariant("128k MP3 (HQ)", "https://radiostream.pl/tuba10-1.mp3", 128, "MP3"),
                StreamVariant("64k MP3 (Mobilny)", "https://radiostream.pl/tuba10-2.mp3", 64, "MP3")
            )
        ),
        RadioPreset(
            "Plus Warszawa", "Plus+", "PLUS", "#FFD600", "#0B1B3D", "radioplus.pl, Warszawa 96,5 FM", "#FFD740", "Radio Plus Warszawa",
            listOf("https://ic1.smcdn.pl/4000-1.mp3", "https://pl02.cdn.eurozet.pl/plu-waw.mp3", "https://ic2.smcdn.pl/4000-1.mp3"),
            listOf("plus", "plus warszawa", "radio plus"),
            streamVariants = listOf(
                StreamVariant("128k MP3 (HQ)", "https://ic1.smcdn.pl/4000-1.mp3", 128, "MP3"),
                StreamVariant("128k MP3 (Eurozet)", "https://pl02.cdn.eurozet.pl/plu-waw.mp3", 128, "MP3"),
                StreamVariant("128k MP3 (Zapasowy)", "https://ic2.smcdn.pl/4000-1.mp3", 128, "MP3")
            )
        ),
        RadioPreset(
            "Radio Kolor", "103", "KOLOR", "#00ACC1", "#FFFFFF", "radiokolor.pl, Warszawa 103 FM", "#00E5FF", "Radio Kolor 103",
            listOf("https://stream.radiokolor.pl:8000/kolor128.mp3", "http://stream.radiokolor.pl:8000/kolor128.mp3"),
            listOf("kolor", "radio kolor", "sto trzy")
        ),
        RadioPreset(
            "Radio FaMa", "FaMa", "FAMA", "#1E88E5", "#FFEB3B", "radiofama.com.pl, Muzyczna energia", "#40C4FF", "Radio FaMa",
            listOf("https://stream2.nadaje.com:8076/;stream.mp3", "http://stream2.nadaje.com:8076/;"),
            listOf("fama", "radio fama")
        )
    )

    val podcasts = listOf(
        PodcastPreset("Przemek Górczyk", "PRZEMEK", "GÓRCZYK", "#2E1509", "#120804", "#FFAB40",
            "Długie rozmowy i wywiady", emptyList(), "Przemek Górczyk Podcast",
            listOf("przemek", "gorczyk", "przemek gorczyk"), itunesId = "1570490820", categoryTag = "p_talks"),
        PodcastPreset("Astrofaza", "ASTRO", "FAZA", "#0E293B", "#07131D", "#00DCEB",
            "Kosmos i astrofizyka • Piotr Kosek", listOf("https://anchor.fm/s/4b58f7dc/podcast/rss"), "Astrofaza",
            listOf("astrofaza", "astro faza", "kosmos"), itunesId = "1552645388", categoryTag = "p_science_tech"),
        PodcastPreset("Radio Naukowe", "NAUKA", "2049", "#2C1029", "#130712", "#FF4081",
            "Rozmowy z naukowcami • Karolina Głowacka", listOf("https://radionaukowe.pl/feed/podcast/"), "Radio Naukowe Karolina Głowacka",
            listOf("radio naukowe", "naukowe", "glowacka"), itunesId = "1514046835", categoryTag = "p_science_tech"),
        PodcastPreset("Dział Zagraniczny", "DZ", "REPORT", "#331A08", "#140903", "#FF9100",
            "Reportaże ze świata • Maciej Okraszewski", listOf("https://anchor.fm/s/127b1050/podcast/rss"), "Dział Zagraniczny",
            listOf("dzial zagraniczny", "zagraniczny", "okraszewski"), itunesId = "1496644462", categoryTag = "p_geopolitics"),
        PodcastPreset("Didaskalia", "DIDA", "SKALIA", "#1A2238", "#0A0E17", "#60A5FA",
            "Geopolityka i wywiady • Patrycjusz Wyżga", emptyList(), "didaskalia Patrycjusz Wyżga",
            listOf("didaskalia", "wyzga", "patrycjusz wyzga"), itunesId = "1653520813", categoryTag = "p_geopolitics"),
        PodcastPreset("Raport o stanie świata", "RAPORT", "ŚWIATA", "#2B190E", "#120A05", "#FB923C",
            "Dariusz Rosiak • Wydarzenia na świecie", emptyList(), "Raport o stanie świata Dariusz Rosiak",
            listOf("raport o stanie swiata", "rosiak", "dariusz rosiak"), itunesId = "1501713697", categoryTag = "p_geopolitics"),
        PodcastPreset("Kryminatorium", "KRYMI", "NATORIUM", "#2D0C14", "#120508", "#F43F5E",
            "Zagadki kryminalne • Marcin Myszka", emptyList(), "Kryminatorium Marcin Myszka",
            listOf("kryminatorium", "myszka", "marcin myszka"), itunesId = "1419184852", categoryTag = "p_crime"),
        PodcastPreset("Imponderabilia", "IMPONDE", "RABILIA", "#142822", "#07120F", "#34D399",
            "Długie rozmowy • Karol Paciorek", emptyList(), "Imponderabilia Karol Paciorek",
            listOf("imponderabilia", "paciorek", "karol paciorek"), itunesId = "1440892623", categoryTag = "p_talks"),
        PodcastPreset("Podsiadło Kotarski", "PODSIADŁO", "KOTARSKI", "#261433", "#100817", "#EA80FC",
            "Dawid Podsiadło i Radek Kotarski", emptyList(), "Podsiadło Kotarski Podcast",
            listOf("podsiadlo", "kotarski", "podsiadlo kotarski"), categoryTag = "p_talks"),
        PodcastPreset("Nauka. To Lubię", "NAUKA", "TO LUBIĘ", "#0A223D", "#050F1C", "#40C4FF",
            "Popularyzacja nauki • dr Tomasz Rożek", emptyList(), "Nauka To Lubię Tomasz Rożek",
            listOf("nauka to lubie", "rozek", "tomasz rozek"), categoryTag = "p_science_tech")
    )
}

object RadioEpgEngine {
    private data class EpgSlot(val startHour: Int, val endHour: Int, val title: String, val hostOrDesc: String)

    fun buildEpgCard(stationName: String, stationSubtitle: String, currentRdsTrack: String, trackHistory: List<String>, streamQualityBadge: String): String {
        val norm = normalizePl(stationName)
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw"))
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val dayOfWeek = cal.get(Calendar.DAY_OF_WEEK)
        val isWeekend = (dayOfWeek == Calendar.SATURDAY || dayOfWeek == Calendar.SUNDAY)

        val slots = resolveScheduleSlots(norm, isWeekend)
        val currentIdx = slots.indexOfFirst { hour >= it.startHour && hour < it.endHour }.let { if (it < 0) 0 else it }
        val curSlot = slots.get(currentIdx)
        val nextSlot1 = slots.get((currentIdx + 1) % slots.size)
        val nextSlot2 = slots.get((currentIdx + 2) % slots.size)

        return buildString {
            val clockStr = "%02d:%02d".format(hour, minute)
            append("🕒 RAMÓWKA ($clockStr) • STRUMIEŃ: $streamQualityBadge\n")
            append("▶ TERAZ (${fmtH(curSlot.startHour)}–${fmtH(curSlot.endHour)}): ${curSlot.title}\n")
            if (curSlot.hostOrDesc.isNotBlank()) append("   ${curSlot.hostOrDesc}\n")
            append("⏭ NASTĘPNIE (${fmtH(nextSlot1.startHour)}–${fmtH(nextSlot1.endHour)}): ${nextSlot1.title}\n")
            append("📅 PÓŹNIEJ (${fmtH(nextSlot2.startHour)}–${fmtH(nextSlot2.endHour)}): ${nextSlot2.title}")

            val cleanRds = currentRdsTrack.removePrefix("NA ŻYWO:").trim()
            val validRds = cleanRds.isNotBlank() &&
                !cleanRds.equals(stationName, ignoreCase = true) &&
                !cleanRds.equals(stationSubtitle, ignoreCase = true) &&
                !cleanRds.contains("Gotowy do odbioru", ignoreCase = true) &&
                !cleanRds.contains("TRANSMISJA LIVE", ignoreCase = true) &&
                !cleanRds.contains("Wstrzymano", ignoreCase = true)

            if (validRds || trackHistory.isNotEmpty()) {
                append("\n\n🎵 NA ANTENIE (RDS / STREAM):\n")
                if (validRds) append("• TERAZ: $cleanRds\n")
                trackHistory.filter { !it.equals(cleanRds, ignoreCase = true) }.take(4).forEach { prev ->
                    append("• Wcześniej: $prev\n")
                }
            } else {
                append("\n\n📡 DANE STACJI:\n")
                append("• Kanał: $stationName (${stationSubtitle.ifBlank { "Polska • Na żywo" }})")
            }
        }.trim()
    }

    private fun fmtH(h: Int): String = "%02d:00".format(h % 24)

    private fun resolveScheduleSlots(norm: String, weekend: Boolean): List<EpgSlot> = when {
        norm.contains("tok") -> if (!weekend) listOf(
            EpgSlot(0, 5, "Nocne pasmo podcastowe TOK FM", "Powtórki najlepszych rozmów i analiz dnia"),
            EpgSlot(5, 7, "Pierwsze Śniadanie w TOK-u", "Piotr Maślak • Przegląd prasy i poranne komentarze"),
            EpgSlot(7, 9, "Poranek Radia TOK FM", "Główne wywiady polityczne o 7:15 i 8:00 • Informacje co 20 min"),
            EpgSlot(9, 12, "Przedpołudnie i OFF Czarek", "Karolina Lewicka / Cezary Łasiczka • Społeczeństwo i nauka"),
            EpgSlot(12, 15, "Połączenie i Mikrofon TOK FM", "Jakub Janiszewski • Sprawy międzynarodowe i głosy słuchaczy"),
            EpgSlot(15, 18, "Popołudnie Radia TOK FM i EKG", "Maciej Głogowski / Tomasz Setta • Gospodarka, prawo i wydarzenia dnia"),
            EpgSlot(18, 20, "Wywiad Polityczny i Kultura", "Analizy wieczorne, debaty ekspertów i magazyn kulturalny"),
            EpgSlot(20, 24, "Wieczorne Rozmowy i Światopodgląd", "Agnieszka Lichnerowicz • Geopolityka i publicystyka wieczorna")
        ) else listOf(
            EpgSlot(0, 7, "Nocne archiwum TOK FM", "Wybrane audycje autorskie tygodnia"),
            EpgSlot(7, 10, "Weekendowy Poranek TOK FM", "Przegląd najważniejszych wydarzeń tygodnia i rozmowy z gośćmi"),
            EpgSlot(10, 14, "Magazyny autorskie: Nauka, Historia i Książki", "Audycje tematyczne, reportaże i kultura"),
            EpgSlot(14, 18, "Popołudnie Weekendowe TOK FM", "Podsumowania międzynarodowe, sport i społeczeństwo"),
            EpgSlot(18, 24, "Wieczór Reportażu i Publicystyki", "Długie rozmowy i dokumenty radiowe")
        )
        norm.contains("357") -> if (!weekend) listOf(
            EpgSlot(0, 6, "Nocna playlista Radia 357", "Autorska selekcja muzyczna bez reklam"),
            EpgSlot(6, 9, "Ranek w Radiu 357", "Marcin Łukawski, Krystian Hanke • Publicystyka i przegląd prasy"),
            EpgSlot(9, 12, "Kieruj się na południe", "Marek Niedźwiecki / Piotr Stelmach • Autorskie pasmo muzyczne"),
            EpgSlot(12, 15, "Co Państwo na to? / Mam grać?", "Kuba Strzyczkowski i redakcja muzyczna 357"),
            EpgSlot(15, 16, "Wróżenie z fusów / Popołudniówka", "Komentarze, kultura i aktualności"),
            EpgSlot(16, 19, "Popołudniówka 357 (lub Lista Piosenek w pt.)", "Ernest Zozuń / Michał Olszański • Raport z kraju i ze świata"),
            EpgSlot(19, 22, "Wieczorne audycje autorskie 357", "Piotr Stelmach, Tomasz Michniewicz, Katarzyna Borowiecka"),
            EpgSlot(22, 24, "Nocne brzmienia 357", "Muzyka alternatywna, jazz i elektronika")
        ) else listOf(
            EpgSlot(0, 7, "Noc w Radiu 357", "Spokojne brzmienia i powtórki autorskie"),
            EpgSlot(7, 10, "Leniwy Poranek Weekendowy 357", "Kawa, rozmowy o kulturze i autorska muzyka"),
            EpgSlot(10, 15, "Zakamarki / Patronautyka / Audycje autorskie", "Marek Niedźwiecki i zespół Radia 357"),
            EpgSlot(15, 19, "Popołudnie z reportażem i muzyką świata", "Podróże, kuchnia i wywiady"),
            EpgSlot(19, 24, "Wieczorne sety autorskie 357", "Koncerty, winyle i brzmienia klubowe")
        )
        norm.contains("nowy swiat") || norm.contains("rns") -> listOf(
            EpgSlot(0, 6, "Nocna zmiana Nowego Światu", "Klasyka rocka, bluesa i jazzu"),
            EpgSlot(6, 9, "Poranna Manna / Nowy Świt", "Wojciech Mann / Katarzyna Kasia • Poranne rozmowy i muzyka"),
            EpgSlot(9, 13, "W środku dnia", "Pasmo muzyczno-kulturalne Radia Nowy Świat"),
            EpgSlot(13, 16, "Muzyka bardzo poważna i autorska", "Selekcja redakcji muzycznej RNŚ"),
            EpgSlot(16, 19, "Popołudnie w Nowym Świecie", "Publicystyka, felietony i aktualności ze świata"),
            EpgSlot(19, 24, "Wieczorne salony muzyczne RNŚ", "Audycje autorskie: rock, poezja śpiewana i jazz")
        )
        norm.contains("rmf") && !norm.contains("classic") && !norm.contains("maxx") -> listOf(
            EpgSlot(0, 5, "Dobra Nocka w RMF FM", "Najlepsza muzyka w nocy i Fakty RMF FM"),
            EpgSlot(5, 9, "Wstawaj, szkoda dnia! + Poranna Rozmowa (8:02)", "Poranny program RMF FM i Fakty co 30 minut"),
            EpgSlot(9, 14, "Byle do piątku", "Towarzyskie pasmo muzyczne, konkursy i Fakty co godzinę"),
            EpgSlot(14, 19, "Lepsza połowa dnia + Popołudniowa Rozmowa (18:02)", "Popołudniowe hity, raporty drogowe i wydarzenia dnia"),
            EpgSlot(19, 24, "PopliSTA RMF FM i Wieczorne granie", "Notowanie najpopularniejszych przebojów w Polsce")
        )
        norm.contains("zet") -> listOf(
            EpgSlot(0, 6, "Nocna Siła Muzyki Radia ZET", "Przeboje na noc i Wiadomości Radia ZET"),
            EpgSlot(6, 10, "Dzień Dobry Bardzo + Gość Radia ZET (8:02)", "Poranne pasmo rozrywkowe i rozmowa polityczna"),
            EpgSlot(10, 14, "Siła Muzyki — Przedpołudnie", "Największe przeboje i wiadomości o pełnej godzinie"),
            EpgSlot(14, 18, "Uważam ZET — Popołudnie", "Popołudniowy magazyn rozrywkowy i wiadomości z dróg"),
            EpgSlot(18, 24, "Lista Przebojów Radia ZET i Wieczór", "Głosowanie słuchaczy i wieczorna Siła Muzyki")
        )
        norm.contains("eska") -> listOf(
            EpgSlot(0, 6, "Nocna zmiana Hity na Czasie", "Non-stop energetyczne hity bez przerw"),
            EpgSlot(6, 9, "Obudź się na Jankesa!", "Krzysztof „Jankes” Jankowski • Poranny show Radia Eska"),
            EpgSlot(9, 15, "Hity na Czasie — W pracy i w trasie", "Najgorętsze nowości muzyczne w Polsce"),
            EpgSlot(15, 18, "Wrzuć na luz!", "Popołudniowe pasmo rozrywkowe w drodze z pracy"),
            EpgSlot(18, 24, "ImprESKA & Gorąca 20 Radia Eska", "Codzienne notowanie Gorącej 20 i wieczorne klubowe hity")
        )
        norm.contains("vox") -> listOf(
            EpgSlot(0, 6, "Noc w rytmie hitów VOX FM", "Taneczne klasyki lat 80., 90. i współczesne"),
            EpgSlot(6, 9, "Pierwsza Zmiana VOX FM", "Poranne budzenie z humorem i energetycznymi hitami"),
            EpgSlot(9, 14, "W rytmie hitów — Dzień z VOX FM", "Muzyka do pracy i jazdy samochodem"),
            EpgSlot(14, 18, "Popołudnie z VOX FM", "Największe przeboje taneczne i informacje dla kierowców"),
            EpgSlot(18, 24, "Best Lista VOX FM i Wieczór Taneczny", "Notowanie przebojów i miks klubowy")
        )
        norm.contains("zlote") -> listOf(
            EpgSlot(0, 6, "Złota Noc", "Spokojne klasyki lat 70., 80. i 90."),
            EpgSlot(6, 10, "Złote Przeboje na Dzień Dobry!", "Poranna porcja ponadczasowych przebojów i wiadomości"),
            EpgSlot(10, 14, "Złote Przeboje w pracy", "Największe polskie i światowe klasyki"),
            EpgSlot(14, 18, "Popołudnie ze Złotymi Przebojami", "Dobre wspomnienia, muzyczne ciekawostki i klasyka pop-rocka"),
            EpgSlot(18, 24, "Wieczór Klasyków", "Ballady rockowe i przeboje wszech czasów")
        )
        norm.contains("melo") -> listOf(
            EpgSlot(0, 6, "Nocny Chillout Meloradia", "Łagodne brzmienia do snu i nocnej jazdy"),
            EpgSlot(6, 10, "Poranek w Meloradiu", "Spokojny start dnia bez pośpiechu • Łagodne przeboje"),
            EpgSlot(10, 15, "Twój dzień z Meloradiem", "Przyjemna muzyka tła do skupienia i pracy"),
            EpgSlot(15, 19, "Popołudniowy relaks", "Ciepłe brzmienia pop, soul i soft-rock"),
            EpgSlot(19, 24, "Wieczór z łagodną muzyką", "Nastrojowe ballady i akustyczne aranżacje")
        )
        norm.contains("plus") -> listOf(
            EpgSlot(0, 6, "Noc z Radiem Plus — Przeboje z nutką nostalgii", "Spokojne hity minionych dekad"),
            EpgSlot(6, 9, "Kto rano wstaje + Sedno Sprawy (8:00)", "Poranny program i wywiad polityczny Jacka Prusinowskiego"),
            EpgSlot(9, 15, "Przeboje z nutką nostalgii", "Najbardziej lubiane piosenki lat 80. i 90."),
            EpgSlot(15, 19, "Popołudnie z Radiem Plus", "Informacje lokalne, pogoda i przeboje w trasę"),
            EpgSlot(19, 24, "Wieczorne rozmowy i Nocna Zmiana", "Publicystyka społeczna i łagodne przeboje")
        )
        norm.contains("polskie radio") || norm.contains("jedynka") || norm.contains("trojka") || norm.contains("pr24") -> listOf(
            EpgSlot(0, 6, "Noc z Polskim Radiem", "Audycje nocne, rozmowy ze słuchaczami i archiwa"),
            EpgSlot(6, 9, "Sygnały Dnia / Zapraszamy do Trójki", "Aktualności o pełnej godzinie i rozmowy poranne"),
            EpgSlot(9, 12, "Cztery Pory Roku / Przedpołudnie", "Poradniki, kultura i polska muzyka"),
            EpgSlot(12, 16, "W samo południe i Popołudniowe pasmo", "Serwisy informacyjne i magazyny reporterów"),
            EpgSlot(16, 19, "Popołudnie z Polskim Radiem", "Podsumowanie wydarzeń z kraju i ze świata"),
            EpgSlot(19, 24, "Wieczór z Kulturą, Teatrem i Muzyką Autorską", "Słuchowiska, koncerty i publicystyka międzynarodowa")
        )
        norm.contains("antyradio") || norm.contains("eska rock") || norm.contains("rock") -> listOf(
            EpgSlot(0, 6, "Nocny Rock bez kompromisów", "Klasyka rocka i metalu przez całą noc"),
            EpgSlot(6, 10, "Ostry Poranek Rockowy", "Energetyczny rock na rozbudzenie i przegląd wydarzeń"),
            EpgSlot(10, 15, "Rock w pracy — Największe riffy wszech czasów", "Polski i światowy rock bez popowej waty"),
            EpgSlot(15, 19, "Rockowa jazda popołudniowa", "Nowości gitarowe i klasyki w trasę"),
            EpgSlot(19, 24, "Wieczorne audycje koneserskie i koncertowe", "Albumy koncepcyjne, alternatywa i cięższe brzmienia")
        )
        else -> listOf(
            EpgSlot(0, 6, "Pasmo Nocne Non-Stop", "Muzyka nocna i automatyczna emisja strumieniowa 24/7"),
            EpgSlot(6, 10, "Pasmo Poranne na Żywo", "Poranna energia, serwisy pogodowe i przegląd dnia"),
            EpgSlot(10, 14, "Pasmo Przedpołudniowe", "Muzyka towarzysząca i wiadomości ze stacji"),
            EpgSlot(14, 18, "Pasmo Popołudniowe w Trasie", "Popołudniowy program na żywo i hity dnia"),
            EpgSlot(18, 22, "Pasmo Wieczorne i Audycje Tematyczne", "Wieczorna selekcja muzyczna stacji"),
            EpgSlot(22, 24, "Wieczorny Chillout na Antenie", "Nastrojowe zakończenie dnia")
        )
    }
}

object OnlineArtworkCache {
    private const val MAX_DISK_BYTES = 160L * 1024L * 1024L
    private val memCache = ConcurrentHashMap<String, ByteArray>()
    private val inFlightUrls = ConcurrentHashMap.newKeySet<String>()
    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefetchSemaphore = Semaphore(4)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var diskTrimChecked = false

    var onArtworkCached: ((String) -> Unit)? = null

    private val bitmapRamCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    private val artHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun getInstantBitmap(context: Context, url: String): Bitmap? {
        if (url.isBlank()) return null
        bitmapRamCache.get(url)?.takeIf { !it.isRecycled }?.let { return it }
        val diskBytes = getCachedBytes(context, url) ?: return null
        return runCatching {
            BitmapFactory.decodeByteArray(diskBytes, 0, diskBytes.size)?.also { bitmapRamCache.put(url, it) }
        }.getOrNull()
    }

    fun getCachedBytes(context: Context, url: String): ByteArray? {
        if (url.isBlank()) return null
        memCache.get(url)?.let { return it }

        val persistentFile = getPersistentDiskFile(context, url)
        if (persistentFile.exists() && persistentFile.length() > 128L) {
            return runCatching {
                persistentFile.readBytes().also { if (memCache.size < 320) memCache.put(url, it) }
            }.getOrNull()
        }

        val legacyFile = getLegacyCacheFile(context, url)
        if (legacyFile.exists() && legacyFile.length() > 128L) {
            return runCatching {
                val bytes = legacyFile.readBytes()
                runCatching { persistentFile.writeBytes(bytes); legacyFile.delete() }
                if (memCache.size < 320) memCache.put(url, bytes)
                bytes
            }.getOrNull()
        }
        return null
    }

    fun hasCoverSaved(context: Context, url: String): Boolean {
        if (url.isBlank()) return false
        if (bitmapRamCache.get(url) != null || memCache.containsKey(url)) return true
        val f = getPersistentDiskFile(context, url)
        return f.exists() && f.length() > 128L
    }

    fun fetchAndCacheBitmap(context: Context, url: String, targetSizePx: Int = 320): Bitmap? {
        getInstantBitmap(context, url)?.let { return it }
        val bytes = fetchAndCacheBytes(context, url, targetSizePx) ?: return null
        return runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { bitmapRamCache.put(url, it) }
        }.getOrNull()
    }

    fun fetchAndCacheBytes(context: Context, url: String, targetSizePx: Int = 320): ByteArray? {
        if (!url.startsWith("http")) return null
        getCachedBytes(context, url)?.let { return it }
        ensureDiskTrimmedAsync(context.applicationContext)

        return try {
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 MajsterRadio/2.9").build()
            val rawBytes = artHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()
            } ?: return null
            if (rawBytes.size < 128) return null
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null

            val outBmp = Bitmap.createBitmap(targetSizePx, targetSizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(outBmp)
            canvas.drawColor(Color.parseColor("#0F1520"))

            val aspect = decoded.width.toFloat() / decoded.height.coerceAtLeast(1).toFloat()
            val scale = if (aspect in 0.82f..1.22f) {
                max(targetSizePx.toFloat() / decoded.width.coerceAtLeast(1), targetSizePx.toFloat() / decoded.height.coerceAtLeast(1))
            } else {
                canvas.drawColor(Color.parseColor("#F4F6F9"))
                minOf(targetSizePx.toFloat() / decoded.width.coerceAtLeast(1), targetSizePx.toFloat() / decoded.height.coerceAtLeast(1))
            }

            val dw = decoded.width * scale
            val dh = decoded.height * scale
            val left = (targetSizePx - dw) * 0.5f
            val top = (targetSizePx - dh) * 0.5f
            canvas.drawBitmap(decoded, null, RectF(left, top, left + dw, top + dh), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            decoded.recycle()

            val bos = ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
            outBmp.compress(fmt, 85, bos)

            val compressed = bos.toByteArray()
            if (compressed.isNotEmpty()) {
                bitmapRamCache.put(url, outBmp)
                if (memCache.size < 320) memCache.put(url, compressed)
                runCatching { getPersistentDiskFile(context, url).writeBytes(compressed) }
                mainHandler.post { onArtworkCached?.invoke(url) }
                compressed
            } else {
                outBmp.recycle()
                null
            }
        } catch (_: Throwable) { null }
    }

    fun prefetchUrlsInBackground(context: Context, urls: Collection<String>) {
        prefetchUrlsInBackground(context, urls, 320)
    }

    fun prefetchUrlsInBackground(context: Context, urls: Collection<String>, targetSizePx: Int) {
        val app = context.applicationContext
        val safeSize = targetSizePx.coerceIn(160, 512)
        val pending = urls.asSequence()
            .map { it.trim() }
            .filter { it.startsWith("http") }
            .distinct()
            .filter { !hasCoverSaved(app, it) }
            .take(50)
            .toList()
        if (pending.isEmpty()) return

        for (u in pending) {
            if (!inFlightUrls.add(u)) continue
            prefetchScope.launch {
                try {
                    prefetchSemaphore.withPermit { fetchAndCacheBitmap(app, u, safeSize) }
                } finally {
                    inFlightUrls.remove(u)
                }
            }
        }
    }

    private fun ensureDiskTrimmedAsync(app: Context) {
        if (diskTrimChecked) return
        diskTrimChecked = true
        prefetchScope.launch {
            runCatching {
                val dir = File(app.filesDir, "majster_covers_v2")
                if (!dir.exists()) return@launch
                val files = dir.listFiles() ?: return@launch
                var total = files.sumOf { it.length() }
                if (total <= MAX_DISK_BYTES) return@launch
                for (f in files.sortedBy { it.lastModified() }) {
                    val len = f.length()
                    if (f.delete()) total -= len
                    if (total <= (MAX_DISK_BYTES * 0.75).toLong()) break
                }
            }
        }
    }

    private fun getPersistentDiskFile(context: Context, url: String): File {
        val dir = File(context.filesDir, "majster_covers_v2").apply { if (!exists()) mkdirs() }
        val md5 = MessageDigest.getInstance("MD5").digest(url.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return File(dir, "$md5.webp")
    }

    private fun getLegacyCacheFile(context: Context, url: String): File {
        val dir = File(context.cacheDir, "majster_art_v1")
        val md5 = MessageDigest.getInstance("MD5").digest(url.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return File(dir, "$md5.webp")
    }
}

object OnlineCatalogRepository {
    private const val PREF_CACHE = "majster_online_catalog_cache_v5"
    private const val CACHE_TTL_MS = 12L * 60L * 60L * 1000L

    private val radioMemCache = ConcurrentHashMap<String, List<OnlineRadioHit>>()
    private val podcastMemCache = ConcurrentHashMap<String, List<PodcastPreset>>()
    private val podcastRegistry = ConcurrentHashMap<String, PodcastPreset>()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val radioCategories = listOf(
        CatalogCategorySpec("r_top_pl", "Top 100 Polska", "Najpopularniejsze polskie stacje na żywo", "TOP_PL"),
        CatalogCategorySpec("r_rock", "Rock i Alternatywa", "Polski i światowy rock, gitara, alternatywa", "rock"),
        CatalogCategorySpec("r_80s90s", "Lata 80 / 90 / Złote Hity", "Klasyki, oldies, przeboje sprzed lat", "80s"),
        CatalogCategorySpec("r_pop_dance", "Pop, Dance i Klubowe", "Hity na czasie, dance, house, klubowe", "dance"),
        CatalogCategorySpec("r_news", "Informacje i Publicystyka", "Wiadomości, rozmowy, publicystyka", "news"),
        CatalogCategorySpec("r_chill_jazz", "Chillout, Jazz i Klasyka", "Muzyka filmowa, smooth jazz, relaks", "jazz"),
        CatalogCategorySpec("r_regional", "Stacje Regionalne i Miejskie", "Rozgłośnie lokalne i akademickie z całej Polski", "REGIONAL")
    )

    val podcastCategories = listOf(
        CatalogCategorySpec("p_top_pl", "Top Polska — Ranking", "Najpopularniejsze polskie podcasty", "TOP_PL"),
        CatalogCategorySpec("p_talks", "Wywiady i Długie Rozmowy", "Polskie rozmowy z gośćmi i społeczeństwo", "wywiady|rozmowy"),
        CatalogCategorySpec("p_geopolitics", "Świat, Geopolityka i Polityka", "Raporty ze świata i polityka międzynarodowa", "geopolityka|raport o stanie|polityka"),
        CatalogCategorySpec("p_science_tech", "Nauka, Kosmos i Technologia", "Polska nauka, astrofizyka i nowe technologie", "nauka|kosmos|technologia"),
        CatalogCategorySpec("p_history", "Historia i Wojenne Historie", "Historia Polski i świata, II wojna światowa", "historia|wojna"),
        CatalogCategorySpec("p_crime", "Kryminalne", "Polskie zagadki i sprawy kryminalne", "kryminalne|kryminatorium|zbrodnie"),
        CatalogCategorySpec("p_business", "Biznes, Finanse i Gospodarka", "Ekonomia, inwestowanie, polskie firmy", "biznes|finanse|gospodarka"),
        CatalogCategorySpec("p_moto_sport", "Motoryzacja, Sport i Podróże", "Samochody, piłka nożna, wyprawy", "motoryzacja|sport|podróże")
    )

    private val accentPalette = listOf(
        Triple("#1E293B", "#0F172A", "#00DCEB"),
        Triple("#2C1029", "#130712", "#FF4081"),
        Triple("#331A08", "#140903", "#FF9100"),
        Triple("#0A223D", "#050F1C", "#40C4FF"),
        Triple("#122B1D", "#07140D", "#69F0AE"),
        Triple("#261433", "#100817", "#EA80FC"),
        Triple("#331018", "#140609", "#FF5252"),
        Triple("#2B2208", "#141003", "#FFD740")
    )

    private val foreignPodcastBlocklist = listOf(
        "joe rogan", "huberman", "lex fridman", "ted talks", "new york times", "the daily", "bbc", "npr",
        "wsj", "wall street journal", "economist", "guardian", "cnn", "fox news", "wondery", "iheart",
        "crime junkie", "morbid", "diary of a ceo", "mel robbins", "jay shetty", "call her daddy",
        "tucker carlson", "ben shapiro", "jordan peterson", "shawn ryan", "candace owens", "freakonomics",
        "stuff you should know", "this american life", "all ears english", "6 minute english", "duolingo",
        "serial podcast", "dateline", "rotten mango", "smosh", "distractible", "waveform", "vergecast"
    )

    private val polishMarkers = listOf(
        "polsk", "rozmow", "wywiad", "swiat", "raport", "histori", "wojen", "nauk", "kosmos", "kryminal",
        "zbrodni", "spraw", "sledztw", "biznes", "finans", "gospodar", "ekonomi", "prawdziw", "tajemnic",
        "psycholog", "zdrowi", "sport", "pilk", "motoryzacj", "podroz", "kultur", "ksiazk", "wieczor",
        "porann", "tygodni", "dziennik", "radio", "tok fm", "rmf", "zet", "onet", "wp", "interia", "tvn",
        "polsat", "oko press", "kultura liberalna", "klub jagiellonski", "nowy lad", "dwie lewe",
        "kryminatorium", "astrofaza", "imponderabilia", "didaskalia", "podcastex", "zgrzyt", "zurnalista",
        "gorczyk", "rosiak", "okraszewski", "glowacka", "rozek", "paciorek", "kotarski", "podsiadlo",
        "wyzga", "myszka", "szewko", "bartosiak", "zychowicz", "dudek", "lewicki", "stankiewicz", "ciekaw",
        "majcher", "cyprian"
    )

    fun isPolishPodcast(title: String, artist: String, feedUrl: String = ""): Boolean {
        val rawCombined = "$title $artist".lowercase(Locale.forLanguageTag("pl-PL"))
        for (ch in rawCombined) {
            if (ch in '\u0400'..'\u04FF' || ch in '\u4E00'..'\u9FFF' || ch in '\u0600'..'\u06FF') return false
        }
        val norm = normalizePl(rawCombined)
        if (foreignPodcastBlocklist.any { norm.contains(it) }) return false

        val hasPlDiacritics = rawCombined.any { it in "ąćęłńóśźż" }
        val englishSignals = listOf(" the ", " with ", " and ", " of the ", " how to ", " hosted by ", " daily news", " episode ")
        if (!hasPlDiacritics && englishSignals.any { " $norm ".contains(it) }) return false
        if (hasPlDiacritics) return true

        val feedLow = feedUrl.lowercase(Locale.ROOT)
        if (feedLow.contains(".pl/") || feedLow.contains(".pl?") || feedLow.contains("polskie") || feedLow.contains("patronite") || feedLow.contains("spreaker")) return true
        if (polishMarkers.any { norm.contains(it) }) return true

        val words = norm.split(" ").filter { it.length >= 4 }
        return words.any {
            it.endsWith("ski") || it.endsWith("ska") || it.endsWith("cki") || it.endsWith("cka") ||
                it.endsWith("wicz") || it.endsWith("czyk") || it.endsWith("czak") || it.endsWith("niak") ||
                it.endsWith("owski") || it.endsWith("owska") || it.endsWith("ewski") || it.endsWith("ewska")
        }
    }

    fun warmUpInBackground(context: Context) {
        val app = context.applicationContext
        Catalog.podcasts.forEach { registerPodcast(it) }
        val favPods = FavoritesAndRecentsStore.getFavoritePodcastsList(app)
        favPods.forEach { registerPodcast(it) }

        bgScope.launch {
            val favRadios = FavoritesAndRecentsStore.getFavoriteRadios(app)
            OnlineArtworkCache.prefetchUrlsInBackground(app, favRadios.map { it.artworkUrl } + favPods.map { it.artworkUrl })
            runCatching {
                val topRadios = getRadiosForCategory(app, "r_top_pl")
                OnlineArtworkCache.prefetchUrlsInBackground(app, topRadios.take(30).map { it.artworkUrl })
            }
            runCatching {
                val topPods = getPodcastsForCategory(app, "p_top_pl")
                OnlineArtworkCache.prefetchUrlsInBackground(app, topPods.take(30).map { it.artworkUrl })
            }
            favPods.take(3).forEach { fav -> runCatching { RadioCommander.fetchPodcastEpisodesList(fav, maxCount = 20) } }
        }
    }

    fun registerPodcast(preset: PodcastPreset) {
        podcastRegistry.put(preset.name.lowercase(Locale.ROOT), preset)
    }

    fun findPodcastByName(context: Context, name: String): PodcastPreset? {
        Catalog.podcasts.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it }
        podcastRegistry.get(name.lowercase(Locale.ROOT))?.let { return it }
        FavoritesAndRecentsStore.getFavoritePodcastsList(context)
            .firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?.let { registerPodcast(it); return it }
        return null
    }

    fun getAllKnownRadiosMerged(context: Context): List<OnlineRadioHit> {
        val out = LinkedHashMap<String, OnlineRadioHit>()
        Catalog.radios.forEach { r ->
            out.put(normalizePl(r.name), OnlineRadioHit(r.name, r.streamUrl, r.subtitle, r.artworkUrl, r.resolvedVariants()))
        }
        FavoritesAndRecentsStore.getFavoriteRadios(context).forEach { fav ->
            val key = normalizePl(fav.name)
            if (fav.streamUrl.startsWith("http") && !out.containsKey(key)) {
                out.put(key, OnlineRadioHit(fav.name, fav.streamUrl, fav.subtitle, fav.artworkUrl))
            }
        }
        val cachedTop = radioMemCache.get("r_top_pl") ?: loadRadioListFromPrefs(context, "r_top_pl")
        cachedTop.forEach { hit ->
            val key = normalizePl(hit.name)
            if (!out.containsKey(key)) out.put(key, hit)
        }
        return out.values.toList()
    }

    fun getAllKnownPodcastsMerged(context: Context): List<PodcastPreset> {
        val out = LinkedHashMap<String, PodcastPreset>()
        Catalog.podcasts.forEach { p -> registerPodcast(p); out.put(normalizePl(p.name), p) }
        FavoritesAndRecentsStore.getFavoritePodcastsList(context).forEach { p ->
            registerPodcast(p)
            val key = normalizePl(p.name)
            if (!out.containsKey(key)) out.put(key, p)
        }
        podcastRegistry.values.forEach { p ->
            val key = normalizePl(p.name)
            if (!out.containsKey(key)) out.put(key, p)
        }
        val cachedTop = podcastMemCache.get("p_top_pl") ?: loadPodcastListFromPrefs(context, "p_top_pl")
        cachedTop.forEach { p ->
            registerPodcast(p)
            val key = normalizePl(p.name)
            if (!out.containsKey(key)) out.put(key, p)
        }
        return out.values.toList()
    }

    suspend fun getRadiosForCategory(context: Context, categoryId: String): List<OnlineRadioHit> {
        radioMemCache.get(categoryId)?.takeIf { it.isNotEmpty() }?.let { cached ->
            OnlineArtworkCache.prefetchUrlsInBackground(context, cached.take(36).map { it.artworkUrl })
            return cached
        }
        val prefs = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
        val savedAt = prefs.getLong("ts_$categoryId", 0L)
        val cachedDisk = loadRadioListFromPrefs(context, categoryId)
        if (cachedDisk.isNotEmpty() && System.currentTimeMillis() - savedAt < CACHE_TTL_MS) {
            radioMemCache.put(categoryId, cachedDisk)
            OnlineArtworkCache.prefetchUrlsInBackground(context, cachedDisk.take(36).map { it.artworkUrl })
            return cachedDisk
        }
        val fetched = withContext(Dispatchers.IO) { fetchRadioCategoryFromNetwork(categoryId) }
        if (fetched.isNotEmpty()) {
            val merged = if (categoryId == "r_top_pl") {
                val base = Catalog.radios.map { OnlineRadioHit(it.name, it.streamUrl, it.subtitle, it.artworkUrl, it.resolvedVariants()) }
                val seen = base.map { normalizePl(it.name) }.toMutableSet()
                base + fetched.filter { seen.add(normalizePl(it.name)) }
            } else fetched
            radioMemCache.put(categoryId, merged)
            saveRadioListToPrefs(context, categoryId, merged)
            OnlineArtworkCache.prefetchUrlsInBackground(context, merged.take(36).map { it.artworkUrl })
            return merged
        }
        return cachedDisk.ifEmpty {
            Catalog.radios.map { OnlineRadioHit(it.name, it.streamUrl, it.subtitle, it.artworkUrl, it.resolvedVariants()) }
        }
    }

    suspend fun getPodcastsForCategory(context: Context, categoryId: String): List<PodcastPreset> {
        podcastMemCache.get(categoryId)?.takeIf { it.size >= 4 }?.let { cached ->
            OnlineArtworkCache.prefetchUrlsInBackground(context, cached.take(36).map { it.artworkUrl })
            return cached
        }
        val prefs = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
        val savedAt = prefs.getLong("ts_$categoryId", 0L)
        val cachedDisk = loadPodcastListFromPrefs(context, categoryId)
        if (cachedDisk.size >= 4 && System.currentTimeMillis() - savedAt < CACHE_TTL_MS) {
            cachedDisk.forEach { registerPodcast(it) }
            podcastMemCache.put(categoryId, cachedDisk)
            OnlineArtworkCache.prefetchUrlsInBackground(context, cachedDisk.take(36).map { it.artworkUrl })
            return cachedDisk
        }

        val spec = podcastCategories.firstOrNull { it.id == categoryId }
        val fetched = withContext(Dispatchers.IO) {
            if (categoryId == "p_top_pl" || spec == null) {
                fetchAppleTopPolishPodcasts(limit = 90)
            } else {
                val out = LinkedHashMap<String, PodcastPreset>()
                Catalog.podcasts.filter { it.categoryTag == categoryId }.forEach { p ->
                    registerPodcast(p)
                    out.put(normalizePl(p.name), p)
                }
                val terms = spec.queryOrTag.split("|").map { it.trim() }.filter { it.isNotBlank() }
                for (term in terms) {
                    val found = searchItunesPodcastsOnline(term, limit = 45, strictPolishOnly = true)
                    for (p in found) {
                        val key = normalizePl(p.name)
                        if (!out.containsKey(key)) out.put(key, p)
                    }
                    if (out.size >= 55) break
                }
                out.values.toList()
            }
        }

        if (fetched.isNotEmpty()) {
            fetched.forEach { registerPodcast(it) }
            podcastMemCache.put(categoryId, fetched)
            savePodcastListToPrefs(context, categoryId, fetched)
            OnlineArtworkCache.prefetchUrlsInBackground(context, fetched.take(36).map { it.artworkUrl })
            return fetched
        }
        return cachedDisk.ifEmpty {
            Catalog.podcasts.filter { it.categoryTag == categoryId }.ifEmpty { Catalog.podcasts }
        }
    }

    fun searchPolishPodcasts(query: String, limit: Int = 25): List<PodcastPreset> =
        searchItunesPodcastsOnline(query, limit = limit, strictPolishOnly = true)

    fun searchRadiosOnline(query: String, limit: Int = 20): List<RadioPreset> =
        RadioCommander.searchRadioBrowserStations(query, limit).map { hit ->
            RadioPreset(
                name = hit.name,
                code = hit.name.take(4).uppercase(Locale.ROOT),
                subtitle = hit.subtitle,
                directUrls = hit.variants.map { it.url }.ifEmpty { listOf(hit.streamUrl) },
                artworkUrl = hit.artworkUrl,
                streamVariants = hit.variants
            )
        }

    fun searchItunesPodcastsOnline(query: String, limit: Int = 40, strictPolishOnly: Boolean = true): List<PodcastPreset> {
        if (query.isBlank()) return emptyList()
        val out = mutableListOf<PodcastPreset>()
        val seen = HashSet<String>()
        try {
            val reqLimit = (limit * 2).coerceIn(30, 160)
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&entity=podcast&limit=$reqLimit"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.9").build()
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return emptyList()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val title = o.optString("collectionName").trim()
                    val feed = o.optString("feedUrl").trim()
                    val artist = o.optString("artistName").trim()
                    val genre = o.optString("primaryGenreName").trim()
                    val idStr = o.optLong("collectionId", 0L).takeIf { it > 0L }?.toString().orEmpty()
                    val rawArt = o.optString("artworkUrl600").ifBlank { o.optString("artworkUrl100") }.trim()
                    val art600 = rawArt.replace("100x100bb", "600x600bb").replace("http://", "https://")

                    if (strictPolishOnly && !isPolishPodcast(title, artist, feed)) continue

                    val normTitle = normalizePl(title)
                    if (title.isNotBlank() && (feed.startsWith("http") || idStr.isNotBlank()) && seen.add(normTitle)) {
                        val preset = buildDynamicPodcastPreset(
                            name = title,
                            subtitle = buildString {
                                if (artist.isNotBlank() && !artist.equals(title, ignoreCase = true)) append(artist)
                                if (genre.isNotBlank() && !genre.equals("Podcasts", ignoreCase = true)) {
                                    if (isNotEmpty()) append(" • ")
                                    append(genre)
                                }
                            }.ifBlank { "Polski Podcast" },
                            rssUrl = feed,
                            artworkUrl = art600,
                            itunesId = idStr,
                            colorSeed = i
                        )
                        registerPodcast(preset)
                        out.add(preset)
                        if (out.size >= limit) break
                    }
                }
            }
        } catch (_: Exception) {}
        return out
    }

    fun lookupPodcastArtworkAndFeed(preset: PodcastPreset): Pair<String, String> {
        var foundFeed = preset.rssUrls.firstOrNull { it.startsWith("http") }.orEmpty()
        var foundArt = preset.artworkUrl
        try {
            val url = if (preset.itunesId.isNotBlank()) {
                "https://itunes.apple.com/lookup?id=${URLEncoder.encode(preset.itunesId, "UTF-8")}&country=PL&entity=podcast"
            } else {
                "https://itunes.apple.com/search?term=${URLEncoder.encode(preset.itunesQuery.ifBlank { preset.name }, "UTF-8")}&country=PL&media=podcast&limit=4"
            }
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.9").build()
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val f = o.optString("feedUrl").trim()
                            val a = o.optString("artworkUrl600").ifBlank { o.optString("artworkUrl100") }
                                .replace("100x100bb", "600x600bb").replace("http://", "https://").trim()
                            if (foundFeed.isBlank() && f.startsWith("http")) foundFeed = f
                            if (foundArt.isBlank() && a.startsWith("https://")) foundArt = a
                            if (foundFeed.isNotBlank() && foundArt.isNotBlank()) break
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return foundFeed to foundArt
    }

    fun lookupFeedUrlByItunesId(itunesId: String): String? {
        if (itunesId.isBlank()) return null
        return try {
            val url = "https://itunes.apple.com/lookup?id=${URLEncoder.encode(itunesId, "UTF-8")}&country=PL&entity=podcast"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.9").build()
            RadioCommander.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
                for (i in 0 until arr.length()) {
                    val feed = arr.getJSONObject(i).optString("feedUrl").trim()
                    if (feed.startsWith("http")) return feed
                }
                null
            }
        } catch (_: Exception) { null }
    }

    private fun fetchAppleTopPolishPodcasts(limit: Int = 90): List<PodcastPreset> {
        val out = mutableListOf<PodcastPreset>()
        val seen = HashSet<String>()
        val chartUrls = listOf(
            "https://rss.marketingtools.apple.com/api/v2/pl/podcasts/top/100/podcasts.json",
            "https://itunes.apple.com/pl/rss/toppodcasts/limit=100/json"
        )
        for (chartUrl in chartUrls) {
            try {
                val req = Request.Builder().url(chartUrl).header("User-Agent", "MajsterRadio/2.9").build()
                RadioCommander.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val root = JSONObject(resp.body?.string().orEmpty()).optJSONObject("feed") ?: return@use
                    val results = root.optJSONArray("results")
                    if (results != null) {
                        var rank = 1
                        for (i in 0 until results.length()) {
                            val o = results.getJSONObject(i)
                            val idStr = o.optString("id").trim()
                            val name = o.optString("name").trim()
                            val artist = o.optString("artistName").trim()
                            if (!isPolishPodcast(name, artist)) continue
                            val rawArt = o.optString("artworkUrl100").trim()
                                .replace("100x100bb", "600x600bb")
                                .replace("200x200bb", "600x600bb")
                                .replace("http://", "https://")
                            val norm = normalizePl(name)
                            if (name.isNotBlank() && idStr.isNotBlank() && seen.add(norm)) {
                                out.add(buildDynamicPodcastPreset(
                                    name = name,
                                    subtitle = if (artist.isNotBlank()) "Top PL #$rank • $artist" else "Top Polska #$rank",
                                    rssUrl = "", artworkUrl = rawArt, itunesId = idStr, colorSeed = i
                                ))
                                rank++
                            }
                        }
                    } else {
                        val entries = root.optJSONArray("entry")
                        if (entries != null) {
                            var rank = 1
                            for (i in 0 until entries.length()) {
                                val e = entries.getJSONObject(i)
                                val name = e.optJSONObject("im:name")?.optString("label").orEmpty().trim()
                                val artist = e.optJSONObject("im:artist")?.optString("label").orEmpty().trim()
                                val idStr = e.optJSONObject("id")?.optJSONObject("attributes")?.optString("im:id").orEmpty().trim()
                                if (!isPolishPodcast(name, artist)) continue
                                val imgs = e.optJSONArray("im:image")
                                val rawArt = if (imgs != null && imgs.length() > 0) imgs.getJSONObject(imgs.length() - 1).optString("label") else ""
                                val art = rawArt.replace("170x170bb", "600x600bb").replace("http://", "https://")
                                val norm = normalizePl(name)
                                if (name.isNotBlank() && idStr.isNotBlank() && seen.add(norm)) {
                                    out.add(buildDynamicPodcastPreset(
                                        name = name,
                                        subtitle = if (artist.isNotBlank()) "Top PL #$rank • $artist" else "Top Polska #$rank",
                                        rssUrl = "", artworkUrl = art, itunesId = idStr, colorSeed = i
                                    ))
                                    rank++
                                }
                            }
                        }
                    }
                }
                if (out.size >= 30) break
            } catch (_: Exception) {}
        }

        Catalog.podcasts.forEach { p -> registerPodcast(p); if (seen.add(normalizePl(p.name))) out.add(p) }
        if (out.size < 35) {
            searchItunesPodcastsOnline("rozmowy", limit = limit, strictPolishOnly = true).forEach { p ->
                if (seen.add(normalizePl(p.name))) out.add(p)
            }
        }
        return out.take(limit)
    }

    private fun fetchRadioCategoryFromNetwork(categoryId: String): List<OnlineRadioHit> {
        val mirrors = listOf("de1.api.radio-browser.info", "fi1.api.radio-browser.info", "at1.api.radio-browser.info")
        val path = when (categoryId) {
            "r_top_pl" -> "/json/stations/search?countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=140"
            "r_rock" -> "/json/stations/search?countrycode=PL&tag=rock&hidebroken=true&order=clickcount&reverse=true&limit=100"
            "r_80s90s" -> "/json/stations/search?countrycode=PL&tag=80s&hidebroken=true&order=clickcount&reverse=true&limit=100"
            "r_pop_dance" -> "/json/stations/search?countrycode=PL&tag=dance&hidebroken=true&order=clickcount&reverse=true&limit=100"
            "r_news" -> "/json/stations/search?countrycode=PL&tag=news&hidebroken=true&order=clickcount&reverse=true&limit=90"
            "r_chill_jazz" -> "/json/stations/search?countrycode=PL&tag=jazz&hidebroken=true&order=clickcount&reverse=true&limit=90"
            "r_regional" -> "/json/stations/search?countrycode=PL&hidebroken=true&order=votes&reverse=true&limit=120"
            else -> "/json/stations/search?countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=100"
        }
        for (host in mirrors) {
            try {
                val req = Request.Builder().url("https://$host$path").header("User-Agent", "MajsterRadio/2.9").build()
                RadioCommander.httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val parsed = parseRadioBrowserArray(resp.body?.string().orEmpty())
                        if (parsed.isNotEmpty()) return parsed
                    }
                }
            } catch (_: Exception) {}
        }
        return emptyList()
    }

    private fun cleanStationGroupName(rawName: String): String {
        return rawName
            .replace(Regex("\\(\\s*\\d+\\s*k?b(it|ps).*?\\)", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\b(128|192|256|320|64|96)\\s*(kbps|kbit|kb)\\b", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .removePrefix("_")
            .trim()
    }

    fun parseRadioBrowserArray(jsonStr: String): List<OnlineRadioHit> {
        if (jsonStr.isBlank()) return emptyList()
        data class MutableHit(val displayName: String, var subtitle: String, var artworkUrl: String, val variants: MutableList<StreamVariant>)
        val grouped = LinkedHashMap<String, MutableHit>()

        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val stream = obj.optString("url_resolved").trim().ifBlank { obj.optString("url").trim() }
                val rawName = obj.optString("name").trim()
                if (!stream.startsWith("http") || rawName.length < 2) continue

                val cleanName = cleanStationGroupName(rawName).ifBlank { rawName }
                val groupKey = normalizePl(cleanName)
                if (groupKey.isBlank()) continue

                val rawBitrate = obj.optInt("bitrate", 0)
                val rawCodec = obj.optString("codec").trim().uppercase(Locale.ROOT)
                val codec = when {
                    rawCodec.contains("AAC") -> "AAC"
                    rawCodec.contains("OGG") || rawCodec.contains("OPUS") -> "OGG"
                    rawCodec.contains("FLAC") -> "FLAC"
                    else -> "MP3"
                }
                val kbps = if (rawBitrate in 24..1411) rawBitrate else 128
                val labelBase = "${kbps}k $codec"

                val state = obj.optString("state").trim()
                val tags = obj.optString("tags").split(",").map { it.trim() }.filter { it.length in 3..18 }.take(2).joinToString(" • ")
                val homepage = obj.optString("homepage").trim().removePrefix("https://").removePrefix("http://").removePrefix("www.").substringBefore("/")
                val favicon = obj.optString("favicon").trim()
                val subtitle = buildString {
                    if (homepage.isNotBlank() && homepage.contains(".")) append(homepage)
                    else if (tags.isNotBlank()) append(tags)
                    if (state.isNotBlank()) {
                        if (isNotEmpty()) append(", ")
                        append(state)
                    }
                    if (isEmpty()) append("Polska, PL")
                }

                val existing = grouped.get(groupKey)
                if (existing == null) {
                    grouped.put(groupKey, MutableHit(cleanName, subtitle, favicon, mutableListOf(StreamVariant(labelBase, stream, kbps, codec))))
                } else {
                    if (existing.artworkUrl.isBlank() && favicon.startsWith("http")) existing.artworkUrl = favicon
                    if (existing.variants.none { it.url == stream } && existing.variants.size < 5) {
                        val uniqueLabel = if (existing.variants.any { it.label == labelBase }) "$labelBase #${existing.variants.size + 1}" else labelBase
                        existing.variants.add(StreamVariant(uniqueLabel, stream, kbps, codec))
                    }
                }
            }
        } catch (_: Exception) {}

        return grouped.values.map { g ->
            val sortedVars = g.variants.sortedByDescending { it.bitrateKbps }
            OnlineRadioHit(g.displayName, sortedVars.first().url, g.subtitle, g.artworkUrl, sortedVars)
        }
    }

    fun buildDynamicPodcastPreset(
        name: String,
        subtitle: String,
        rssUrl: String,
        artworkUrl: String = "",
        itunesId: String = "",
        colorSeed: Int = name.hashCode()
    ): PodcastPreset {
        val words = name.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val top = words.getOrNull(0)?.uppercase(Locale.forLanguageTag("pl-PL"))?.take(10) ?: "PODCAST"
        val bot = if (words.size >= 2) words.drop(1).joinToString(" ").uppercase(Locale.forLanguageTag("pl-PL")).take(11) else "POLSKA"
        val palette = accentPalette.get((colorSeed and Int.MAX_VALUE) % accentPalette.size)
        return PodcastPreset(
            name = name, topLine = top, botLine = bot,
            badgeBgStart = palette.first, badgeBgEnd = palette.second, accentHex = palette.third,
            subtitle = subtitle, rssUrls = if (rssUrl.startsWith("http")) listOf(rssUrl) else emptyList(),
            itunesQuery = name, keywords = listOf(normalizePl(name)), artworkUrl = artworkUrl, itunesId = itunesId
        )
    }

    private fun saveRadioListToPrefs(context: Context, key: String, list: List<OnlineRadioHit>) {
        val arr = JSONArray()
        list.take(120).forEach { r ->
            val vArr = JSONArray()
            r.variants.take(5).forEach { v ->
                vArr.put(JSONObject().apply { put("l", v.label); put("u", v.url); put("b", v.bitrateKbps); put("c", v.codec) })
            }
            arr.put(JSONObject().apply { put("n", r.name); put("u", r.streamUrl); put("s", r.subtitle); put("a", r.artworkUrl); put("v", vArr) })
        }
        context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE).edit()
            .putString("data_$key", arr.toString()).putLong("ts_$key", System.currentTimeMillis()).apply()
    }

    private fun loadRadioListFromPrefs(context: Context, key: String): List<OnlineRadioHit> {
        val raw = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE).getString("data_$key", null) ?: return emptyList()
        val out = mutableListOf<OnlineRadioHit>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val n = o.optString("n")
                val u = o.optString("u")
                if (n.isNotBlank() && u.startsWith("http")) {
                    val vList = mutableListOf<StreamVariant>()
                    val vArr = o.optJSONArray("v")
                    if (vArr != null) {
                        for (j in 0 until vArr.length()) {
                            val vo = vArr.getJSONObject(j)
                            val vu = vo.optString("u")
                            if (vu.startsWith("http")) vList.add(StreamVariant(vo.optString("l", "128k MP3"), vu, vo.optInt("b", 128), vo.optString("c", "MP3")))
                        }
                    }
                    if (vList.isEmpty()) vList.add(StreamVariant("128k MP3", u, 128, "MP3"))
                    out.add(OnlineRadioHit(n, u, o.optString("s"), o.optString("a"), vList))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun savePodcastListToPrefs(context: Context, key: String, list: List<PodcastPreset>) {
        val arr = JSONArray()
        list.take(90).forEach { p ->
            arr.put(JSONObject().apply {
                put("n", p.name); put("s", p.subtitle); put("rss", p.rssUrls.firstOrNull().orEmpty())
                put("art", p.artworkUrl); put("id", p.itunesId)
            })
        }
        context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE).edit()
            .putString("data_$key", arr.toString()).putLong("ts_$key", System.currentTimeMillis()).apply()
    }

    private fun loadPodcastListFromPrefs(context: Context, key: String): List<PodcastPreset> {
        val raw = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE).getString("data_$key", null) ?: return emptyList()
        val out = mutableListOf<PodcastPreset>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val n = o.optString("n")
                if (n.isNotBlank()) out.add(buildDynamicPodcastPreset(n, o.optString("s"), o.optString("rss"), o.optString("art"), o.optString("id"), i))
            }
        } catch (_: Exception) {}
        return out
    }
}

object FavoritesAndRecentsStore {
    private const val PREF_NAME = "majster_auto_fav_recents"
    private const val KEY_FAV_RADIOS_V2 = "fav_radios_v2"
    private const val KEY_FAV_PODCASTS_V2 = "fav_podcasts_v2"
    private const val KEY_RECENT_RADIOS_V2 = "recent_radios_v2"

    private val defaultFavoriteRadioNames = listOf("Plus Warszawa", "Radio ZET", "Złote Przeboje", "Radio Eska", "Radio 357", "Radio Nowy Świat")
    private val defaultFavoritePodcastNames = listOf("Przemek Górczyk", "Astrofaza", "Dział Zagraniczny", "Didaskalia", "Radio Naukowe")

    fun getFavoriteRadios(context: Context): List<SavedRadioItem> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_FAV_RADIOS_V2, null)
        if (raw != null) {
            val parsed = parseRadioItems(raw)
            if (parsed.isNotEmpty()) return parsed
        }
        return defaultFavoriteRadioNames.mapNotNull { defName ->
            Catalog.radios.firstOrNull { it.name.equals(defName, ignoreCase = true) }?.let { r ->
                SavedRadioItem(r.name, r.subtitle, r.streamUrl, r.artworkUrl, true, System.currentTimeMillis())
            }
        }
    }

    fun isRadioFavorite(context: Context, radioName: String): Boolean =
        getFavoriteRadios(context).any { it.name.equals(radioName, ignoreCase = true) }

    fun isFavoriteRadio(context: Context, radioName: String): Boolean = isRadioFavorite(context, radioName)

    fun toggleFavoriteRadio(context: Context, name: String, subtitle: String = "", streamUrl: String = "", artworkUrl: String = ""): Boolean {
        val current = getFavoriteRadios(context).toMutableList()
        val idx = current.indexOfFirst { it.name.equals(name, ignoreCase = true) }
        val nowFav = if (idx >= 0) {
            current.removeAt(idx)
            false
        } else {
            val preset = Catalog.radios.firstOrNull { it.name.equals(name, ignoreCase = true) }
            current.add(0, SavedRadioItem(
                name = preset?.name ?: name,
                subtitle = subtitle.ifBlank { preset?.subtitle ?: "Polskie Radio Online" },
                streamUrl = streamUrl.ifBlank { preset?.streamUrl.orEmpty() },
                artworkUrl = artworkUrl.ifBlank { preset?.artworkUrl.orEmpty() },
                isCatalogPreset = preset != null,
                timestamp = System.currentTimeMillis()
            ))
            true
        }
        saveRadioItems(context, KEY_FAV_RADIOS_V2, current.take(60))
        return nowFav
    }

    fun toggleFavoriteRadio(context: Context, preset: RadioPreset): Boolean =
        toggleFavoriteRadio(context, preset.name, preset.subtitle, preset.streamUrl, preset.artworkUrl)

    fun getFavoritePodcastsList(context: Context): List<PodcastPreset> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_FAV_PODCASTS_V2, null)
        if (raw != null) {
            val out = mutableListOf<PodcastPreset>()
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val name = o.optString("name").trim()
                    if (name.isBlank()) continue
                    val catMatch = Catalog.podcasts.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    if (catMatch != null) out.add(catMatch)
                    else out.add(OnlineCatalogRepository.buildDynamicPodcastPreset(
                        name = name,
                        subtitle = o.optString("subtitle").ifBlank { "Ulubiony podcast" },
                        rssUrl = o.optString("rssUrl"),
                        artworkUrl = o.optString("artworkUrl"),
                        itunesId = o.optString("itunesId"),
                        colorSeed = i
                    ))
                }
            } catch (_: Exception) {}
            if (out.isNotEmpty()) return out
        }
        return defaultFavoritePodcastNames.mapNotNull { defName ->
            Catalog.podcasts.firstOrNull { it.name.equals(defName, ignoreCase = true) }
        }
    }

    fun getFavoritePodcasts(context: Context): List<PodcastPreset> = getFavoritePodcastsList(context)

    fun isPodcastFavorite(context: Context, podcastName: String): Boolean =
        getFavoritePodcastsList(context).any { it.name.equals(podcastName, ignoreCase = true) }

    fun isFavoritePodcast(context: Context, podcastName: String): Boolean = isPodcastFavorite(context, podcastName)

    fun toggleFavoritePodcast(context: Context, preset: PodcastPreset): Boolean {
        val current = getFavoritePodcastsList(context).toMutableList()
        val idx = current.indexOfFirst { it.name.equals(preset.name, ignoreCase = true) }
        val nowFav = if (idx >= 0) {
            current.removeAt(idx); false
        } else {
            current.add(0, preset); true
        }
        val arr = JSONArray()
        current.take(60).forEach { p ->
            arr.put(JSONObject().apply {
                put("name", p.name); put("subtitle", p.subtitle)
                put("rssUrl", p.rssUrls.firstOrNull().orEmpty())
                put("artworkUrl", p.artworkUrl); put("itunesId", p.itunesId)
            })
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putString(KEY_FAV_PODCASTS_V2, arr.toString()).apply()
        return nowFav
    }

    fun recordRecentRadio(context: Context, name: String, subtitle: String, streamUrl: String, artworkUrl: String = "", isCatalogPreset: Boolean = false) {
        if (name.isBlank()) return
        val current = getRecentRadiosRaw(context).toMutableList()
        current.removeAll { it.name.equals(name, ignoreCase = true) }
        current.add(0, SavedRadioItem(name, subtitle, streamUrl, artworkUrl, isCatalogPreset, System.currentTimeMillis()))
        saveRadioItems(context, KEY_RECENT_RADIOS_V2, current.take(30))
    }

    fun getRecentRadios(context: Context): List<SavedRadioItem> {
        val saved = getRecentRadiosRaw(context)
        if (saved.isNotEmpty()) return saved
        return Catalog.radios.take(6).mapIndexed { idx, r ->
            SavedRadioItem(r.name, r.subtitle, r.streamUrl, r.artworkUrl, true, System.currentTimeMillis() - idx * 60_000L)
        }
    }

    private fun getRecentRadiosRaw(context: Context): List<SavedRadioItem> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_RECENT_RADIOS_V2, null) ?: return emptyList()
        return parseRadioItems(raw)
    }

    private fun parseRadioItems(raw: String): List<SavedRadioItem> {
        val out = mutableListOf<SavedRadioItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("name").trim()
                if (name.isNotBlank()) {
                    out.add(SavedRadioItem(name, o.optString("subtitle"), o.optString("streamUrl"), o.optString("artworkUrl"), o.optBoolean("isCatalogPreset", false), o.optLong("timestamp", 0L)))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveRadioItems(context: Context, key: String, items: List<SavedRadioItem>) {
        val arr = JSONArray()
        items.forEach { r ->
            arr.put(JSONObject().apply {
                put("name", r.name); put("subtitle", r.subtitle); put("streamUrl", r.streamUrl)
                put("artworkUrl", r.artworkUrl); put("isCatalogPreset", r.isCatalogPreset); put("timestamp", r.timestamp)
            })
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }
}

object PodcastHistoryStore {
    private const val PREF_NAME = "k2049_podcast_history"
    private const val KEY_JSON = "saved_episodes_v2"

    fun save(context: Context, item: SavedProgress) {
        if (item.positionMs < 4000L) return
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val existing = getAll(context).toMutableList()
        existing.removeAll { it.audioUrl == item.audioUrl || it.episodeTitle == item.episodeTitle }
        existing.add(0, item)
        val arr = JSONArray()
        existing.take(40).forEach { s ->
            arr.put(JSONObject().apply {
                put("audioUrl", s.audioUrl); put("podcastName", s.podcastName); put("episodeTitle", s.episodeTitle)
                put("positionMs", s.positionMs); put("durationMs", s.durationMs); put("accentHex", s.accentHex)
                put("updatedAt", s.updatedAt); put("artworkUrl", s.artworkUrl)
            })
        }
        prefs.edit().putString(KEY_JSON, arr.toString()).apply()
    }

    fun getForUrl(context: Context, audioUrl: String): SavedProgress? =
        getAll(context).firstOrNull { it.audioUrl == audioUrl }

    fun getLatestForPodcast(context: Context, podcastName: String): SavedProgress? {
        val targetNorm = normalizePl(podcastName)
        if (targetNorm.isBlank()) return null
        return getAll(context).firstOrNull { saved ->
            val savedNorm = normalizePl(saved.podcastName)
            val notFinished = saved.durationMs <= 0L || saved.positionMs < (saved.durationMs - 45_000L)
            notFinished && saved.positionMs >= 8_000L &&
                (savedNorm == targetNorm || savedNorm.contains(targetNorm) || targetNorm.contains(savedNorm))
        }
    }

    fun getAll(context: Context): List<SavedProgress> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_JSON, null) ?: return emptyList()
        val out = mutableListOf<SavedProgress>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(SavedProgress(
                    audioUrl = o.optString("audioUrl"),
                    podcastName = o.optString("podcastName"),
                    episodeTitle = o.optString("episodeTitle"),
                    positionMs = o.optLong("positionMs", 0L),
                    durationMs = o.optLong("durationMs", 0L),
                    accentHex = o.optString("accentHex", "#FF8A00"),
                    updatedAt = o.optLong("updatedAt", 0L),
                    artworkUrl = o.optString("artworkUrl", "")
                ))
            }
        } catch (_: Exception) {}
        return out.sortedByDescending { it.updatedAt }
    }
}

object CarArtGenerator {
    private val cache = ConcurrentHashMap<String, ByteArray>()

    const val ICON_STAR = "ICON_STAR"
    const val ICON_RECENT = "ICON_RECENT"
    const val ICON_RADIO = "ICON_RADIO"
    const val ICON_PODCAST = "ICON_PODCAST"
    const val ICON_CATALOG = "ICON_CATALOG"
    const val ICON_TOP = "ICON_TOP"
    const val ICON_QUALITY = "ICON_QUALITY"

    fun getTabIconPngBytes(iconType: String): ByteArray {
        val cacheKey = "TAB_ICON_V5_$iconType"
        cache.get(cacheKey)?.let { return it }
        val size = 144
        val f = size.toFloat()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = f * 0.072f
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        when (iconType) {
            ICON_STAR -> {
                val path = Path()
                val cx = f * 0.5f; val cy = f * 0.52f; val outerR = f * 0.36f; val innerR = f * 0.155f
                for (i in 0 until 10) {
                    val angle = Math.toRadians(-90.0 + i * 36.0)
                    val r = if (i % 2 == 0) outerR else innerR
                    val x = (cx + cos(angle) * r).toFloat()
                    val y = (cy + sin(angle) * r).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close(); c.drawPath(path, stroke)
            }
            ICON_RECENT -> {
                val cx = f * 0.5f; val cy = f * 0.52f; val r = f * 0.33f
                c.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -55f, 305f, false, stroke)
                val ax = (cx + cos(Math.toRadians(-110.0)) * r).toFloat()
                val ay = (cy + sin(Math.toRadians(-110.0)) * r).toFloat()
                c.drawLine(ax, ay, ax - f * 0.02f, ay - f * 0.13f, stroke)
                c.drawLine(ax, ay, ax + f * 0.13f, ay - f * 0.01f, stroke)
                c.drawLine(cx, cy, cx, cy - r * 0.52f, stroke)
                c.drawLine(cx, cy, cx + r * 0.42f, cy + r * 0.22f, stroke)
            }
            ICON_RADIO -> {
                c.drawRoundRect(RectF(f * 0.17f, f * 0.38f, f * 0.83f, f * 0.80f), f * 0.08f, f * 0.08f, stroke)
                c.drawLine(f * 0.28f, f * 0.38f, f * 0.68f, f * 0.18f, stroke)
                c.drawCircle(f * 0.70f, f * 0.17f, f * 0.038f, fill)
                c.drawCircle(f * 0.65f, f * 0.59f, f * 0.09f, stroke)
                c.drawLine(f * 0.28f, f * 0.52f, f * 0.45f, f * 0.52f, stroke)
                c.drawLine(f * 0.28f, f * 0.66f, f * 0.45f, f * 0.66f, stroke)
            }
            ICON_PODCAST -> {
                c.drawRoundRect(RectF(f * 0.39f, f * 0.18f, f * 0.61f, f * 0.54f), f * 0.11f, f * 0.11f, stroke)
                c.drawArc(RectF(f * 0.29f, f * 0.28f, f * 0.71f, f * 0.64f), 0f, 180f, false, stroke)
                c.drawLine(f * 0.5f, f * 0.64f, f * 0.5f, f * 0.80f, stroke)
                c.drawLine(f * 0.36f, f * 0.80f, f * 0.64f, f * 0.80f, stroke)
            }
            ICON_TOP, ICON_QUALITY -> {
                c.drawLine(f * 0.24f, f * 0.78f, f * 0.24f, f * 0.54f, stroke)
                c.drawLine(f * 0.42f, f * 0.78f, f * 0.42f, f * 0.38f, stroke)
                c.drawLine(f * 0.60f, f * 0.78f, f * 0.60f, f * 0.24f, stroke)
                c.drawLine(f * 0.78f, f * 0.78f, f * 0.78f, f * 0.46f, stroke)
            }
            else -> {
                val gap = f * 0.06f; val m = f * 0.20f; val half = f * 0.5f; val r = f * 0.06f
                c.drawRoundRect(RectF(m, m, half - gap, half - gap), r, r, stroke)
                c.drawRoundRect(RectF(half + gap, m, f - m, half - gap), r, r, stroke)
                c.drawRoundRect(RectF(m, half + gap, half - gap, f - m), r, r, stroke)
                c.drawRoundRect(RectF(half + gap, half + gap, f - m, f - m), r, r, stroke)
            }
        }
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        bmp.recycle()
        return bos.toByteArray().also { cache.put(cacheKey, it) }
    }

    fun getRadioLogoBytes(preset: RadioPreset): ByteArray =
        getPngBytes("BRAND_R_V4_${preset.name}", preset.code, "FM", preset.badgeBgHex, preset.badgeFgHex, preset.subtitleHex)

    fun getPodcastLogoBytes(preset: PodcastPreset): ByteArray =
        getPngBytes("BRAND_P_V4_${preset.name}", preset.topLine, preset.botLine, preset.badgeBgStart, preset.badgeBgEnd, preset.accentHex)

    fun getOnlineStationFallbackBytes(name: String): ByteArray {
        val norm = normalizePl(name)
        Catalog.radios.firstOrNull { normalizePl(it.name) == norm || it.keywords.any { k -> norm == k } }?.let { return getRadioLogoBytes(it) }
        val clean = name.removePrefix("Radio ").removePrefix("Polskie Radio ").trim()
        val words = clean.split(Regex("\\s+")).filter { it.isNotBlank() }
        val top = words.firstOrNull()?.uppercase(Locale.forLanguageTag("pl-PL"))?.take(7) ?: "RADIO"
        val bot = words.getOrNull(1)?.uppercase(Locale.forLanguageTag("pl-PL"))?.take(9) ?: "POLSKA"
        val accents = listOf("#00DCEB", "#FF6D00", "#FF4081", "#69F0AE", "#FFD740", "#EA80FC")
        val acc = accents.get((name.hashCode() and Int.MAX_VALUE) % accents.size)
        return getPngBytes("ONLINE_R_V4_$name", top, bot, "#1E293B", "#0F172A", acc)
    }

    fun getPngBytes(key: String, top: String, bot: String, bg1Hex: String, bg2Hex: String, accentHex: String): ByteArray {
        cache.get(key)?.let { return it }
        val size = 240
        val w = size.toFloat(); val h = size.toFloat()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val fullRect = RectF(0f, 0f, w, h)
        val radius = w * 0.14f
        val normKey = key.lowercase(Locale.ROOT)
        val normTop = top.lowercase(Locale.ROOT)

        when {
            normKey.contains("plus") || normTop.contains("plus") -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#F8F1EC"), Color.parseColor("#EDE2DA"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)
                textPaint.color = Color.parseColor("#C61A1A"); textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC)
                textPaint.textAlign = Paint.Align.LEFT; textPaint.textSize = h * 0.22f; c.drawText("Plus", w * 0.11f, h * 0.49f, textPaint)
                subPaint.color = Color.parseColor("#D32F2F"); subPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                subPaint.textAlign = Paint.Align.LEFT; subPaint.textSize = h * 0.085f; c.drawText("radio", w * 0.21f, h * 0.58f, subPaint)
                textPaint.textSize = h * 0.155f; c.drawText("96,5", w * 0.51f, h * 0.50f, textPaint)
            }
            normKey.contains("radio zet") || normTop == "zet" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#FAF5F5"), Color.parseColor("#EFE6E6"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)
                subPaint.color = Color.parseColor("#E30613"); subPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                subPaint.textSize = h * 0.105f; c.drawText("radio", w * 0.67f, h * 0.35f, subPaint)
                textPaint.color = Color.parseColor("#E30613"); textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC)
                textPaint.textSize = h * 0.36f; c.drawText("ZET", w * 0.49f, h * 0.66f, textPaint)
            }
            normKey.contains("złote") || normKey.contains("zlote") -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#7B1FA2"), Color.parseColor("#4A0072"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)
                textPaint.color = Color.WHITE; textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.15f; c.drawText("ZŁOTE", w * 0.5f, h * 0.46f, textPaint)
                c.drawText("PRZEBOJE", w * 0.5f, h * 0.64f, textPaint)
            }
            normKey.contains("eska") || normTop == "eska" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.WHITE, Color.parseColor("#E8EEF5"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)
                textPaint.color = Color.parseColor("#0066CC"); textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.30f; c.drawText("eska", w * 0.5f, h * 0.58f, textPaint)
            }
            normKey.contains("vox") || normTop == "vox" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#0078FF"), Color.parseColor("#0033A8"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)
                textPaint.color = Color.WHITE; textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.32f; c.drawText("VOX", w * 0.5f, h * 0.60f, textPaint)
            }
            normKey.contains("melo") || normTop == "melo" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#DCFF00"), Color.parseColor("#AEEA00"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)
                textPaint.color = Color.parseColor("#3527B0"); textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.29f; c.drawText("melo.", w * 0.5f, h * 0.58f, textPaint)
            }
            normKey.contains("357") || normTop == "357" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#FF6B00"), Color.parseColor("#D84315"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)
                textPaint.color = Color.WHITE; textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = h * 0.36f; c.drawText("357", w * 0.5f, h * 0.62f, textPaint)
            }
            normKey.contains("nowy świat") || normKey.contains("nowy swiat") || normTop == "rnś" -> {
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#0F172A"), Color.parseColor("#1E293B"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)
                shapePaint.style = Paint.Style.FILL; shapePaint.color = Color.parseColor("#E11D48")
                c.drawCircle(w * 0.5f, h * 0.5f, w * 0.30f, shapePaint)
                textPaint.color = Color.WHITE; textPaint.textSize = h * 0.20f; c.drawText("RNŚ", w * 0.5f, h * 0.57f, textPaint)
            }
            normKey.startsWith("brand_p_") || normKey.startsWith("p_") || normKey.startsWith("hist_") -> {
                val c1 = runCatching { Color.parseColor(bg1Hex) }.getOrDefault(Color.parseColor("#1E293B"))
                val c2 = runCatching { Color.parseColor(bg2Hex) }.getOrDefault(Color.parseColor("#0F172A"))
                val acc = runCatching { Color.parseColor(accentHex) }.getOrDefault(Color.parseColor("#FF8A00"))
                bgPaint.shader = LinearGradient(0f, 0f, w, h, c1, c2, Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)
                shapePaint.shader = RadialGradient(w * 0.80f, h * 0.20f, w * 0.58f, Color.argb(95, Color.red(acc), Color.green(acc), Color.blue(acc)), Color.TRANSPARENT, Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, shapePaint); shapePaint.shader = null
                textPaint.textAlign = Paint.Align.LEFT; textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = if (top.length <= 5) h * 0.21f else h * 0.155f
                c.drawText(top.take(10), w * 0.12f, h * 0.52f, textPaint)
                textPaint.color = acc; textPaint.textSize = if (bot.length <= 6) h * 0.175f else h * 0.135f
                c.drawText(bot.take(11), w * 0.12f, h * 0.74f, textPaint)
            }
            else -> {
                val acc = runCatching { Color.parseColor(accentHex) }.getOrDefault(Color.parseColor("#00DCEB"))
                bgPaint.shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#1E293B"), Color.parseColor("#0F172A"), Shader.TileMode.CLAMP)
                c.drawRoundRect(fullRect, radius, radius, bgPaint)
                shapePaint.style = Paint.Style.STROKE; shapePaint.strokeWidth = h * 0.03f; shapePaint.color = acc
                c.drawRoundRect(RectF(w * 0.06f, h * 0.06f, w * 0.94f, h * 0.94f), radius * 0.8f, radius * 0.8f, shapePaint)
                textPaint.color = Color.WHITE; textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                textPaint.textSize = if (top.length <= 4) h * 0.27f else h * 0.185f; c.drawText(top.take(8), w * 0.5f, h * 0.54f, textPaint)
                subPaint.color = acc; subPaint.typeface = Typeface.DEFAULT_BOLD; subPaint.textSize = h * 0.105f
                c.drawText(bot.ifBlank { "RADIO LIVE" }.take(12), w * 0.5f, h * 0.76f, subPaint)
            }
        }
        val bos = ByteArrayOutputStream()
        @Suppress("DEPRECATION")
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        bmp.compress(format, 82, bos)
        bmp.recycle()
        return bos.toByteArray().also { cache.put(key, it) }
    }
}

@OptIn(UnstableApi::class)
class MajsterAutoForwardingPlayer(
    exoPlayer: ExoPlayer,
    private val appContext: Context,
    private val sessionProvider: () -> MediaLibraryService.MediaLibrarySession?
) : ForwardingPlayer(exoPlayer) {

    @Volatile var lastHeadsetTriggerElapsedMs: Long = 0L

    private fun isLikelyBluetoothHeadsetTapCaller(): Boolean {
        if (!RadioCommander.hasBluetoothHeadsetConnected(appContext) || RadioCommander.isCarUiMode(appContext)) return false
        val callerPkg = sessionProvider()?.controllerForCurrentRequest?.packageName?.lowercase(Locale.ROOT).orEmpty()
        if (callerPkg.contains("systemui") || callerPkg.contains("gearhead") || callerPkg.contains("car") || callerPkg.contains("majsterradio")) return false
        return callerPkg.isBlank() || callerPkg.contains("bluetooth") || callerPkg.contains("android.media")
    }

    private fun interceptSingleTapIfFromHeadset(): Boolean {
        if (!isLikelyBluetoothHeadsetTapCaller()) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastHeadsetTriggerElapsedMs < 450L) return true
        lastHeadsetTriggerElapsedMs = now
        RadioCommander.notifyBtVoiceSessionStarting(appContext)
        JoiAssistant.triggerHeadsetTouchListen(appContext)
        return true
    }

    override fun play() {
        if (interceptSingleTapIfFromHeadset()) return
        super.play()
    }

    override fun pause() {
        if (interceptSingleTapIfFromHeadset()) return
        super.pause()
    }

    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()

    override fun isCommandAvailable(command: Int): Boolean = when (command) {
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
        else -> super.isCommandAvailable(command)
    }

    override fun hasNextMediaItem(): Boolean = true
    override fun hasPreviousMediaItem(): Boolean = true
    override fun seekToNext() = handleNextAction()
    override fun seekToNextMediaItem() = handleNextAction()
    override fun seekToPrevious() = handlePrevAction()
    override fun seekToPreviousMediaItem() = handlePrevAction()

    private fun handleNextAction() {
        if (RadioCommander.isCurrentPodcastPlaying()) RadioCommander.seekRelativeMs(30_000L)
        else RadioCommander.nextRadioPreset(speakConfirm = false)
    }

    private fun handlePrevAction() {
        if (RadioCommander.isCurrentPodcastPlaying()) RadioCommander.seekRelativeMs(-15_000L)
        else RadioCommander.prevRadioPreset(speakConfirm = false)
    }
}

object RadioCommander {
    const val ACTION_UI_UPDATE = "pl.majsterradio.ACTION_UI_UPDATE"
    const val EXTRA_STATUS_TEXT = "extra_status_text"
    private const val CORE_PREFS = "k2049_core_prefs"
    private const val PREF_RSS_EPISODES = "k2049_rss_episodes_cache_v2"
    private const val KEY_TTS_MUTED = "tts_muted"
    private const val KEY_USER_GAIN = "user_gain"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    var appContext: Context? = null
    var player: ExoPlayer? = null
    private var sessionControllerFuture: ListenableFuture<MediaController>? = null

    var channelTitle: String = "Terminal K-2049"
    var statusDetail: String = "Gotowy do odbioru HD"
    var frequencyTag: String = "98.4 MHZ"
    var activeId: String = ""
    var isPlaying: Boolean = false
    var guardEnabled: Boolean
        get() = VoiceGuardService.guardEnabled
        set(value) { VoiceGuardService.guardEnabled = value }
    var guardStatusText: String = "WYŁ. • DYFUZJA 3D"
    @Volatile var ttsMuted: Boolean = false
    @Volatile var userGain: Float = 0.85f
    @Volatile var gainBeforeMute: Float = 0.70f
    @Volatile var pausedForActiveJoi: Boolean = false
    private var playbackSpeedState: Float = 1.0f
    val playbackSpeed: Float get() = playbackSpeedState

    var currentPodcastPreset: PodcastPreset? = null
    var currentEpisodeItem: EpisodeItem? = null
    val currentEpisode: EpisodeItem? get() = currentEpisodeItem
    val isPodcastMode: Boolean get() = currentPodcastPreset != null
    val currentStationTitle: String get() = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
    val currentStationSubtitle: String get() = currentOnlineRadioHit?.subtitle ?: lastActiveRadioPreset?.subtitle ?: statusDetail
    val currentStreamUrl: String get() = currentStreamVariants.getOrNull(currentStreamIndex)?.url.orEmpty()
    val currentArtworkUrl: String get() = currentArtUrl
    val currentLiveTrackTitle: String get() = liveRdsTrack.ifBlank { statusDetail }

    var liveRdsTrack: String = ""
        private set
    val liveTrackHistory = CopyOnWriteArrayList<String>()

    var currentStreamVariants: List<StreamVariant> = emptyList()
        private set
    var currentStreamIndex: Int = 0
        private set

    private var currentArtBytes: ByteArray? = null
    private var currentArtUrl: String = ""
    private var currentOnlineRadioHit: OnlineRadioHit? = null
    private var audioDuckedState: Boolean = false
    val audioDucked: Boolean get() = audioDuckedState

    @Volatile private var btVoiceSessionInProgress: Boolean = false
    @Volatile private var resumePlaybackAfterBtVoice: Boolean = false
    @Volatile private var explicitPauseDuringBtVoice: Boolean = false
    private var btRestoreJob: Job? = null
    private var audioDeviceCallbackRegistered: Boolean = false

    @Volatile private var waitingForNetworkRecovery: Boolean = false
    @Volatile private var lastActiveRadioPreset: RadioPreset? = null
    @Volatile private var lastCustomRadioQuery: String? = null
    private var networkCallbackRegistered: Boolean = false

    private val episodesMemoryCache = ConcurrentHashMap<String, List<EpisodeItem>>()
    private val episodesFullyLoadedSet = ConcurrentHashMap.newKeySet<String>()

    var onStateChanged: (() -> Unit)? = null
    var onProgressTick: ((Long, Long) -> Unit)? = null
    var onAutoCatalogChanged: (() -> Unit)? = null

    private val progressSaveRunnable = object : Runnable {
        override fun run() {
            val ctx = appContext
            val p = player
            val pod = currentPodcastPreset
            val ep = currentEpisodeItem
            if (ctx != null && p != null && pod != null && ep != null) {
                val pos = p.currentPosition
                val dur = p.duration.coerceAtLeast(0L)
                if (p.isPlaying && pos > 4000L) {
                    PodcastHistoryStore.save(ctx, SavedProgress(
                        audioUrl = ep.audioUrl, podcastName = pod.name, episodeTitle = ep.title,
                        positionMs = pos, durationMs = dur, accentHex = pod.accentHex,
                        updatedAt = System.currentTimeMillis(), artworkUrl = ep.artworkUrl.ifBlank { pod.artworkUrl }
                    ))
                }
                onProgressTick?.invoke(pos, dur)
            }
            mainHandler.postDelayed(this, 2000L)
        }
    }

    fun init(context: Context) {
        if (appContext == null) {
            val app = context.applicationContext
            appContext = app
            val prefs = app.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)
            ttsMuted = prefs.getBoolean(KEY_TTS_MUTED, false)
            userGain = prefs.getFloat(KEY_USER_GAIN, 0.85f).coerceIn(0.0f, 1.0f)
            if (userGain > 0.05f) gainBeforeMute = userGain
            VoiceGuardService.getSensitivity(app)
            registerAudioOutputRouteWatcher(app)
            registerForestNetworkRecoveryWatcher(app)
            OnlineCatalogRepository.warmUpInBackground(app)
            JoiAssistant.init(app)
            mainHandler.postDelayed(progressSaveRunnable, 2000L)
        }
    }

    fun getGuardSensitivity(ctx: Context? = appContext): Int {
        val c = ctx ?: appContext
        return if (c != null) VoiceGuardService.getSensitivity(c) else VoiceGuardService.guardSensitivity
    }

    fun setGuardSensitivity(ctx: Context? = appContext, level: Int): Int {
        val c = ctx ?: appContext ?: return level.coerceIn(1, 5)
        return VoiceGuardService.setSensitivity(c, level)
    }

    private fun resetRadioRdsState() {
        liveRdsTrack = ""
        liveTrackHistory.clear()
    }

    fun getCurrentStreamQualityLabel(): String {
        if (currentPodcastPreset != null) return "Podcast RSS"
        val v = currentStreamVariants.getOrNull(currentStreamIndex) ?: return "128k LIVE"
        return if (currentStreamVariants.size > 1) "${v.label} (${currentStreamIndex + 1}/${currentStreamVariants.size})" else v.label
    }

    fun getCurrentStreamShortBadge(): String {
        if (currentPodcastPreset != null) return "RSS"
        return currentStreamVariants.getOrNull(currentStreamIndex)?.label ?: "128k MP3"
    }

    fun getAvailableStreamVariants(): List<StreamVariant> = currentStreamVariants
    fun getAvailableQualitiesForCurrentRadio(): List<StreamVariant> = currentStreamVariants
    fun getActiveStreamQualityLabel(): String = getCurrentStreamShortBadge()

    fun selectStreamQualityIndex(index: Int): String {
        if (currentPodcastPreset != null || currentStreamVariants.isEmpty()) return getCurrentStreamShortBadge()
        val safeIdx = index.coerceIn(0, currentStreamVariants.size - 1)
        currentStreamIndex = safeIdx
        val chosen = currentStreamVariants.get(safeIdx)
        val stName = currentStationTitle
        val stSub = currentStationSubtitle
        frequencyTag = "STREAM • ${chosen.label}"
        statusDetail = "$stSub • ${chosen.label}"
        playUrlInternal(chosen.url, stName, stSub, currentArtBytes, 0L, currentArtUrl, "", stName, false)
        notifyUiState()
        return getCurrentStreamShortBadge()
    }

    fun selectStreamQuality(index: Int): String = selectStreamQualityIndex(index)
    fun selectStreamVariant(index: Int): String = selectStreamQualityIndex(index)

    fun cycleStreamQuality(): String {
        if (currentPodcastPreset != null) return "Podcast"
        if (currentStreamVariants.size <= 1) {
            val stName = currentStationTitle
            scope.launch(Dispatchers.IO) {
                val hits = searchRadioBrowserStations(stName, limit = 8)
                val extra = hits.flatMap { it.variants }
                if (extra.size > 1) {
                    withContext(Dispatchers.Main) {
                        val merged = (currentStreamVariants + extra).distinctBy { it.label }
                        if (merged.size > 1) {
                            currentStreamVariants = merged
                            selectStreamQualityIndex(1 % merged.size)
                        }
                    }
                }
            }
            return getCurrentStreamShortBadge()
        }
        return selectStreamQualityIndex((currentStreamIndex + 1) % currentStreamVariants.size)
    }

    fun getCurrentRadioEpgCard(): String = RadioEpgEngine.buildEpgCard(
        stationName = currentStationTitle,
        stationSubtitle = currentStationSubtitle,
        currentRdsTrack = liveRdsTrack,
        trackHistory = liveTrackHistory.toList(),
        streamQualityBadge = getCurrentStreamQualityLabel()
    )

    fun isCarUiMode(ctx: Context): Boolean = try {
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_CAR
    } catch (_: Throwable) { false }

    fun findConnectedBluetoothAudioOutput(ctx: Context? = appContext): AudioDeviceInfo? {
        val c = ctx ?: return null
        if (isCarUiMode(c)) return null
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
            }
        } catch (_: Throwable) { null }
    }

    fun hasBluetoothHeadsetConnected(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
            }
        } catch (_: Throwable) { false }
    }

    fun isExternalHeadsetOutputConnected(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Throwable) { false }
    }

    @OptIn(UnstableApi::class)
    private fun syncPreferredBluetoothDeviceOnPlayer() {
        val ctx = appContext ?: return
        val exo = player ?: return
        val btOut = if (isCarUiMode(ctx)) null else findConnectedBluetoothAudioOutput(ctx)
        runCatching { exo.setPreferredAudioDevice(btOut) }
    }

    private fun registerAudioOutputRouteWatcher(ctx: Context) {
        if (audioDeviceCallbackRegistered) return
        audioDeviceCallbackRegistered = true
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) { mainHandler.post { syncPreferredBluetoothDeviceOnPlayer() } }
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) { mainHandler.post { syncPreferredBluetoothDeviceOnPlayer() } }
            }, mainHandler)
        }
    }

    private fun registerForestNetworkRecoveryWatcher(ctx: Context) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!waitingForNetworkRecovery) return
                    mainHandler.postDelayed({
                        if (waitingForNetworkRecovery && hasActiveInternet(ctx)) resumeAfterForestSignalReturn()
                    }, 900L)
                }
            })
        }
    }

    private fun hasActiveInternet(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork
        val caps = if (net != null) cm.getNetworkCapabilities(net) else null
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: Throwable) { true }

    private fun resumeAfterForestSignalReturn() {
        waitingForNetworkRecovery = false
        val pod = currentPodcastPreset
        val ep = currentEpisodeItem
        if (pod != null && ep != null) { playPodcastEpisode(pod, ep, autoResume = true, speakConfirm = false); return }
        val onlineHit = currentOnlineRadioHit
        if (onlineHit != null && onlineHit.streamUrl.startsWith("http")) {
            val chosen = currentStreamVariants.getOrNull(currentStreamIndex)?.url ?: onlineHit.streamUrl
            playUrlInternal(chosen, onlineHit.name, onlineHit.subtitle, currentArtBytes, 0L, onlineHit.artworkUrl, "", onlineHit.name, false)
            return
        }
        val radio = lastActiveRadioPreset ?: Catalog.radios.firstOrNull { "R:${it.name}" == activeId }
        if (radio != null) { playRadioPreset(radio, speakConfirm = false); return }
        val customQ = lastCustomRadioQuery
        if (!customQ.isNullOrBlank()) playOnlineRadioByName(customQ, speakConfirm = false)
    }

    fun notifyBtVoiceSessionStarting(ctx: Context? = appContext) {
        val c = ctx ?: appContext ?: return
        if (appContext == null) init(c)
        if (!hasBluetoothHeadsetConnected(c)) return
        btRestoreJob?.cancel()
        mainHandler.post {
            val exo = player
            if (!btVoiceSessionInProgress) {
                btVoiceSessionInProgress = true
                explicitPauseDuringBtVoice = false
                resumePlaybackAfterBtVoice = (exo?.isPlaying == true) || (exo?.playWhenReady == true && exo.currentMediaItem != null) || pausedForActiveJoi
            }
            if (exo?.isPlaying == true) {
                pausedForActiveJoi = true
                saveSnapshotNow()
                exo.pause()
            }
        }
    }

    private fun forceNormalBluetoothAudioMode(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { am.clearCommunicationDevice() }
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoOn) runCatching { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
            if (am.mode != AudioManager.MODE_NORMAL) am.mode = AudioManager.MODE_NORMAL
        }
    }

    @OptIn(UnstableApi::class)
    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context? = appContext, delayMs: Long = 320L) {
        val c = ctx ?: appContext ?: return
        btRestoreJob?.cancel()
        btRestoreJob = scope.launch {
            delay(delayMs.coerceAtLeast(120L))
            if (JoiAssistant.isSessionActive) return@launch
            forceNormalBluetoothAudioMode(c)
            delay(240L)
            if (JoiAssistant.isSessionActive) return@launch
            val exo = player
            val btOut = findConnectedBluetoothAudioOutput(c)
            val shouldResume = (resumePlaybackAfterBtVoice || pausedForActiveJoi) && !explicitPauseDuringBtVoice
            btVoiceSessionInProgress = false
            resumePlaybackAfterBtVoice = false
            pausedForActiveJoi = false
            if (exo != null) {
                runCatching { exo.setPreferredAudioDevice(btOut) }
                exo.volume = userGain
                if (shouldResume && exo.currentMediaItem != null && !exo.isPlaying) exo.play()
                notifyUiState(c)
            }
        }
    }

    fun scheduleBluetoothA2dpRestoreIfNeeded(ctx: Context?, resumeIfWasPlaying: Boolean) {
        if (!resumeIfWasPlaying) {
            explicitPauseDuringBtVoice = true
            resumePlaybackAfterBtVoice = false
            pausedForActiveJoi = false
        }
        scheduleBluetoothA2dpRestoreIfNeeded(ctx, 320L)
    }

    fun isCurrentItemFavorite(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        val pod = currentPodcastPreset
        if (pod != null) return FavoritesAndRecentsStore.isPodcastFavorite(c, pod.name)
        val radioName = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
        return FavoritesAndRecentsStore.isRadioFavorite(c, radioName)
    }

    fun toggleCurrentItemFavorite(ctx: Context? = appContext): Boolean {
        val c = ctx ?: return false
        val pod = currentPodcastPreset
        val nowFav = if (pod != null) {
            FavoritesAndRecentsStore.toggleFavoritePodcast(c, pod)
        } else {
            val online = currentOnlineRadioHit
            if (online != null) FavoritesAndRecentsStore.toggleFavoriteRadio(c, online.name, online.subtitle, online.streamUrl, online.artworkUrl)
            else {
                val r = lastActiveRadioPreset ?: Catalog.radios.first()
                FavoritesAndRecentsStore.toggleFavoriteRadio(c, r.name, r.subtitle, r.streamUrl, r.artworkUrl)
            }
        }
        onAutoCatalogChanged?.invoke()
        notifyUiState(c)
        return nowFav
    }

    fun toggleCurrentFavorite(ctx: Context? = appContext): Boolean = toggleCurrentItemFavorite(ctx)

    fun setVoiceMuted(muted: Boolean) {
        ttsMuted = muted
        appContext?.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)?.edit()?.putBoolean(KEY_TTS_MUTED, muted)?.apply()
        if (muted) JoiAssistant.cancelActiveSession(appContext)
        notifyUiState()
    }

    fun notifyUiState(ctx: Context? = appContext) {
        mainHandler.post {
            onStateChanged?.invoke()
            val c = ctx ?: appContext
            if (c != null) {
                runCatching {
                    c.sendBroadcast(Intent(ACTION_UI_UPDATE).setPackage(c.packageName).putExtra(EXTRA_STATUS_TEXT, statusDetail))
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    fun ensurePlayer(context: Context): ExoPlayer {
        init(context)
        player?.let { return it }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0 (Linux; Android 14) MajsterRadio/2.9")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12000)
            .setReadTimeoutMs(18000)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 180_000, 2_000, 4_500)
            .build()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val exo = ExoPlayer.Builder(context.applicationContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context.applicationContext).setDataSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.volume = userGain
        findConnectedBluetoothAudioOutput(context.applicationContext)?.let { btOut ->
            runCatching { exo.setPreferredAudioDevice(btOut) }
        }

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) waitingForNetworkRecovery = false
                else { saveSnapshotNow(); onAutoCatalogChanged?.invoke() }
                notifyUiState()
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                if (currentPodcastPreset == null) {
                    val liveTrack = mediaMetadata.title?.toString()?.trim().orEmpty()
                    if (liveTrack.length > 2 && !liveTrack.equals(channelTitle, ignoreCase = true) && !liveTrack.startsWith("http", ignoreCase = true)) {
                        liveRdsTrack = liveTrack
                        if (liveTrackHistory.firstOrNull() != liveTrack) {
                            liveTrackHistory.remove(liveTrack)
                            liveTrackHistory.add(0, liveTrack)
                            while (liveTrackHistory.size > 8) liveTrackHistory.removeAt(liveTrackHistory.lastIndex)
                        }
                        statusDetail = "NA ŻYWO: $liveTrack"
                        notifyUiState()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                saveSnapshotNow()
                if (currentStreamIndex + 1 < currentStreamVariants.size) {
                    currentStreamIndex++
                    val fallback = currentStreamVariants.get(currentStreamIndex)
                    playUrlInternal(fallback.url, channelTitle, frequencyTag, currentArtBytes, 0L, currentArtUrl, "", channelTitle, currentPodcastPreset != null)
                } else {
                    isPlaying = false
                    waitingForNetworkRecovery = true
                    statusDetail = "Brak zasięgu — wznowię automatycznie po powrocie sieci..."
                    notifyUiState()
                }
            }
        })
        player = exo
        return exo
    }

    private fun saveSnapshotNow() {
        val ctx = appContext ?: return
        val p = player ?: return
        val pod = currentPodcastPreset ?: return
        val ep = currentEpisodeItem ?: return
        val pos = p.currentPosition
        if (pos > 4000L) {
            PodcastHistoryStore.save(ctx, SavedProgress(
                audioUrl = ep.audioUrl, podcastName = pod.name, episodeTitle = ep.title,
                positionMs = pos, durationMs = p.duration.coerceAtLeast(0L),
                accentHex = pod.accentHex, updatedAt = System.currentTimeMillis(), artworkUrl = ep.artworkUrl.ifBlank { pod.artworkUrl }
            ))
        }
    }

    private fun ensurePlaybackServiceRunning() {
        val ctx = appContext ?: return
        val existing = sessionControllerFuture
        if (existing != null && (!existing.isDone || runCatching { existing.get().isConnected }.getOrDefault(false))) return
        runCatching {
            val token = SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))
            val future = MediaController.Builder(ctx, token).buildAsync()
            sessionControllerFuture = future
            future.addListener({}, MoreExecutors.directExecutor())
        }.onFailure {
            runCatching { ctx.startService(Intent(ctx, PlaybackService::class.java)) }
        }
    }

    fun getCurrentVolumePercent(): Int = (userGain * 100f).roundToInt().coerceIn(0, 100)

    fun setGain(gain: Float) {
        val clamped = gain.coerceIn(0.0f, 1.0f)
        if (clamped > 0.04f) gainBeforeMute = clamped
        userGain = clamped
        appContext?.getSharedPreferences(CORE_PREFS, Context.MODE_PRIVATE)?.edit()?.putFloat(KEY_USER_GAIN, userGain)?.apply()
        mainHandler.post {
            player?.volume = when {
                userGain <= 0.001f -> 0f
                audioDuckedState -> (userGain * 0.14f).coerceAtLeast(0.03f)
                else -> userGain
            }
        }
        notifyUiState()
    }

    fun adjustVolumePercent(targetPct: Int) {
        val clamped = targetPct.coerceIn(0, 100)
        setGain(clamped / 100f)
        if (clamped >= 80) {
            val ctx = appContext ?: return
            runCatching {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val curSys = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val minDesired = ((clamped / 100f) * maxVol * 0.85f).roundToInt().coerceIn(1, maxVol)
                if (curSys < minDesired) am.setStreamVolume(AudioManager.STREAM_MUSIC, minDesired, 0)
            }
        }
    }

    fun scaleVolumeByRelativePercent(deltaPercentOfCurrent: Int, decrease: Boolean): Int {
        val cur = getCurrentVolumePercent()
        val pct = deltaPercentOfCurrent.coerceIn(1, 100)
        val newPct = if (decrease) {
            if (pct >= 100) 0 else ((cur * (100 - pct)) / 100.0).roundToInt().coerceIn(1, 100)
        } else {
            val base = if (cur < 8) 12 else cur
            ((base * (100 + pct)) / 100.0).roundToInt().coerceIn(1, 100)
        }
        adjustVolumePercent(newPct)
        return newPct
    }

    fun mutePlaybackAudio(): Int {
        val cur = getCurrentVolumePercent()
        if (cur > 4) gainBeforeMute = (cur / 100f).coerceIn(0.15f, 1.0f)
        setGain(0f)
        return 0
    }

    fun unmutePlaybackAudio(): Int {
        val restored = (gainBeforeMute * 100f).roundToInt().coerceIn(20, 100)
        adjustVolumePercent(restored)
        return restored
    }

    fun adjustVolumeByStep(ctx: Context? = appContext, up: Boolean) {
        val cur = getCurrentVolumePercent()
        adjustVolumePercent(if (up) (cur + 15).coerceAtMost(100) else (cur - 15).coerceAtLeast(5))
    }

    fun setVolumePercent(ctx: Context? = appContext, pct: Int) = adjustVolumePercent(pct)

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.6f, 2.5f)
        playbackSpeedState = clamped
        mainHandler.post { player?.playbackParameters = PlaybackParameters(clamped) }
        notifyUiState()
    }

    fun setPlaybackSpeed(ctx: Context?, speed: Float) = setPlaybackSpeed(speed)

    fun setAudioDucked(ducked: Boolean) {
        audioDuckedState = ducked
        mainHandler.post {
            player?.volume = when {
                userGain <= 0.001f -> 0f
                ducked -> (userGain * 0.14f).coerceAtLeast(0.03f)
                else -> userGain
            }
        }
    }

    fun setAudioDucked(ctx: Context?, ducked: Boolean) = setAudioDucked(ducked)

    fun isCurrentPodcastPlaying(): Boolean = currentPodcastPreset != null && player != null
    fun getPositionMs(): Long = try { player?.currentPosition?.coerceAtLeast(0L) ?: 0L } catch (_: Throwable) { 0L }
    fun getDurationMs(): Long = try { player?.duration?.takeIf { it > 0L } ?: 0L } catch (_: Throwable) { 0L }

    fun seekToMs(posMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            val safePos = posMs.coerceAtLeast(0L)
            p.seekTo(safePos)
            saveSnapshotNow()
            onProgressTick?.invoke(safePos, p.duration.coerceAtLeast(0L))
        }
    }

    fun seekToMs(ctx: Context?, posMs: Long) = seekToMs(posMs)

    fun seekRelativeMs(deltaMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            if (currentPodcastPreset == null && p.duration <= 0L) return@post
            val dur = p.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
            val target = (p.currentPosition + deltaMs).coerceIn(0L, dur)
            p.seekTo(target)
            saveSnapshotNow()
            onProgressTick?.invoke(target, p.duration.coerceAtLeast(0L))
        }
    }

    fun seekRelativeMs(ctx: Context?, deltaMs: Long) = seekRelativeMs(deltaMs)

    fun speak(text: String) {
        if (!ttsMuted && text.isNotBlank()) JoiAssistant.speak(text)
    }

    fun updateStatus(detail: String) {
        statusDetail = detail
        notifyUiState()
    }

    fun updateStatus(title: String, detail: String) {
        channelTitle = title
        statusDetail = detail
        notifyUiState()
    }

    fun buildPlayableMediaItem(
        mediaId: String,
        streamUrl: String,
        title: String,
        subtitle: String,
        artBytes: ByteArray?,
        artUrl: String = "",
        description: String = "",
        stationOrShow: String = "",
        isPodcast: Boolean = false
    ): MediaItem {
        val cleanDesc = if (isPodcast) description else ""
        val extras = Bundle().apply {
            putBoolean("is_podcast", isPodcast)
            putString("stream_quality", getCurrentStreamShortBadge())
            if (isPodcast && cleanDesc.isNotBlank()) {
                putString("full_description", cleanDesc)
                putString("short_description", cleanDesc.take(220))
            } else {
                putString("full_description", "")
                putString("short_description", "")
            }
        }
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(stationOrShow.ifBlank { subtitle })
            .setStation(if (!isPodcast) stationOrShow.ifBlank { title } else "")
            .setDisplayTitle(title)
            .setSubtitle(subtitle)
            .setDescription(cleanDesc)
            .setExtras(extras)
            .setIsPlayable(true)
            .setIsBrowsable(false)
        if (artBytes != null) metaBuilder.setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        if (artUrl.startsWith("https://")) metaBuilder.setArtworkUri(Uri.parse(artUrl))
        return MediaItem.Builder().setMediaId(mediaId).setUri(Uri.parse(streamUrl)).setMediaMetadata(metaBuilder.build()).build()
    }

    @OptIn(UnstableApi::class)
    private fun playUrlInternal(
        url: String,
        title: String,
        sub: String,
        artBytes: ByteArray?,
        seekMs: Long,
        artUrl: String = "",
        description: String = "",
        stationOrShow: String = "",
        isPodcast: Boolean = false
    ) {
        val ctx = appContext ?: return
        waitingForNetworkRecovery = false
        ensurePlaybackServiceRunning()
        val exo = ensurePlayer(ctx)
        if (artBytes != null) currentArtBytes = artBytes
        currentArtUrl = artUrl
        syncPreferredBluetoothDeviceOnPlayer()

        if (!isPodcast) {
            playbackSpeedState = 1.0f
            exo.playbackParameters = PlaybackParameters(1.0f)
        }

        val item = buildPlayableMediaItem(url, url, title, sub, currentArtBytes, artUrl, description, stationOrShow, isPodcast)
        exo.setMediaItem(item)
        exo.prepare()
        exo.volume = when {
            userGain <= 0.001f -> 0f
            audioDuckedState -> (userGain * 0.14f).coerceAtLeast(0.03f)
            else -> userGain
        }
        if (seekMs > 3000L) exo.seekTo(seekMs)

        if (btVoiceSessionInProgress && JoiAssistant.isSessionActive) {
            explicitPauseDuringBtVoice = false
            resumePlaybackAfterBtVoice = true
        } else {
            pausedForActiveJoi = false
            exo.play()
        }
    }

    fun pause(ctx: Context? = appContext) {
        ctx?.let { if (appContext == null) init(it) }
        waitingForNetworkRecovery = false
        explicitPauseDuringBtVoice = true
        resumePlaybackAfterBtVoice = false
        pausedForActiveJoi = false
        mainHandler.post {
            saveSnapshotNow()
            player?.pause()
            statusDetail = "Wstrzymano transmisję"
            notifyUiState()
        }
    }

    fun resume(ctx: Context? = appContext) {
        val c = ctx ?: appContext ?: return
        waitingForNetworkRecovery = false
        explicitPauseDuringBtVoice = false
        pausedForActiveJoi = false
        mainHandler.post {
            val exo = ensurePlayer(c)
            syncPreferredBluetoothDeviceOnPlayer()
            if (exo.currentMediaItem != null) exo.play()
            else playRadioPreset(Catalog.radios.first(), speakConfirm = false)
            notifyUiState(c)
        }
    }

    fun togglePlayPause(ctx: Context? = appContext) {
        val c = ctx ?: appContext ?: return
        val exo = ensurePlayer(c)
        if (exo.isPlaying) pause(c) else resume(c)
    }

    fun resumeLastPodcast(ctx: Context? = appContext, speakConfirm: Boolean = false): Boolean {
        val c = ctx ?: appContext ?: return false
        val last = PodcastHistoryStore.getAll(c).firstOrNull() ?: return false
        resumeSavedPodcast(last, speakConfirm)
        return true
    }

    fun resumeLastPodcast(query: String, speakConfirm: Boolean = false): Boolean =
        resumeLastPodcast(appContext, query, speakConfirm)

    fun resumeLastPodcast(ctx: Context?, query: String, speakConfirm: Boolean = false): Boolean {
        val c = ctx ?: appContext ?: return false
        val norm = normalizePl(query)
        val match = PodcastHistoryStore.getAll(c).firstOrNull {
            norm.isBlank() || normalizePl(it.podcastName).contains(norm) || normalizePl(it.episodeTitle).contains(norm)
        } ?: return false
        resumeSavedPodcast(match, speakConfirm)
        return true
    }

    fun prepareRadioStateForAuto(preset: RadioPreset): MediaItem {
        saveSnapshotNow()
        resetRadioRdsState()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        currentOnlineRadioHit = null
        lastActiveRadioPreset = preset
        lastCustomRadioQuery = null
        activeId = "R:${preset.name}"
        val vars = preset.resolvedVariants()
        currentStreamVariants = vars
        currentStreamIndex = 0
        frequencyTag = "FM • ${preset.code.uppercase(Locale.ROOT)}"
        channelTitle = preset.name
        statusDetail = "${preset.subtitle} • NA ŻYWO"
        appContext?.let { ctx ->
            FavoritesAndRecentsStore.recordRecentRadio(ctx, preset.name, preset.subtitle, preset.streamUrl, preset.artworkUrl, true)
            onAutoCatalogChanged?.invoke()
        }
        val art = CarArtGenerator.getRadioLogoBytes(preset)
        currentArtBytes = art
        currentArtUrl = preset.artworkUrl
        enrichStreamVariantsInBackground(preset.name)
        notifyUiState()
        return buildPlayableMediaItem("radio:${preset.name}", vars.first().url, preset.name, preset.subtitle, art, preset.artworkUrl, "", preset.name, false)
    }

    suspend fun prepareOnlineRadioStateForAuto(name: String, subtitle: String, streamUrl: String, artworkUrl: String = ""): MediaItem {
        val ctx = appContext
        val instantArtBytes = (if (ctx != null) OnlineArtworkCache.getCachedBytes(ctx, artworkUrl) else null)
            ?: CarArtGenerator.getOnlineStationFallbackBytes(name)
        if (ctx != null && artworkUrl.startsWith("http")) OnlineArtworkCache.prefetchUrlsInBackground(ctx, listOf(artworkUrl))

        return withContext(Dispatchers.Main) {
            saveSnapshotNow()
            resetRadioRdsState()
            waitingForNetworkRecovery = false
            currentPodcastPreset = null
            currentEpisodeItem = null
            lastActiveRadioPreset = null
            lastCustomRadioQuery = name
            val knownHit = ctx?.let { c ->
                OnlineCatalogRepository.getAllKnownRadiosMerged(c).firstOrNull { normalizePl(it.name) == normalizePl(name) }
            }
            val vars = knownHit?.variants?.takeIf { it.isNotEmpty() } ?: listOf(StreamVariant("128k MP3", streamUrl, 128, "MP3"))
            currentOnlineRadioHit = OnlineRadioHit(name, streamUrl, subtitle, artworkUrl, vars)
            currentStreamVariants = vars
            currentStreamIndex = 0
            activeId = ""
            frequencyTag = "ONLINE • ${vars.first().label}"
            channelTitle = name
            statusDetail = subtitle.ifBlank { "Polskie Radio Online" }
            ctx?.let { c ->
                FavoritesAndRecentsStore.recordRecentRadio(c, name, subtitle.ifBlank { "Polskie Radio Online" }, streamUrl, artworkUrl, false)
                onAutoCatalogChanged?.invoke()
            }
            currentArtBytes = instantArtBytes
            currentArtUrl = artworkUrl
            enrichStreamVariantsInBackground(name)
            notifyUiState()
            buildPlayableMediaItem(
                mediaId = "online_radio:${URLEncoder.encode(name, "UTF-8")}:::${URLEncoder.encode(streamUrl, "UTF-8")}",
                streamUrl = vars.first().url, title = name, subtitle = subtitle.ifBlank { "Polskie Radio Online" },
                artBytes = instantArtBytes, artUrl = artworkUrl, description = "", stationOrShow = name, isPodcast = false
            )
        }
    }

    private fun enrichStreamVariantsInBackground(stationName: String) {
        if (currentStreamVariants.size >= 3) return
        scope.launch(Dispatchers.IO) {
            val hits = searchRadioBrowserStations(stationName, limit = 8)
            val matched = hits.firstOrNull { normalizePl(it.name) == normalizePl(stationName) } ?: hits.firstOrNull()
            val discovered = matched?.variants.orEmpty()
            if (discovered.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    if (currentPodcastPreset == null && normalizePl(currentStationTitle) == normalizePl(stationName)) {
                        val merged = (currentStreamVariants + discovered).distinctBy { it.url }.take(5)
                        if (merged.size > currentStreamVariants.size) {
                            currentStreamVariants = merged
                            notifyUiState()
                        }
                    }
                }
            }
        }
    }

    suspend fun preparePodcastStateForAuto(preset: PodcastPreset, ep: EpisodeItem): Pair<MediaItem, Long> {
        val ctx = appContext
        OnlineCatalogRepository.registerPodcast(preset)
        val artUrl = ep.artworkUrl.ifBlank { preset.artworkUrl }
        val instantArtBytes = (if (ctx != null) OnlineArtworkCache.getCachedBytes(ctx, artUrl) else null)
            ?: CarArtGenerator.getPodcastLogoBytes(preset)
        if (ctx != null && artUrl.startsWith("http")) OnlineArtworkCache.prefetchUrlsInBackground(ctx, listOf(artUrl))

        return withContext(Dispatchers.Main) {
            saveSnapshotNow()
            waitingForNetworkRecovery = false
            currentPodcastPreset = preset
            currentEpisodeItem = ep
            currentOnlineRadioHit = null
            activeId = "P:${preset.name}"
            frequencyTag = "PODCAST • RSS"
            channelTitle = preset.name
            statusDetail = "ODCINEK: ${ep.title}"
            currentStreamVariants = listOf(StreamVariant("Podcast Audio", ep.audioUrl, 128, "MP3"))
            currentStreamIndex = 0
            val saved = if (ctx != null) PodcastHistoryStore.getForUrl(ctx, ep.audioUrl) else null
            val resumeMs = if (saved != null && (saved.durationMs == 0L || saved.positionMs < saved.durationMs - 15000L)) saved.positionMs else 0L
            currentArtBytes = instantArtBytes
            currentArtUrl = artUrl
            notifyUiState()
            val item = buildPlayableMediaItem(
                mediaId = "pod_url:${ep.audioUrl}", streamUrl = ep.audioUrl, title = ep.title, subtitle = preset.name,
                artBytes = instantArtBytes, artUrl = artUrl, description = ep.description, stationOrShow = preset.name, isPodcast = true
            )
            item to resumeMs
        }
    }

    fun playRadioPreset(preset: RadioPreset, speakConfirm: Boolean = false) {
        saveSnapshotNow()
        resetRadioRdsState()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        currentOnlineRadioHit = null
        lastActiveRadioPreset = preset
        lastCustomRadioQuery = null
        activeId = "R:${preset.name}"
        val vars = preset.resolvedVariants()
        currentStreamVariants = vars
        currentStreamIndex = 0
        frequencyTag = "FM • ${preset.code.uppercase(Locale.ROOT)}"
        updateStatus(preset.name, "${preset.subtitle} • TRANSMISJA LIVE")
        if (speakConfirm) speak("Włączam ${preset.name}")

        appContext?.let { ctx ->
            FavoritesAndRecentsStore.recordRecentRadio(ctx, preset.name, preset.subtitle, preset.streamUrl, preset.artworkUrl, true)
            onAutoCatalogChanged?.invoke()
        }
        val art = CarArtGenerator.getRadioLogoBytes(preset)
        currentArtBytes = art
        currentArtUrl = preset.artworkUrl
        if (vars.isNotEmpty()) {
            playUrlInternal(vars.first().url, preset.name, preset.subtitle, art, 0L, preset.artworkUrl, "", preset.name, false)
            enrichStreamVariantsInBackground(preset.name)
        } else {
            playOnlineRadioByName(preset.name, speakConfirm = false)
        }
    }

    fun playRadioPreset(ctx: Context?, preset: RadioPreset, speakConfirm: Boolean = false) {
        ctx?.let { if (appContext == null) init(it) }
        playRadioPreset(preset, speakConfirm)
    }

    fun playOnlineRadioByName(query: String, speakConfirm: Boolean = false) {
        val norm = normalizePl(query)
        val matchedPreset = Catalog.radios.firstOrNull { r ->
            normalizePl(r.name).contains(norm) || r.keywords.any { norm.contains(it) }
        }
        if (matchedPreset != null) { playRadioPreset(matchedPreset, speakConfirm = speakConfirm); return }
        saveSnapshotNow()
        resetRadioRdsState()
        waitingForNetworkRecovery = false
        currentPodcastPreset = null
        currentEpisodeItem = null
        lastActiveRadioPreset = null
        lastCustomRadioQuery = query
        activeId = ""
        frequencyTag = "ONLINE • SCAN"
        val displayTitle = query.trim().ifBlank { "Radio" }
        updateStatus(displayTitle, "Wyszukiwanie stacji $displayTitle...")
        scope.launch {
            val hits = withContext(Dispatchers.IO) { searchRadioBrowserStations(query, limit = 8) }
            if (hits.isNotEmpty()) {
                val best = hits.first()
                currentOnlineRadioHit = best
                currentStreamVariants = best.variants
                currentStreamIndex = 0
                statusDetail = "${best.subtitle} • ${best.variants.first().label}"
                val ctx = appContext
                val art = (if (ctx != null) OnlineArtworkCache.getCachedBytes(ctx, best.artworkUrl) else null)
                    ?: CarArtGenerator.getOnlineStationFallbackBytes(best.name)
                if (ctx != null && best.artworkUrl.startsWith("http")) OnlineArtworkCache.prefetchUrlsInBackground(ctx, listOf(best.artworkUrl))
                currentArtBytes = art
                currentArtUrl = best.artworkUrl
                ctx?.let { c ->
                    FavoritesAndRecentsStore.recordRecentRadio(c, best.name, best.subtitle, best.streamUrl, best.artworkUrl, false)
                    onAutoCatalogChanged?.invoke()
                }
                if (speakConfirm) speak("Włączam ${best.name}")
                notifyUiState()
                playUrlInternal(best.streamUrl, best.name, best.subtitle, art, 0L, best.artworkUrl, "", best.name, false)
            } else {
                updateStatus("BRAK SYGNAŁU", "Nie znaleziono stacji: $query")
            }
        }
    }

    fun searchAndPlayOnlineRadio(ctx: Context?, query: String, speakConfirm: Boolean = false) {
        ctx?.let { if (appContext == null) init(it) }
        playOnlineRadioByName(query, speakConfirm)
    }

    fun searchAndPlayOnlineRadio(query: String, speakConfirm: Boolean = false) = playOnlineRadioByName(query, speakConfirm)

    fun nextRadioPreset(speakConfirm: Boolean = false) {
        val ctx = appContext
        val favs = if (ctx != null) FavoritesAndRecentsStore.getFavoriteRadios(ctx) else emptyList()
        if (favs.size >= 2) {
            val curName = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
            val idx = favs.indexOfFirst { it.name.equals(curName, ignoreCase = true) }
            val nextFav = favs.get((idx + 1) % favs.size)
            val catMatch = Catalog.radios.firstOrNull { it.name.equals(nextFav.name, ignoreCase = true) }
            if (catMatch != null) { playRadioPreset(catMatch, speakConfirm); return }
            else if (nextFav.streamUrl.startsWith("http")) {
                resetRadioRdsState()
                currentPodcastPreset = null; currentEpisodeItem = null
                val vars = listOf(StreamVariant("128k MP3", nextFav.streamUrl, 128, "MP3"))
                currentOnlineRadioHit = OnlineRadioHit(nextFav.name, nextFav.streamUrl, nextFav.subtitle, nextFav.artworkUrl, vars)
                currentStreamVariants = vars; currentStreamIndex = 0
                val art = CarArtGenerator.getOnlineStationFallbackBytes(nextFav.name)
                playUrlInternal(nextFav.streamUrl, nextFav.name, nextFav.subtitle, art, 0L, nextFav.artworkUrl, "", nextFav.name, false)
                enrichStreamVariantsInBackground(nextFav.name)
                return
            }
        }
        val curIdx = Catalog.radios.indexOfFirst { "R:${it.name}" == activeId }
        playRadioPreset(Catalog.radios.get((curIdx + 1) % Catalog.radios.size), speakConfirm)
    }

    fun prevRadioPreset(speakConfirm: Boolean = false) {
        val ctx = appContext
        val favs = if (ctx != null) FavoritesAndRecentsStore.getFavoriteRadios(ctx) else emptyList()
        if (favs.size >= 2) {
            val curName = currentOnlineRadioHit?.name ?: lastActiveRadioPreset?.name ?: channelTitle
            val idx = favs.indexOfFirst { it.name.equals(curName, ignoreCase = true) }.let { if (it < 0) 0 else it }
            val prevFav = favs.get((idx - 1 + favs.size) % favs.size)
            val catMatch = Catalog.radios.firstOrNull { it.name.equals(prevFav.name, ignoreCase = true) }
            if (catMatch != null) { playRadioPreset(catMatch, speakConfirm); return }
            else if (prevFav.streamUrl.startsWith("http")) {
                resetRadioRdsState()
                currentPodcastPreset = null; currentEpisodeItem = null
                val vars = listOf(StreamVariant("128k MP3", prevFav.streamUrl, 128, "MP3"))
                currentOnlineRadioHit = OnlineRadioHit(prevFav.name, prevFav.streamUrl, prevFav.subtitle, prevFav.artworkUrl, vars)
                currentStreamVariants = vars; currentStreamIndex = 0
                val art = CarArtGenerator.getOnlineStationFallbackBytes(prevFav.name)
                playUrlInternal(prevFav.streamUrl, prevFav.name, prevFav.subtitle, art, 0L, prevFav.artworkUrl, "", prevFav.name, false)
                enrichStreamVariantsInBackground(prevFav.name)
                return
            }
        }
        val curIdx = Catalog.radios.indexOfFirst { "R:${it.name}" == activeId }.let { if (it < 0) 0 else it }
        playRadioPreset(Catalog.radios.get((curIdx - 1 + Catalog.radios.size) % Catalog.radios.size), speakConfirm)
    }

    fun nextStation(ctx: Context? = appContext, speakConfirm: Boolean = false) = nextRadioPreset(speakConfirm)
    fun prevStation(ctx: Context? = appContext, speakConfirm: Boolean = false) = prevRadioPreset(speakConfirm)

    fun searchPodcastsOnline(query: String, limit: Int = 15): List<PodcastPreset> =
        OnlineCatalogRepository.searchPolishPodcasts(query, limit)

    fun fetchEpisodes(preset: PodcastPreset, maxCount: Int = 45): List<EpisodeItem> =
        fetchPodcastEpisodesList(preset, maxCount)

    fun fetchPodcastEpisodesList(preset: PodcastPreset, maxCount: Int = 45): List<EpisodeItem> {
        OnlineCatalogRepository.registerPodcast(preset)
        val ctx = appContext
        val isFullyLoaded = episodesFullyLoadedSet.contains(preset.name)
        val cached = episodesMemoryCache.get(preset.name)
        if (cached != null && cached.isNotEmpty() && (isFullyLoaded || maxCount <= 45 || cached.size >= maxCount)) {
            if (ctx != null) OnlineArtworkCache.prefetchUrlsInBackground(ctx, cached.take(28).map { it.artworkUrl.ifBlank { preset.artworkUrl } })
            return cached.take(maxCount)
        }

        if (ctx != null && maxCount <= 100) {
            val diskEps = loadEpisodesFromDiskCache(ctx, preset.name, ttlMs = 3L * 60L * 60L * 1000L)
            if (diskEps.isNotEmpty() && (maxCount <= 45 || diskEps.size >= maxCount)) {
                episodesMemoryCache.put(preset.name, diskEps)
                OnlineArtworkCache.prefetchUrlsInBackground(ctx, diskEps.take(28).map { it.artworkUrl.ifBlank { preset.artworkUrl } })
                return diskEps.take(maxCount)
            }
        }

        val feeds = LinkedHashSet<String>()
        if (preset.itunesId.isNotBlank()) OnlineCatalogRepository.lookupFeedUrlByItunesId(preset.itunesId)?.let { feeds.add(it) }
        preset.rssUrls.filter { it.startsWith("http") }.forEach { feeds.add(it) }
        findFeedViaItunes(preset.itunesQuery.ifBlank { preset.name })?.let { feeds.add(it) }

        val targetLimit = maxCount.coerceAtLeast(60)
        for (feed in feeds) {
            val (parsed, reachedEnd) = parseAllEpisodesFromRssWithFlag(feed, maxCount = targetLimit)
            if (parsed.isNotEmpty()) {
                episodesMemoryCache.put(preset.name, parsed)
                if (reachedEnd) episodesFullyLoadedSet.add(preset.name)
                if (ctx != null) {
                    saveEpisodesToDiskCache(ctx, preset.name, parsed)
                    OnlineArtworkCache.prefetchUrlsInBackground(ctx, parsed.take(30).map { it.artworkUrl.ifBlank { preset.artworkUrl } })
                }
                return parsed.take(maxCount)
            }
        }

        if (ctx != null) {
            val staleDisk = loadEpisodesFromDiskCache(ctx, preset.name, ttlMs = 30L * 24L * 60L * 60L * 1000L)
            if (staleDisk.isNotEmpty()) return staleDisk.take(maxCount)
        }
        return emptyList()
    }

    private fun saveEpisodesToDiskCache(ctx: Context, podcastName: String, list: List<EpisodeItem>) {
        runCatching {
            val arr = JSONArray()
            list.take(100).forEach { ep ->
                arr.put(JSONObject().apply {
                    put("t", ep.title); put("u", ep.audioUrl); put("p", ep.pubDate)
                    put("dl", ep.durationLabel); put("desc", ep.description.take(1500))
                    put("dm", ep.durationMs); put("art", ep.artworkUrl)
                })
            }
            val key = normalizePl(podcastName)
            ctx.getSharedPreferences(PREF_RSS_EPISODES, Context.MODE_PRIVATE).edit()
                .putString("eps_$key", arr.toString()).putLong("ts_$key", System.currentTimeMillis()).apply()
        }
    }

    private fun loadEpisodesFromDiskCache(ctx: Context, podcastName: String, ttlMs: Long): List<EpisodeItem> {
        return try {
            val key = normalizePl(podcastName)
            val prefs = ctx.getSharedPreferences(PREF_RSS_EPISODES, Context.MODE_PRIVATE)
            val ts = prefs.getLong("ts_$key", 0L)
            if (System.currentTimeMillis() - ts > ttlMs) return emptyList()
            val raw = prefs.getString("eps_$key", null) ?: return emptyList()
            val arr = JSONArray(raw)
            val out = mutableListOf<EpisodeItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val u = o.optString("u")
                if (u.startsWith("http")) {
                    out.add(EpisodeItem(
                        title = o.optString("t", "Odcinek #${i + 1}"), audioUrl = u,
                        pubDate = o.optString("p"), durationLabel = o.optString("dl"),
                        description = o.optString("desc"), durationMs = o.optLong("dm", 0L),
                        artworkUrl = o.optString("art")
                    ))
                }
            }
            out
        } catch (_: Throwable) { emptyList() }
    }

    fun playPodcastEpisode(preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        saveSnapshotNow()
        waitingForNetworkRecovery = false
        val ctx = appContext ?: return
        OnlineCatalogRepository.registerPodcast(preset)
        currentPodcastPreset = preset
        currentEpisodeItem = ep
        currentOnlineRadioHit = null
        activeId = "P:${preset.name}"
        frequencyTag = "PODCAST • RSS"

        val saved = if (autoResume) PodcastHistoryStore.getForUrl(ctx, ep.audioUrl) else null
        val resumeMs = if (saved != null && (saved.durationMs == 0L || saved.positionMs < saved.durationMs - 15000L)) saved.positionMs else 0L
        currentStreamVariants = listOf(StreamVariant("Podcast Audio", ep.audioUrl, 128, "MP3"))
        currentStreamIndex = 0
        val artUrl = ep.artworkUrl.ifBlank { preset.artworkUrl }
        val art = OnlineArtworkCache.getCachedBytes(ctx, artUrl) ?: CarArtGenerator.getPodcastLogoBytes(preset)
        currentArtBytes = art
        currentArtUrl = artUrl

        val resumeTag = if (resumeMs > 10000L) " (od ${resumeMs / 60000L} min)" else ""
        updateStatus(preset.name, "ODCINEK$resumeTag: ${ep.title}")
        if (speakConfirm) speak("Odtwarzam ${preset.name}")
        playUrlInternal(ep.audioUrl, ep.title, preset.name, art, resumeMs, artUrl, ep.description, preset.name, true)

        if (artUrl.startsWith("http")) OnlineArtworkCache.prefetchUrlsInBackground(ctx, listOf(artUrl))
    }

    fun playPodcastEpisode(ctx: Context?, preset: PodcastPreset, ep: EpisodeItem, autoResume: Boolean = true, speakConfirm: Boolean = false) {
        ctx?.let { if (appContext == null) init(it) }
        playPodcastEpisode(preset, ep, autoResume, speakConfirm)
    }

    fun resumeSavedPodcast(saved: SavedProgress, speakConfirm: Boolean = false) {
        val ctx = appContext
        val preset = (if (ctx != null) OnlineCatalogRepository.findPodcastByName(ctx, saved.podcastName) else null)
            ?: OnlineCatalogRepository.buildDynamicPodcastPreset(saved.podcastName, "Kontynuacja odcinka", "", saved.artworkUrl)
        val cachedFullEp = episodesMemoryCache.get(preset.name)?.firstOrNull { it.audioUrl == saved.audioUrl }
        val epToPlay = cachedFullEp ?: EpisodeItem(title = saved.episodeTitle, audioUrl = saved.audioUrl, durationMs = saved.durationMs, artworkUrl = saved.artworkUrl)
        playPodcastEpisode(preset, epToPlay, autoResume = true, speakConfirm = speakConfirm)
    }

    fun playPodcastLatest(preset: PodcastPreset, speakConfirm: Boolean = false) {
        OnlineCatalogRepository.registerPodcast(preset)
        activeId = "P:${preset.name}"
        frequencyTag = "PODCAST • RSS"
        updateStatus(preset.name, "Pobieranie odcinków ${preset.name}...")
        if (speakConfirm) speak("Włączam najnowszy odcinek ${preset.name}")
        scope.launch {
            val eps = withContext(Dispatchers.IO) { fetchPodcastEpisodesList(preset, maxCount = 45) }
            if (eps.isNotEmpty()) playPodcastEpisode(preset, eps.first(), autoResume = true, speakConfirm = false)
            else updateStatus(preset.name, "Nie udało się pobrać kanału RSS (${preset.name}).")
        }
    }

    fun playPodcastLatest(ctx: Context?, preset: PodcastPreset, speakConfirm: Boolean = false) {
        ctx?.let { if (appContext == null) init(it) }
        playPodcastLatest(preset, speakConfirm)
    }

    fun playPodcast(preset: PodcastPreset, speakConfirm: Boolean = false) = playPodcastLatest(preset, speakConfirm)
    fun playPodcast(ctx: Context?, preset: PodcastPreset, speakConfirm: Boolean = false) = playPodcastLatest(ctx, preset, speakConfirm)

    fun processVoiceCommand(rawText: String) {
        val ctx = appContext ?: return
        JoiAssistant.handleTextCommand(ctx, rawText)
    }

    fun searchRadioBrowserStations(query: String, limit: Int = 14): List<OnlineRadioHit> {
        val mirrors = listOf("de1.api.radio-browser.info", "fi1.api.radio-browser.info", "at1.api.radio-browser.info")
        val enc = URLEncoder.encode(query, "UTF-8")
        for (host in mirrors) {
            try {
                val url = "https://$host/json/stations/search?name=$enc&countrycode=PL&hidebroken=true&order=clickcount&reverse=true&limit=${limit * 2}"
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.9").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val parsed = OnlineCatalogRepository.parseRadioBrowserArray(resp.body?.string().orEmpty())
                        if (parsed.isNotEmpty()) return parsed.take(limit)
                    }
                }
            } catch (_: Exception) {}
        }
        return emptyList()
    }

    private fun findFeedViaItunes(query: String): String? {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&media=podcast&country=PL&limit=6"
            val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.9").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val results = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
                for (i in 0 until results.length()) {
                    val feed = results.getJSONObject(i).optString("feedUrl").trim()
                    if (feed.startsWith("http")) return feed
                }
                null
            }
        } catch (_: Exception) { null }
    }

    private fun parseAllEpisodesFromRssWithFlag(rssUrl: String, maxCount: Int = 45): Pair<List<EpisodeItem>, Boolean> {
        val list = mutableListOf<EpisodeItem>()
        try {
            val req = Request.Builder()
                .url(rssUrl)
                .header("User-Agent", "Mozilla/5.0 MajsterRadio/2.9")
                .header("Accept", "application/rss+xml, application/xml, text/xml, */*")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList<EpisodeItem>() to false
                val bodyStream = resp.body?.byteStream() ?: return emptyList<EpisodeItem>() to false
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(bodyStream, null)

                var inItem = false
                var epTitle = ""; var epAudio = ""; var epDate = ""; var epDur = ""; var epDesc = ""; var epArt = ""
                var channelArt = ""
                var event = parser.eventType

                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            val tag = parser.name.lowercase(Locale.ROOT)
                            if (tag == "item" || tag == "entry") {
                                inItem = true
                                epTitle = ""; epAudio = ""; epDate = ""; epDur = ""; epDesc = ""; epArt = ""
                            } else if (!inItem && tag == "itunes:image" && channelArt.isBlank()) {
                                channelArt = parser.getAttributeValue(null, "href")?.trim().orEmpty()
                            } else if (inItem) {
                                when (tag) {
                                    "title" -> if (epTitle.isBlank()) epTitle = runCatching { parser.nextText().trim() }.getOrDefault("")
                                    "pubdate", "published" -> if (epDate.isBlank()) epDate = runCatching { parser.nextText().trim().take(28) }.getOrDefault("")
                                    "itunes:duration", "duration" -> if (epDur.isBlank()) epDur = runCatching { parser.nextText().trim() }.getOrDefault("")
                                    "description", "itunes:summary", "content:encoded", "summary" -> {
                                        val txt = cleanHtmlDesc(runCatching { parser.nextText() }.getOrDefault(""))
                                        if (txt.length > epDesc.length) epDesc = txt.take(3500)
                                    }
                                    "enclosure" -> if (epAudio.isBlank()) {
                                        val u = parser.getAttributeValue(null, "url")?.trim().orEmpty()
                                        if (u.startsWith("http")) epAudio = u
                                    }
                                    "itunes:image", "media:thumbnail" -> if (epArt.isBlank()) {
                                        epArt = (parser.getAttributeValue(null, "href") ?: parser.getAttributeValue(null, "url"))?.trim().orEmpty()
                                    }
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            val tag = parser.name.lowercase(Locale.ROOT)
                            if (inItem && (tag == "item" || tag == "entry")) {
                                if (epAudio.isNotBlank()) {
                                    list.add(EpisodeItem(
                                        title = cleanHtmlDesc(epTitle).ifBlank { "Odcinek #${list.size + 1}" },
                                        audioUrl = epAudio, pubDate = epDate,
                                        durationLabel = formatDurationLabel(epDur), description = epDesc,
                                        durationMs = parseDurationMs(epDur),
                                        artworkUrl = epArt.ifBlank { channelArt }.replace("http://", "https://")
                                    ))
                                    if (list.size >= maxCount) return list to false
                                }
                                inItem = false
                            }
                        }
                    }
                    event = parser.next()
                }
                return list to true
            }
        } catch (_: Exception) {}
        return list to false
    }

    private fun parseDurationMs(raw: String): Long {
        if (raw.isBlank()) return 0L
        raw.toLongOrNull()?.let { return it * 1000L }
        val parts = raw.split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            3 -> ((parts.get(0) * 3600L) + (parts.get(1) * 60L) + parts.get(2)) * 1000L
            2 -> ((parts.get(0) * 60L) + parts.get(1)) * 1000L
            else -> 0L
        }
    }

    private fun formatDurationLabel(raw: String): String {
        val ms = parseDurationMs(raw)
        return if (ms > 0L) "${(ms / 60000L).coerceAtLeast(1L)} min" else raw.take(12)
    }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var mediaLibrarySession: MediaLibraryService.MediaLibrarySession? = null
    private lateinit var forwardingPlayer: MajsterAutoForwardingPlayer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val searchResultsCache = ConcurrentHashMap<String, List<MediaItem>>()

    companion object {
        private const val ROOT_ID = "root_majster_auto"
        private const val TAB_FAV_RADIOS = "tab_fav_radios"
        private const val TAB_RECENT_RADIOS = "tab_recent_radios"
        private const val TAB_ALL_RADIOS = "tab_all_radios"
        private const val TAB_PODCASTS_ROOT = "tab_podcasts_root"
        private const val POD_SUB_FAVORITES = "pod_sub_favorites"
        private const val POD_SUB_RECENT = "pod_sub_recent"
        private const val POD_SUB_CATALOG = "pod_sub_catalog"

        private const val ACTION_TOGGLE_FAVORITE_AUTO = "pl.majsterradio.ACTION_TOGGLE_FAVORITE"
        private const val ACTION_TOGGLE_FAVORITE_UI = "ACTION_TOGGLE_FAVORITE"
        const val ACTION_CYCLE_QUALITY = "pl.majsterradio.ACTION_CYCLE_QUALITY"

        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val EXTRA_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
        private const val EXTRA_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val EXTRA_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private const val EXTRA_GROUP_TITLE_HINT = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
        private const val STYLE_LIST = 1
        private const val STYLE_GRID = 2
    }

    override fun onCreate() {
        super.onCreate()
        val rawPlayer = RadioCommander.ensurePlayer(this)
        forwardingPlayer = MajsterAutoForwardingPlayer(rawPlayer, applicationContext) { mediaLibrarySession }

        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val callback = object : MediaLibraryService.MediaLibrarySession.Callback {

            override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                val base = super.onConnect(session, controller)
                val sessionCommands = base.availableSessionCommands.buildUpon()
                    .add(SessionCommand(ACTION_TOGGLE_FAVORITE_AUTO, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_TOGGLE_FAVORITE_UI, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_CYCLE_QUALITY, Bundle.EMPTY))
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(base.availablePlayerCommands)
                    .setCustomLayout(buildFavoriteCommandLayout())
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    ACTION_TOGGLE_FAVORITE_AUTO, ACTION_TOGGLE_FAVORITE_UI -> {
                        RadioCommander.toggleCurrentItemFavorite(this@PlaybackService)
                        updateFavoriteLayoutAndNotifyBrowsers()
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    ACTION_CYCLE_QUALITY -> {
                        RadioCommander.cycleStreamQuality()
                        updateFavoriteLayoutAndNotifyBrowsers()
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                }
                return super.onCustomCommand(session, controller, customCommand, args)
            }

            override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
                val pkg = controllerInfo.packageName.lowercase(Locale.ROOT)
                val isCarOrSystemUi = pkg.contains("gearhead") || pkg.contains("car") || pkg.contains("systemui") || pkg.contains("majsterradio")
                if (!isCarOrSystemUi && RadioCommander.hasBluetoothHeadsetConnected(this@PlaybackService) && !RadioCommander.isCarUiMode(this@PlaybackService)) {
                    val keyEvent: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (keyEvent != null) {
                        val isSingleTapKey = keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                            keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                            keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                            keyEvent.keyCode == KeyEvent.KEYCODE_HEADSETHOOK
                        if (isSingleTapKey) {
                            if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                                val now = SystemClock.elapsedRealtime()
                                if (now - forwardingPlayer.lastHeadsetTriggerElapsedMs >= 450L) {
                                    forwardingPlayer.lastHeadsetTriggerElapsedMs = now
                                    RadioCommander.notifyBtVoiceSessionStarting(this@PlaybackService)
                                    JoiAssistant.triggerHeadsetTouchListen(this@PlaybackService)
                                }
                            }
                            return true
                        }
                    }
                }
                return super.onMediaButtonEvent(session, controllerInfo, intent)
            }

            override fun onGetLibraryRoot(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<MediaItem>> {
                val rootExtras = Bundle().apply {
                    putBoolean(EXTRA_SEARCH_SUPPORTED, true)
                    putBoolean(EXTRA_STYLE_SUPPORTED, true)
                    putInt(EXTRA_BROWSABLE_HINT, STYLE_LIST)
                    putInt(EXTRA_PLAYABLE_HINT, STYLE_GRID)
                }
                val rootItem = MediaItem.Builder()
                    .setMediaId(ROOT_ID)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle("MajsterRadio").setIsBrowsable(true).setIsPlayable(false).setExtras(rootExtras).build())
                    .build()
                return Futures.immediateFuture(LibraryResult.ofItem(rootItem, LibraryParams.Builder().setExtras(rootExtras).build()))
            }

            override fun onGetItem(session: MediaLibraryService.MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
                val item = MediaItem.Builder()
                    .setMediaId(mediaId)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(mediaId.substringAfter(':')).setIsPlayable(true).setIsBrowsable(false).build())
                    .build()
                return Futures.immediateFuture(LibraryResult.ofItem(item, null))
            }

            override fun onGetChildren(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {

                if (parentId.startsWith("radio_cat:")) {
                    val catId = parentId.removePrefix("radio_cat:")
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val stations = OnlineCatalogRepository.getRadiosForCategory(this@PlaybackService, catId)
                        val out = stations.take(100).map { hit ->
                            val catPreset = Catalog.radios.firstOrNull { normalizePl(it.name) == normalizePl(hit.name) }
                            if (catPreset != null) buildRadioPlayableItem(catPreset)
                            else buildOnlineRadioPlayableItem(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl)
                        }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(out, page, pageSize)), params))
                    }
                    return future
                }

                if (parentId.startsWith("pod_cat:")) {
                    val catId = parentId.removePrefix("pod_cat:")
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val channels = OnlineCatalogRepository.getPodcastsForCategory(this@PlaybackService, catId)
                        val out = channels.take(80).map { pod -> buildPodcastChannelBrowsableItem(pod) }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(out, page, pageSize)), params))
                    }
                    return future
                }

                if (parentId.startsWith("pod_chan:")) {
                    val preset = decodePodcastChannelId(parentId.removePrefix("pod_chan:"))
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        val eps = RadioCommander.fetchPodcastEpisodesList(preset, maxCount = 45)
                        val httpsArt = preset.artworkUrl.takeIf { it.startsWith("https://") }
                        val fallbackArt = if (httpsArt == null) CarArtGenerator.getPodcastLogoBytes(preset) else null
                        val encodedChanToken = encodePodcastChannelToken(preset)
                        val out = mutableListOf<MediaItem>()

                        eps.take(40).forEachIndexed { idx, ep ->
                            val saved = PodcastHistoryStore.getForUrl(this@PlaybackService, ep.audioUrl)
                            val sub = buildString {
                                if (saved != null && saved.positionMs > 10000L) append("↺ od ${saved.positionMs / 60000L} min • ")
                                append(ep.pubDate.take(16).ifBlank { "Odcinek #${idx + 1}" })
                                if (ep.durationLabel.isNotBlank()) append(" • ${ep.durationLabel}")
                            }
                            val epExtras = Bundle().apply {
                                putBoolean("is_podcast", true)
                                putString("full_description", ep.description)
                                putString("short_description", ep.description.take(220))
                            }
                            val epArtHttps = ep.artworkUrl.takeIf { it.startsWith("https://") } ?: httpsArt
                            val cachedEpBytes = if (epArtHttps != null) OnlineArtworkCache.getCachedBytes(this@PlaybackService, epArtHttps) else null
                            val epMeta = MediaMetadata.Builder()
                                .setTitle(ep.title).setArtist(preset.name).setAlbumTitle(preset.name)
                                .setSubtitle(sub).setDescription(ep.description).setExtras(epExtras)
                                .setIsBrowsable(false).setIsPlayable(true)
                            when {
                                cachedEpBytes != null -> {
                                    epMeta.setArtworkData(cachedEpBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                    if (epArtHttps != null) epMeta.setArtworkUri(Uri.parse(epArtHttps))
                                }
                                epArtHttps != null -> epMeta.setArtworkUri(Uri.parse(epArtHttps))
                                fallbackArt != null -> epMeta.setArtworkData(fallbackArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                            }
                            out.add(MediaItem.Builder().setMediaId("pod_ep:$encodedChanToken:::$idx").setMediaMetadata(epMeta.build()).build())
                        }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(out, page, pageSize)), params))
                    }
                    return future
                }

                val items = mutableListOf<MediaItem>()
                when (parentId) {
                    ROOT_ID -> {
                        val favIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_STAR)
                        val recentIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RECENT)
                        val radioIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RADIO)
                        val podIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_PODCAST)
                        items.add(browsableTabOrFolder(TAB_FAV_RADIOS, "Ulubione", "Ulubione stacje radiowe", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS, STYLE_GRID, STYLE_GRID, favIcon))
                        items.add(browsableTabOrFolder(TAB_RECENT_RADIOS, "Ostatnio", "Ostatnio słuchane stacje", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS, STYLE_LIST, STYLE_LIST, recentIcon))
                        items.add(browsableTabOrFolder(TAB_ALL_RADIOS, "Radio", "Setki polskich stacji i kategorie", MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS, STYLE_LIST, STYLE_LIST, radioIcon))
                        items.add(browsableTabOrFolder(TAB_PODCASTS_ROOT, "Podcasty", "Ulubione • Ostatnio • Kategorie", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_LIST, STYLE_LIST, podIcon))
                    }
                    TAB_FAV_RADIOS -> {
                        FavoritesAndRecentsStore.getFavoriteRadios(this@PlaybackService).forEach { fav ->
                            val preset = Catalog.radios.firstOrNull { it.name.equals(fav.name, ignoreCase = true) }
                            if (preset != null) items.add(buildRadioPlayableItem(preset))
                            else if (fav.streamUrl.startsWith("http")) items.add(buildOnlineRadioPlayableItem(fav.name, fav.subtitle, fav.streamUrl, fav.artworkUrl))
                        }
                    }
                    TAB_RECENT_RADIOS -> {
                        FavoritesAndRecentsStore.getRecentRadios(this@PlaybackService).forEach { rec ->
                            val preset = Catalog.radios.firstOrNull { it.name.equals(rec.name, ignoreCase = true) }
                            if (preset != null) items.add(buildRadioPlayableItem(preset))
                            else if (rec.streamUrl.startsWith("http")) items.add(buildOnlineRadioPlayableItem(rec.name, rec.subtitle, rec.streamUrl, rec.artworkUrl))
                        }
                    }
                    TAB_ALL_RADIOS -> {
                        val topIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_TOP)
                        val radioIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RADIO)
                        OnlineCatalogRepository.radioCategories.forEachIndexed { idx, cat ->
                            items.add(browsableTabOrFolder("radio_cat:${cat.id}", cat.title, cat.subtitle, MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS, STYLE_GRID, STYLE_GRID, if (idx == 0) topIcon else radioIcon, "Katalogi Polskich Stacji Online"))
                        }
                        Catalog.radios.sortedBy { normalizePl(it.name.removePrefix("Radio ").trim()) }.forEach { r ->
                            items.add(buildRadioPlayableItem(r, groupTitle = "Polecane Stacje A–Z"))
                        }
                    }
                    TAB_PODCASTS_ROOT -> {
                        val favIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_STAR)
                        val recentIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_RECENT)
                        val catalogIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_CATALOG)
                        val favCount = FavoritesAndRecentsStore.getFavoritePodcastsList(this@PlaybackService).size
                        val savedCount = PodcastHistoryStore.getAll(this@PlaybackService).size
                        items.add(browsableTabOrFolder(POD_SUB_FAVORITES, "Ulubione", "Ulubione kanały podcastów ($favCount)", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_GRID, STYLE_LIST, favIcon))
                        items.add(browsableTabOrFolder(POD_SUB_RECENT, "Ostatnio", if (savedCount > 0) "Wznów słuchane odcinki ($savedCount)" else "Ostatnio słuchane odcinki", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_LIST, STYLE_LIST, recentIcon))
                        items.add(browsableTabOrFolder(POD_SUB_CATALOG, "Katalog", "Polskie rankingi i kategorie tematyczne", MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_LIST, STYLE_LIST, catalogIcon))
                    }
                    POD_SUB_FAVORITES -> FavoritesAndRecentsStore.getFavoritePodcastsList(this@PlaybackService).forEach { p -> items.add(buildPodcastChannelBrowsableItem(p)) }
                    POD_SUB_RECENT -> {
                        val savedList = PodcastHistoryStore.getAll(this@PlaybackService).take(25)
                        if (savedList.isNotEmpty()) {
                            savedList.forEachIndexed { idx, s ->
                                val min = (s.positionMs / 60000L).coerceAtLeast(1L)
                                val matchedPod = OnlineCatalogRepository.findPodcastByName(this@PlaybackService, s.podcastName)
                                val httpsArt = s.artworkUrl.ifBlank { matchedPod?.artworkUrl.orEmpty() }.takeIf { it.startsWith("https://") }
                                val cachedSavedBytes = if (httpsArt != null) OnlineArtworkCache.getCachedBytes(this@PlaybackService, httpsArt) else null
                                val meta = MediaMetadata.Builder()
                                    .setTitle(s.episodeTitle).setArtist(s.podcastName).setSubtitle("${s.podcastName} • ↺ od $min min")
                                    .setExtras(Bundle().apply { putBoolean("is_podcast", true) })
                                    .setIsBrowsable(false).setIsPlayable(true)
                                when {
                                    cachedSavedBytes != null -> {
                                        meta.setArtworkData(cachedSavedBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                        if (httpsArt != null) meta.setArtworkUri(Uri.parse(httpsArt))
                                    }
                                    httpsArt != null -> meta.setArtworkUri(Uri.parse(httpsArt))
                                    else -> {
                                        val art = matchedPod?.let { CarArtGenerator.getPodcastLogoBytes(it) }
                                            ?: CarArtGenerator.getPngBytes("HIST_${s.podcastName}", s.podcastName.take(8).uppercase(Locale.ROOT), "WZNÓW", "#1E293B", "#0F172A", s.accentHex)
                                        meta.setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                    }
                                }
                                items.add(MediaItem.Builder().setMediaId("saved:$idx").setMediaMetadata(meta.build()).build())
                            }
                        } else {
                            Catalog.podcasts.take(6).forEach { p -> items.add(buildPodcastChannelBrowsableItem(p)) }
                        }
                    }
                    POD_SUB_CATALOG -> {
                        val topIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_TOP)
                        val podIcon = CarArtGenerator.getTabIconPngBytes(CarArtGenerator.ICON_PODCAST)
                        OnlineCatalogRepository.podcastCategories.forEachIndexed { idx, cat ->
                            items.add(browsableTabOrFolder("pod_cat:${cat.id}", cat.title, cat.subtitle, MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS, STYLE_GRID, STYLE_LIST, if (idx == 0) topIcon else podIcon, "Polskie Podcasty — Kategorie"))
                        }
                    }
                }
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(items, page, pageSize)), params))
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val req = mediaItems.firstOrNull()
                if (req == null) {
                    val def = RadioCommander.prepareRadioStateForAuto(Catalog.radios.first())
                    return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(mutableListOf(def), 0, C.TIME_UNSET))
                }
                if (req.localConfiguration?.uri != null) {
                    return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex.coerceAtLeast(0), startPositionMs))
                }
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                serviceScope.launch {
                    val resolvedPair = resolveRequestedMediaItem(req)
                    mainHandler.post { updateFavoriteLayoutAndNotifyBrowsers() }
                    val safeStartPos = if (resolvedPair.second > 3000L) resolvedPair.second else C.TIME_UNSET
                    future.set(MediaSession.MediaItemsWithStartPosition(mutableListOf(resolvedPair.first), 0, safeStartPos))
                }
                return future
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
            ): ListenableFuture<MutableList<MediaItem>> {
                val req = mediaItems.firstOrNull()
                if (req == null) return Futures.immediateFuture(mutableListOf(RadioCommander.prepareRadioStateForAuto(Catalog.radios.first())))
                if (req.localConfiguration?.uri != null) return Futures.immediateFuture(mediaItems)
                val future = SettableFuture.create<MutableList<MediaItem>>()
                serviceScope.launch {
                    val resolvedPair = resolveRequestedMediaItem(req)
                    mainHandler.post { updateFavoriteLayoutAndNotifyBrowsers() }
                    future.set(mutableListOf(resolvedPair.first))
                }
                return future
            }

            override fun onSearch(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                val future = SettableFuture.create<LibraryResult<Void>>()
                serviceScope.launch {
                    val isCar = browser.packageName.lowercase(Locale.ROOT).let { it.contains("gearhead") || it.contains("car") }
                    val results = performAutoLibrarySearch(query, playablePodcastsForAppSearch = !isCar)
                    searchResultsCache.put(query.trim().lowercase(Locale.ROOT), results)
                    session.notifySearchResultChanged(browser, query, results.size, params)
                    future.set(LibraryResult.ofVoid(params))
                }
                return future
            }

            override fun onGetSearchResult(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                val key = query.trim().lowercase(Locale.ROOT)
                searchResultsCache.get(key)?.let { cached ->
                    return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(cached, page, pageSize)), params))
                }
                val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                serviceScope.launch {
                    val isCar = browser.packageName.lowercase(Locale.ROOT).let { it.contains("gearhead") || it.contains("car") }
                    val results = performAutoLibrarySearch(query, playablePodcastsForAppSearch = !isCar)
                    searchResultsCache.put(key, results)
                    future.set(LibraryResult.ofItemList(ImmutableList.copyOf(paginate(results, page, pageSize)), params))
                }
                return future
            }
        }

        mediaLibrarySession = MediaLibraryService.MediaLibrarySession.Builder(this, forwardingPlayer, callback)
            .setSessionActivity(openAppIntent)
            .build()

        RadioCommander.onAutoCatalogChanged = { mainHandler.post { updateFavoriteLayoutAndNotifyBrowsers() } }
    }

    private fun encodePodcastChannelToken(p: PodcastPreset): String {
        OnlineCatalogRepository.registerPodcast(p)
        return listOf(p.name, p.rssUrls.firstOrNull().orEmpty(), p.artworkUrl, p.itunesId)
            .joinToString("|") { URLEncoder.encode(it, "UTF-8") }
    }

    private fun decodePodcastChannelId(token: String): PodcastPreset {
        if (!token.contains("|")) {
            return OnlineCatalogRepository.findPodcastByName(this, token)
                ?: OnlineCatalogRepository.buildDynamicPodcastPreset(token, "Polski Podcast", "")
        }
        val parts = token.split("|")
        val name = URLDecoder.decode(parts.getOrNull(0).orEmpty(), "UTF-8").ifBlank { "Podcast" }
        val rss = URLDecoder.decode(parts.getOrNull(1).orEmpty(), "UTF-8")
        val art = URLDecoder.decode(parts.getOrNull(2).orEmpty(), "UTF-8")
        val id = URLDecoder.decode(parts.getOrNull(3).orEmpty(), "UTF-8")
        OnlineCatalogRepository.findPodcastByName(this, name)?.let { existing ->
            if (existing.rssUrls.isNotEmpty() || existing.itunesId.isNotBlank() || rss.isBlank()) return existing
        }
        return OnlineCatalogRepository.buildDynamicPodcastPreset(name, "Polski Podcast", rss, art, id).also {
            OnlineCatalogRepository.registerPodcast(it)
        }
    }

    private fun paginate(list: List<MediaItem>, page: Int, pageSize: Int): List<MediaItem> {
        if (pageSize <= 0) return list
        val from = (page.coerceAtLeast(0) * pageSize).coerceAtMost(list.size)
        val to = (from + pageSize).coerceAtMost(list.size)
        return list.subList(from, to)
    }

    private fun buildFavoriteCommandLayout(): List<CommandButton> {
        val isFav = RadioCommander.isCurrentItemFavorite(this)
        val starBtn = CommandButton.Builder()
            .setSessionCommand(SessionCommand(ACTION_TOGGLE_FAVORITE_AUTO, Bundle.EMPTY))
            .setDisplayName(if (isFav) "Usuń z Ulubionych" else "Dodaj do Ulubionych")
            .setIconResId(if (isFav) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off)
            .setEnabled(true)
            .build()
        return listOf(starBtn)
    }

    private fun updateFavoriteLayoutAndNotifyBrowsers() {
        val s = mediaLibrarySession ?: return
        runCatching {
            s.setCustomLayout(buildFavoriteCommandLayout())
            s.notifyChildrenChanged(TAB_FAV_RADIOS, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(TAB_RECENT_RADIOS, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(POD_SUB_FAVORITES, Int.MAX_VALUE, null)
            s.notifyChildrenChanged(POD_SUB_RECENT, Int.MAX_VALUE, null)
        }
    }

    private fun performAutoLibrarySearch(rawQuery: String, playablePodcastsForAppSearch: Boolean): List<MediaItem> {
        val q = rawQuery.trim()
        val norm = normalizePl(q)
        if (norm.isBlank()) return Catalog.radios.take(8).map { buildRadioPlayableItem(it, groupTitle = "Stacje radiowe") }
        val out = mutableListOf<MediaItem>()

        Catalog.radios.filter { r ->
            normalizePl(r.name).contains(norm) || normalizePl(r.subtitle).contains(norm) || r.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { out.add(buildRadioPlayableItem(it, groupTitle = "Stacje radiowe")) }

        RadioCommander.searchRadioBrowserStations(q, limit = 16).forEach { hit ->
            val exists = out.any { normalizePl(it.mediaMetadata.title?.toString()) == normalizePl(hit.name) }
            if (!exists) out.add(buildOnlineRadioPlayableItem(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl, groupTitle = "Stacje radiowe"))
        }

        Catalog.podcasts.filter { p ->
            normalizePl(p.name).contains(norm) || normalizePl(p.subtitle).contains(norm) || p.keywords.any { it.contains(norm) || norm.contains(it) }
        }.forEach { p -> out.add(buildPodcastChannelBrowsableItem(p, groupTitle = "Polskie Podcasty")) }

        OnlineCatalogRepository.searchItunesPodcastsOnline(q, limit = 16, strictPolishOnly = true).forEach { pod ->
            val exists = out.any { normalizePl(it.mediaMetadata.title?.toString()) == normalizePl(pod.name) }
            if (!exists) out.add(buildPodcastChannelBrowsableItem(pod, groupTitle = "Polskie Podcasty"))
        }

        OnlineArtworkCache.prefetchUrlsInBackground(this, out.mapNotNull { it.mediaMetadata.artworkUri?.toString() })
        return out.take(40)
    }

    private fun buildRadioPlayableItem(r: RadioPreset, groupTitle: String? = null): MediaItem {
        val art = CarArtGenerator.getRadioLogoBytes(r)
        val extras = Bundle().apply {
            putBoolean("is_podcast", false)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(r.name).setSubtitle(r.subtitle)
            .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .setExtras(extras).setIsBrowsable(false).setIsPlayable(true)
        return MediaItem.Builder().setMediaId("radio:${r.name}").setMediaMetadata(meta.build()).build()
    }

    private fun buildOnlineRadioPlayableItem(name: String, subtitle: String, streamUrl: String, artworkUrl: String = "", groupTitle: String? = null): MediaItem {
        val encName = URLEncoder.encode(name, "UTF-8")
        val encSub = URLEncoder.encode(subtitle, "UTF-8")
        val encUrl = URLEncoder.encode(streamUrl, "UTF-8")
        val encArt = URLEncoder.encode(artworkUrl, "UTF-8")
        val extras = Bundle().apply {
            putBoolean("is_podcast", false)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(name).setSubtitle(subtitle.ifBlank { "Polskie Radio Online" })
            .setExtras(extras).setIsBrowsable(false).setIsPlayable(true)
        val cachedBytes = OnlineArtworkCache.getCachedBytes(this, artworkUrl)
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

    private fun buildPodcastChannelBrowsableItem(p: PodcastPreset, groupTitle: String? = null): MediaItem {
        val extras = Bundle().apply {
            putBoolean("is_podcast", true)
            putInt(EXTRA_PLAYABLE_HINT, STYLE_LIST)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(p.name).setSubtitle(p.subtitle)
            .setIsBrowsable(true).setIsPlayable(false).setExtras(extras)
        val cachedBytes = OnlineArtworkCache.getCachedBytes(this, p.artworkUrl)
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

    private fun browsableTabOrFolder(id: String, title: String, sub: String, mediaType: Int, browsableChildStyle: Int, playableChildStyle: Int, artBytes: ByteArray, groupTitle: String? = null): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_BROWSABLE_HINT, browsableChildStyle)
            putInt(EXTRA_PLAYABLE_HINT, playableChildStyle)
            if (!groupTitle.isNullOrBlank()) putString(EXTRA_GROUP_TITLE_HINT, groupTitle)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(title).setSubtitle(sub).setMediaType(mediaType)
                    .setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .setIsBrowsable(true).setIsPlayable(false).setExtras(extras).build()
            )
            .build()
    }

    private suspend fun resolveRequestedMediaItem(req: MediaItem): Pair<MediaItem, Long> {
        val id = req.mediaId
        val searchQuery = req.requestMetadata.searchQuery
        return try {
            when {
                !searchQuery.isNullOrBlank() -> resolveVoiceSearchForAuto(searchQuery)
                id.startsWith("radio:") -> {
                    val name = id.removePrefix("radio:")
                    val preset = Catalog.radios.firstOrNull { it.name == name } ?: Catalog.radios.first()
                    withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(preset) to 0L }
                }
                id.startsWith("online_radio:") -> {
                    val parts = id.removePrefix("online_radio:").split(":::")
                    val name = URLDecoder.decode(parts.getOrNull(0).orEmpty(), "UTF-8").ifBlank { "Radio Online" }
                    val sub = if (parts.size >= 3) URLDecoder.decode(parts.getOrNull(1).orEmpty(), "UTF-8") else "Polskie Radio Online"
                    val streamUrl = URLDecoder.decode(parts.getOrNull(if (parts.size >= 3) 2 else parts.lastIndex).orEmpty(), "UTF-8")
                    val artUrl = if (parts.size >= 4) URLDecoder.decode(parts.getOrNull(3).orEmpty(), "UTF-8") else ""
                    if (streamUrl.startsWith("http")) RadioCommander.prepareOnlineRadioStateForAuto(name, sub, streamUrl, artUrl) to 0L
                    else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                id.startsWith("pod_latest:") -> {
                    val preset = decodePodcastChannelId(id.removePrefix("pod_latest:"))
                    val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                    if (eps.isNotEmpty()) RadioCommander.preparePodcastStateForAuto(preset, eps.first())
                    else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                id.startsWith("pod_ep:") -> {
                    val payload = id.removePrefix("pod_ep:")
                    val chanToken = payload.substringBefore(":::")
                    val epIdx = payload.substringAfter(":::", "0").toIntOrNull() ?: 0
                    val preset = decodePodcastChannelId(chanToken)
                    val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                    val ep = eps.getOrNull(epIdx) ?: eps.firstOrNull()
                    if (ep != null) RadioCommander.preparePodcastStateForAuto(preset, ep)
                    else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                id.startsWith("saved:") -> {
                    val idx = id.removePrefix("saved:").toIntOrNull() ?: 0
                    val s = PodcastHistoryStore.getAll(this@PlaybackService).getOrNull(idx)
                    if (s != null) {
                        val preset = OnlineCatalogRepository.findPodcastByName(this@PlaybackService, s.podcastName)
                            ?: OnlineCatalogRepository.buildDynamicPodcastPreset(s.podcastName, "Kontynuacja", "", s.artworkUrl)
                        RadioCommander.preparePodcastStateForAuto(preset, EpisodeItem(s.episodeTitle, s.audioUrl, artworkUrl = s.artworkUrl))
                    } else withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
                }
                else -> withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
            }
        } catch (_: Throwable) {
            withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
        }
    }

    private suspend fun resolveVoiceSearchForAuto(query: String): Pair<MediaItem, Long> {
        val norm = normalizePl(query)
        val cleanTarget = norm.replace("wlacz", "").replace("odtworz", "").replace("posluchaj", "").replace("podcast", "").replace("radio", "").trim().ifBlank { norm }

        if (norm.contains("podcast") || Catalog.podcasts.any { normalizePl(it.name).contains(cleanTarget) || it.keywords.any { k -> cleanTarget.contains(k) } }) {
            val knownPods = OnlineCatalogRepository.getAllKnownPodcastsMerged(this)
            val preset = knownPods.firstOrNull { p -> normalizePl(p.name).contains(cleanTarget) || p.keywords.any { cleanTarget.contains(it) } }
                ?: OnlineCatalogRepository.searchItunesPodcastsOnline(cleanTarget, limit = 3, strictPolishOnly = true).firstOrNull()
            if (preset != null) {
                val latestSaved = PodcastHistoryStore.getLatestForPodcast(this, preset.name)
                if (latestSaved != null) {
                    return RadioCommander.preparePodcastStateForAuto(
                        preset,
                        EpisodeItem(title = latestSaved.episodeTitle, audioUrl = latestSaved.audioUrl, artworkUrl = latestSaved.artworkUrl)
                    )
                }
                val eps = RadioCommander.fetchPodcastEpisodesList(preset)
                if (eps.isNotEmpty()) return RadioCommander.preparePodcastStateForAuto(preset, eps.first())
            }
        }

        Catalog.radios.firstOrNull { r -> normalizePl(r.name).contains(cleanTarget) || r.keywords.any { cleanTarget.contains(it) } }?.let { matched ->
            return withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(matched) to 0L }
        }

        val hits = RadioCommander.searchRadioBrowserStations(cleanTarget, limit = 5)
        if (hits.isNotEmpty()) {
            val best = hits.first()
            return RadioCommander.prepareOnlineRadioStateForAuto(best.name, best.subtitle, best.streamUrl, best.artworkUrl) to 0L
        }

        return withContext(Dispatchers.Main) { RadioCommander.prepareRadioStateForAuto(Catalog.radios.first()) to 0L }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaLibrarySession

    override fun onDestroy() {
        RadioCommander.onAutoCatalogChanged = null
        mediaLibrarySession?.run { release(); mediaLibrarySession = null }
        super.onDestroy()
    }
}

class VoiceGuardService : Service() {
    companion object {
        @Volatile var guardEnabled: Boolean = false
        @Volatile var guardSensitivity: Int = 3
        @Volatile private var sensitivityLoaded: Boolean = false

        private const val PREF_GUARD = "majster_prefs"
        private const val KEY_GUARD_SENSITIVITY = "voice_guard_sensitivity_v1"
        private const val BROADCAST_GUARD_CHANGED = "pl.majsterradio.VOICE_GUARD_CHANGED"

        fun getSensitivity(context: Context): Int {
            if (!sensitivityLoaded) {
                val saved = context.applicationContext
                    .getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE)
                    .getInt(KEY_GUARD_SENSITIVITY, 3)
                    .coerceIn(1, 5)
                guardSensitivity = saved
                sensitivityLoaded = true
            }
            return guardSensitivity
        }

        fun setSensitivity(context: Context, level: Int): Int {
            val clamped = level.coerceIn(1, 5)
            guardSensitivity = clamped
            sensitivityLoaded = true
            val app = context.applicationContext
            app.getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_GUARD_SENSITIVITY, clamped)
                .apply()
            if (guardEnabled) {
                RadioCommander.guardStatusText = "AKTYWNY (CZUŁOŚĆ $clamped/5) • POWIEDZ „JOI”"
            }
            runCatching { app.sendBroadcast(Intent(BROADCAST_GUARD_CHANGED).setPackage(app.packageName)) }
            RadioCommander.notifyUiState(app)
            return clamped
        }

        fun getSensitivityShortTitle(level: Int = guardSensitivity): String = when (level.coerceIn(1, 5)) {
            1 -> "Bardzo niska"
            2 -> "Niska"
            3 -> "Standardowa"
            4 -> "Wysoka"
            else -> "Maksymalna"
        }

        fun getSensitivityDescription(level: Int = guardSensitivity): String = when (level.coerceIn(1, 5)) {
            1 -> "Poziom 1/5 (Bardzo niska) — Głośne auto, nawiew lub autostrada. Ignoruje silny hałas tła."
            2 -> "Poziom 2/5 (Niska) — Jazda miejska i hałaśliwe otoczenie. Mniej fałszywych wybudzeń."
            3 -> "Poziom 3/5 (Standardowa) — Zbalansowany próg nasłuchu do codziennego użytku."
            4 -> "Poziom 4/5 (Wysoka) — Dom lub biuro. Wyłapuje spokojny głos z większej odległości."
            else -> "Poziom 5/5 (Maksymalna) — Cichy pokój lub noc. Reaguje nawet na ciche zawołanie „Joi”."
        }

        fun getWakeRmsDbThreshold(level: Int = guardSensitivity): Float = when (level.coerceIn(1, 5)) {
            1 -> 6.2f
            2 -> 5.1f
            3 -> 4.2f
            4 -> 3.1f
            else -> 2.2f
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var workerThread: Thread? = null
    @Volatile private var running = false

    override fun onCreate() {
        super.onCreate()
        RadioCommander.init(this)
        getSensitivity(this)
        val chId = "k2049_guard_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(chId, "Czuwanie Głosowe Joi K-2049", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notif: Notification = NotificationCompat.Builder(this, chId)
            .setContentTitle("K-2049 • Joi czuwa w tle")
            .setContentText("Powiedz „Joi” (np. „Joi, włącz Radio 357”) lub dotknij 1x słuchawkę")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(2049, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(2049, notif)
        }

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajsterRadio::JoiGuardLock").apply {
            acquire(10 * 60 * 60 * 1000L)
        }

        running = true
        guardEnabled = true
        syncGuardPrefsAndBroadcast(true)
        updateGuardUi("AKTYWNY (CZUŁOŚĆ $guardSensitivity/5) • POWIEDZ „JOI”")
        startStandbyLoop()
    }

    private fun syncGuardPrefsAndBroadcast(active: Boolean) {
        getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE).edit().putBoolean("voice_guard_active", active).apply()
        runCatching { sendBroadcast(Intent(BROADCAST_GUARD_CHANGED).setPackage(packageName)) }
    }

    private fun updateGuardUi(txt: String) {
        Handler(Looper.getMainLooper()).post {
            RadioCommander.guardStatusText = txt
            RadioCommander.onStateChanged?.invoke()
        }
    }

    private fun startStandbyLoop() {
        workerThread = Thread {
            val sr = 16000
            val frameSamples = 512
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
            val frame = ShortArray(frameSamples)
            var rollingFloor = 0.013f
            var activeSessionObservedSinceMs = 0L

            while (running && !Thread.currentThread().isInterrupted) {
                if (JoiAssistant.isSessionActive) {
                    val now = SystemClock.elapsedRealtime()
                    if (activeSessionObservedSinceMs == 0L) {
                        activeSessionObservedSinceMs = now
                    } else if (now - activeSessionObservedSinceMs > 15_000L) {
                        JoiAssistant.cancelActiveSession(applicationContext)
                        activeSessionObservedSinceMs = 0L
                    }
                    try { Thread.sleep(160) } catch (_: InterruptedException) { break }
                    continue
                }
                activeSessionObservedSinceMs = 0L

                val headsetActive = RadioCommander.isExternalHeadsetOutputConnected(applicationContext)
                val audioSource = if (headsetActive) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_COMMUNICATION

                val rec: AudioRecord? = try {
                    AudioRecord(audioSource, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
                } catch (_: Throwable) {
                    updateGuardUi("BRAK UPRAWNIEŃ MIKROFONU")
                    return@Thread
                }

                if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { rec?.release() }
                    try { Thread.sleep(650) } catch (_: InterruptedException) { break }
                    continue
                }

                val aec = if (!headsetActive) {
                    runCatching { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null }.getOrNull()
                } else null
                val ns = runCatching { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null }.getOrNull()

                var triggeredWake = false
                try {
                    rec.startRecording()
                    updateGuardUi("AKTYWNY (CZUŁOŚĆ $guardSensitivity/5) • POWIEDZ „JOI”")
                    var speechFrames = 0
                    while (running && !Thread.currentThread().isInterrupted && !JoiAssistant.isSessionActive) {
                        val n = rec.read(frame, 0, frameSamples)
                        if (n <= 0) continue

                        var sumSq = 0.0
                        var zeroCrossings = 0
                        var prevSample = frame.get(0).toInt()
                        for (i in 0 until n) {
                            val s = frame.get(i).toInt()
                            if ((s >= 0 && prevSample < 0) || (s < 0 && prevSample >= 0)) zeroCrossings++
                            prevSample = s
                            val v = s / 32768.0
                            sumSq += v * v
                        }
                        val rms = sqrt(sumSq / n).toFloat()
                        val zcrRatio = zeroCrossings.toFloat() / n.toFloat()

                        val sens = guardSensitivity.coerceIn(1, 5)
                        val floorMult = when (sens) {
                            1 -> 3.40f; 2 -> 2.90f; 3 -> 2.45f; 4 -> 1.95f; else -> 1.55f
                        }
                        val minThresh = when (sens) {
                            1 -> 0.045f; 2 -> 0.034f; 3 -> 0.024f; 4 -> 0.016f; else -> 0.011f
                        }
                        val maxThresh = when (sens) {
                            1 -> 0.130f; 2 -> 0.110f; 3 -> 0.095f; 4 -> 0.075f; else -> 0.060f
                        }
                        val requiredFrames = when {
                            sens <= 1 -> 4
                            sens >= 4 -> 2
                            else -> 3
                        }

                        val isPlausibleVoiceFreq = zcrRatio in 0.016f..0.40f
                        val triggerThreshold = (rollingFloor * floorMult).coerceIn(minThresh, maxThresh)

                        if (rms > triggerThreshold && isPlausibleVoiceFreq) {
                            speechFrames++
                            if (speechFrames >= requiredFrames) {
                                triggeredWake = true
                                break
                            }
                        } else {
                            if (speechFrames > 0) speechFrames--
                            if (rms < triggerThreshold * 1.15f) {
                                rollingFloor = (rollingFloor * 0.96f + rms * 0.04f).coerceIn(0.006f, 0.065f)
                            }
                        }
                    }
                    runCatching { rec.stop() }
                } catch (_: Throwable) {
                } finally {
                    runCatching { aec?.release() }
                    runCatching { ns?.release() }
                    runCatching { rec.release() }
                }

                if (triggeredWake && running && !JoiAssistant.isSessionActive) {
                    updateGuardUi("SPRAWDZAM HASŁO „JOI”...")
                    JoiAssistant.onBackgroundWakeDetected(applicationContext)
                    try { Thread.sleep(450) } catch (_: InterruptedException) { break }
                    while (running && JoiAssistant.isSessionActive) {
                        val now = SystemClock.elapsedRealtime()
                        if (activeSessionObservedSinceMs == 0L) activeSessionObservedSinceMs = now
                        if (now - activeSessionObservedSinceMs > 15_000L) {
                            JoiAssistant.cancelActiveSession(applicationContext)
                            activeSessionObservedSinceMs = 0L
                            break
                        }
                        try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                    }
                    activeSessionObservedSinceMs = 0L
                    try { Thread.sleep(350) } catch (_: InterruptedException) { break }
                }
            }
        }.apply { start() }
    }

    override fun onDestroy() {
        running = false
        guardEnabled = false
        syncGuardPrefsAndBroadcast(false)
        RadioCommander.guardStatusText = "WYŁ. • DYFUZJA 3D"
        workerThread?.interrupt()
        RadioCommander.setAudioDucked(false)
        RadioCommander.onStateChanged?.invoke()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
