package pl.majsterradio

import android.content.Context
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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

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

internal fun cleanHtmlDesc(raw: String?): String {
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
    val episodeKey: String = audioUrl,
    val isCompleted: Boolean = false
) {
    val updatedAtMs: Long get() = updatedAt

    val progressFraction: Float
        get() = when {
            isCompleted -> 1f
            durationMs > 0L -> (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            positionMs >= 10_000L -> 0.08f
            else -> 0f
        }

    val remainingMs: Long
        get() = if (isCompleted || durationMs <= 0L) 0L else (durationMs - positionMs).coerceAtLeast(0L)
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
        val curSlot = slots[currentIdx]
        val nextSlot1 = slots[(currentIdx + 1) % slots.size]
        val nextSlot2 = slots[(currentIdx + 2) % slots.size]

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
        memCache[url]?.let { return it }

        val persistentFile = getPersistentDiskFile(context, url)
        if (persistentFile.exists() && persistentFile.length() > 128L) {
            return runCatching {
                persistentFile.readBytes().also { if (memCache.size < 320) memCache[url] = it }
            }.getOrNull()
        }

        val legacyFile = getLegacyCacheFile(context, url)
        if (legacyFile.exists() && legacyFile.length() > 128L) {
            return runCatching {
                val bytes = legacyFile.readBytes()
                runCatching { persistentFile.writeBytes(bytes); legacyFile.delete() }
                if (memCache.size < 320) memCache[url] = bytes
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
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 2049/3.0").build()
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
                if (memCache.size < 320) memCache[url] = compressed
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
        podcastRegistry[preset.name.lowercase(Locale.ROOT)] = preset
        val norm = normalizePl(preset.name)
        if (norm.isNotBlank()) podcastRegistry[norm] = preset
    }

    fun findPodcastByName(context: Context, name: String): PodcastPreset? {
        if (name.isBlank()) return null
        val normTarget = normalizePl(name)

        Catalog.podcasts.firstOrNull {
            it.name.equals(name, ignoreCase = true) || normalizePl(it.name) == normTarget
        }?.let { return it }

        podcastRegistry[name.lowercase(Locale.ROOT)]?.let { return it }
        if (normTarget.isNotBlank()) {
            podcastRegistry[normTarget]?.let { return it }
        }

        FavoritesAndRecentsStore.getFavoritePodcastsList(context)
            .firstOrNull { it.name.equals(name, ignoreCase = true) || normalizePl(it.name) == normTarget }
            ?.let { registerPodcast(it); return it }

        for (cat in podcastCategories) {
            val cached = podcastMemCache[cat.id] ?: loadPodcastListFromPrefs(context, cat.id)
            cached.firstOrNull { it.name.equals(name, ignoreCase = true) || normalizePl(it.name) == normTarget }
                ?.let { registerPodcast(it); return it }
        }

        MajsterOfflineStore.getEntriesForPodcast(context, name).firstOrNull()?.let { off ->
            val built = buildDynamicPodcastPreset(
                name = off.podcastName.ifBlank { name },
                subtitle = "Podcast • Polska",
                rssUrl = off.rssUrl,
                artworkUrl = off.artworkUrl,
                itunesId = off.itunesId
            )
            registerPodcast(built)
            return built
        }

        return null
    }

    fun resolveOrBuildPodcastPreset(
        context: Context,
        podcastName: String,
        fallbackArtworkUrl: String = "",
        fallbackRssUrl: String = "",
        fallbackItunesId: String = ""
    ): PodcastPreset {
        findPodcastByName(context, podcastName)?.let { existing ->
            return if (existing.artworkUrl.isBlank() && fallbackArtworkUrl.isNotBlank()) {
                existing.copy(artworkUrl = fallbackArtworkUrl).also { registerPodcast(it) }
            } else {
                existing
            }
        }
        return buildDynamicPodcastPreset(
            name = podcastName.ifBlank { "Podcast" },
            subtitle = "Polski Podcast",
            rssUrl = fallbackRssUrl,
            artworkUrl = fallbackArtworkUrl,
            itunesId = fallbackItunesId
        ).also { registerPodcast(it) }
    }

    fun getAllKnownRadiosMerged(context: Context): List<OnlineRadioHit> {
        val out = LinkedHashMap<String, OnlineRadioHit>()
        Catalog.radios.forEach { r ->
            out[normalizePl(r.name)] = OnlineRadioHit(r.name, r.streamUrl, r.subtitle, r.artworkUrl, r.resolvedVariants())
        }
        FavoritesAndRecentsStore.getFavoriteRadios(context).forEach { fav ->
            val key = normalizePl(fav.name)
            if (fav.streamUrl.startsWith("http") && !out.containsKey(key)) {
                out[key] = OnlineRadioHit(fav.name, fav.streamUrl, fav.subtitle, fav.artworkUrl)
            }
        }
        val cachedTop = radioMemCache["r_top_pl"] ?: loadRadioListFromPrefs(context, "r_top_pl")
        cachedTop.forEach { hit ->
            val key = normalizePl(hit.name)
            if (!out.containsKey(key)) out[key] = hit
        }
        return out.values.toList()
    }

    fun getAllKnownPodcastsMerged(context: Context): List<PodcastPreset> {
        val out = LinkedHashMap<String, PodcastPreset>()
        Catalog.podcasts.forEach { p -> registerPodcast(p); out[normalizePl(p.name)] = p }
        FavoritesAndRecentsStore.getFavoritePodcastsList(context).forEach { p ->
            registerPodcast(p)
            val key = normalizePl(p.name)
            if (!out.containsKey(key)) out[key] = p
        }
        podcastRegistry.values.forEach { p ->
            val key = normalizePl(p.name)
            if (key.isNotBlank() && !out.containsKey(key)) out[key] = p
        }
        val cachedTop = podcastMemCache["p_top_pl"] ?: loadPodcastListFromPrefs(context, "p_top_pl")
        cachedTop.forEach { p ->
            registerPodcast(p)
            val key = normalizePl(p.name)
            if (!out.containsKey(key)) out[key] = p
        }
        return out.values.toList()
    }

    suspend fun getRadiosForCategory(context: Context, categoryId: String): List<OnlineRadioHit> {
        radioMemCache[categoryId]?.takeIf { it.isNotEmpty() }?.let { cached ->
            OnlineArtworkCache.prefetchUrlsInBackground(context, cached.take(36).map { it.artworkUrl })
            return cached
        }
        val prefs = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
        val savedAt = prefs.getLong("ts_$categoryId", 0L)
        val cachedDisk = loadRadioListFromPrefs(context, categoryId)
        if (cachedDisk.isNotEmpty() && System.currentTimeMillis() - savedAt < CACHE_TTL_MS) {
            radioMemCache[categoryId] = cachedDisk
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
            radioMemCache[categoryId] = merged
            saveRadioListToPrefs(context, categoryId, merged)
            OnlineArtworkCache.prefetchUrlsInBackground(context, merged.take(36).map { it.artworkUrl })
            return merged
        }
        return cachedDisk.ifEmpty {
            Catalog.radios.map { OnlineRadioHit(it.name, it.streamUrl, it.subtitle, it.artworkUrl, it.resolvedVariants()) }
        }
    }

    suspend fun getPodcastsForCategory(context: Context, categoryId: String): List<PodcastPreset> {
        podcastMemCache[categoryId]?.takeIf { it.size >= 4 }?.let { cached ->
            OnlineArtworkCache.prefetchUrlsInBackground(context, cached.take(36).map { it.artworkUrl })
            return cached
        }
        val prefs = context.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
        val savedAt = prefs.getLong("ts_$categoryId", 0L)
        val cachedDisk = loadPodcastListFromPrefs(context, categoryId)
        if (cachedDisk.size >= 4 && System.currentTimeMillis() - savedAt < CACHE_TTL_MS) {
            cachedDisk.forEach { registerPodcast(it) }
            podcastMemCache[categoryId] = cachedDisk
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
                    out[normalizePl(p.name)] = p
                }
                val terms = spec.queryOrTag.split("|").map { it.trim() }.filter { it.isNotBlank() }
                for (term in terms) {
                    val found = searchItunesPodcastsOnline(term, limit = 45, strictPolishOnly = true)
                    for (p in found) {
                        val key = normalizePl(p.name)
                        if (!out.containsKey(key)) out[key] = p
                    }
                    if (out.size >= 55) break
                }
                out.values.toList()
            }
        }

        if (fetched.isNotEmpty()) {
            fetched.forEach { registerPodcast(it) }
            podcastMemCache[categoryId] = fetched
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
            val req = Request.Builder().url(url).header("User-Agent", "2049/3.0").build()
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
            val req = Request.Builder().url(url).header("User-Agent", "2049/3.0").build()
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
            val req = Request.Builder().url(url).header("User-Agent", "2049/3.0").build()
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
                val req = Request.Builder().url(chartUrl).header("User-Agent", "2049/3.0").build()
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
                val req = Request.Builder().url("https://$host$path").header("User-Agent", "2049/3.0").build()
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

                val existing = grouped[groupKey]
                if (existing == null) {
                    grouped[groupKey] = MutableHit(cleanName, subtitle, favicon, mutableListOf(StreamVariant(labelBase, stream, kbps, codec)))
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
        val palette = accentPalette[(colorSeed and Int.MAX_VALUE) % accentPalette.size]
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

/**
 * Magazyn Ulubionych (BEZ LIMITU ilości stacji i podcastów) oraz Ostatnio słuchanych (dokładnie 10 stacji).
 * Udostępnia żywy nasłuch zmian dla MainActivity oraz PlaybackService.
 */
object FavoritesAndRecentsStore {
    private const val PREF_NAME = "majster_auto_fav_recents"
    private const val KEY_FAV_RADIOS_V2 = "fav_radios_v2"
    private const val KEY_FAV_PODCASTS_V2 = "fav_podcasts_v2"
    private const val KEY_RECENT_RADIOS_V2 = "recent_radios_v2"

    const val MAX_RECENT_RADIOS = 10

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = ConcurrentHashMap.newKeySet<() -> Unit>()

    private val defaultFavoriteRadioNames = listOf("Plus Warszawa", "Radio ZET", "Złote Przeboje", "Radio Eska", "Radio 357", "Radio Nowy Świat")
    private val defaultFavoritePodcastNames = listOf("Przemek Górczyk", "Astrofaza", "Dział Zagraniczny", "Didaskalia", "Radio Naukowe")

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    internal fun notifyStoreChanged() {
        mainHandler.post {
            for (l in listeners) {
                runCatching { l.invoke() }
            }
        }
    }

    private fun sameTitle(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        if (a.equals(b, ignoreCase = true)) return true
        val na = normalizePl(a)
        val nb = normalizePl(b)
        return na.isNotBlank() && na == nb
    }

    fun getFavoriteRadios(context: Context): List<SavedRadioItem> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_FAV_RADIOS_V2, null)
        if (raw != null) {
            return parseRadioItems(raw)
        }
        return defaultFavoriteRadioNames.mapNotNull { defName ->
            Catalog.radios.firstOrNull { sameTitle(it.name, defName) }?.let { r ->
                SavedRadioItem(r.name, r.subtitle, r.streamUrl, r.artworkUrl, true, System.currentTimeMillis())
            }
        }
    }

    fun isRadioFavorite(context: Context, radioName: String): Boolean {
        if (radioName.isBlank()) return false
        return getFavoriteRadios(context).any { sameTitle(it.name, radioName) }
    }

    fun isFavoriteRadio(context: Context, radioName: String): Boolean = isRadioFavorite(context, radioName)

    @Synchronized
    fun toggleFavoriteRadio(context: Context, name: String, subtitle: String = "", streamUrl: String = "", artworkUrl: String = ""): Boolean {
        val cleanName = name.trim()
        if (cleanName.isBlank()) return false

        val current = getFavoriteRadios(context).toMutableList()
        val idx = current.indexOfFirst { sameTitle(it.name, cleanName) }
        val nowFav = if (idx >= 0) {
            current.removeAt(idx)
            false
        } else {
            val preset = Catalog.radios.firstOrNull { sameTitle(it.name, cleanName) }
            val knownOnline = if (preset == null && streamUrl.isBlank()) {
                OnlineCatalogRepository.getAllKnownRadiosMerged(context).firstOrNull { sameTitle(it.name, cleanName) }
            } else null

            current.add(
                0,
                SavedRadioItem(
                    name = preset?.name ?: knownOnline?.name ?: cleanName,
                    subtitle = subtitle.ifBlank { preset?.subtitle ?: knownOnline?.subtitle ?: "Polskie Radio Online" },
                    streamUrl = streamUrl.ifBlank { preset?.streamUrl ?: knownOnline?.streamUrl.orEmpty() },
                    artworkUrl = artworkUrl.ifBlank { preset?.artworkUrl ?: knownOnline?.artworkUrl.orEmpty() },
                    isCatalogPreset = preset != null,
                    timestamp = System.currentTimeMillis()
                )
            )
            true
        }
        // Brak jakiegokolwiek limitu .take(...) — nielimitowana lista Ulubionych stacji
        saveRadioItems(context, KEY_FAV_RADIOS_V2, current)
        notifyStoreChanged()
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
                    val catMatch = Catalog.podcasts.firstOrNull { sameTitle(it.name, name) }
                    if (catMatch != null) {
                        out.add(catMatch)
                    } else {
                        out.add(
                            OnlineCatalogRepository.buildDynamicPodcastPreset(
                                name = name,
                                subtitle = o.optString("subtitle").ifBlank { "Ulubiony podcast" },
                                rssUrl = o.optString("rssUrl"),
                                artworkUrl = o.optString("artworkUrl"),
                                itunesId = o.optString("itunesId"),
                                colorSeed = i
                            )
                        )
                    }
                }
            } catch (_: Exception) {}
            return out
        }
        return defaultFavoritePodcastNames.mapNotNull { defName ->
            Catalog.podcasts.firstOrNull { sameTitle(it.name, defName) }
        }
    }

    fun getFavoritePodcasts(context: Context): List<PodcastPreset> = getFavoritePodcastsList(context)

    fun isPodcastFavorite(context: Context, podcastName: String): Boolean {
        if (podcastName.isBlank()) return false
        return getFavoritePodcastsList(context).any { sameTitle(it.name, podcastName) }
    }

    fun isFavoritePodcast(context: Context, podcastName: String): Boolean = isPodcastFavorite(context, podcastName)

    @Synchronized
    fun toggleFavoritePodcast(context: Context, preset: PodcastPreset): Boolean {
        OnlineCatalogRepository.registerPodcast(preset)
        val current = getFavoritePodcastsList(context).toMutableList()
        val idx = current.indexOfFirst { sameTitle(it.name, preset.name) }
        val nowFav = if (idx >= 0) {
            current.removeAt(idx)
            false
        } else {
            current.add(0, preset)
            true
        }
        // Brak limitu .take(...) — nielimitowana lista Ulubionych podcastów
        val arr = JSONArray()
        current.forEach { p ->
            arr.put(JSONObject().apply {
                put("name", p.name)
                put("subtitle", p.subtitle)
                put("rssUrl", p.rssUrls.firstOrNull().orEmpty())
                put("artworkUrl", p.artworkUrl)
                put("itunesId", p.itunesId)
            })
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FAV_PODCASTS_V2, arr.toString())
            .apply()
        notifyStoreChanged()
        return nowFav
    }

    @Synchronized
    fun recordRecentRadio(
        context: Context,
        name: String,
        subtitle: String,
        streamUrl: String,
        artworkUrl: String = "",
        isCatalogPreset: Boolean = false
    ) {
        val cleanName = name.trim()
        if (cleanName.isBlank()) return
        val current = getRecentRadiosRaw(context).toMutableList()
        current.removeAll { sameTitle(it.name, cleanName) }
        current.add(
            0,
            SavedRadioItem(
                name = cleanName,
                subtitle = subtitle,
                streamUrl = streamUrl,
                artworkUrl = artworkUrl,
                isCatalogPreset = isCatalogPreset,
                timestamp = System.currentTimeMillis()
            )
        )
        saveRadioItems(context, KEY_RECENT_RADIOS_V2, current.take(MAX_RECENT_RADIOS))
        notifyStoreChanged()
    }

    fun getRecentRadios(context: Context): List<SavedRadioItem> {
        val saved = getRecentRadiosRaw(context)
        if (saved.isNotEmpty()) return saved.take(MAX_RECENT_RADIOS)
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
                put("name", r.name)
                put("subtitle", r.subtitle)
                put("streamUrl", r.streamUrl)
                put("artworkUrl", r.artworkUrl)
                put("isCatalogPreset", r.isCatalogPreset)
                put("timestamp", r.timestamp)
            })
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }
}

/**
 * Historia postępu odcinków podcastów:
 * - pamięta stany wznowienia i oznaczenia „✓ Ukończono” do 500 odcinków w głąb kanałów,
 * - dla widoku „↺ Ostatnio” wystawia dokładnie 10 ostatnio uruchamianych odcinków,
 * - rejestruje start odcinka od pierwszej sekundy (recordEpisodeStarted), bez czekania 4 s.
 */
object PodcastHistoryStore {
    private const val PREF_NAME = "k2049_podcast_history"
    private const val KEY_JSON = "saved_episodes_v2"
    private const val MAX_HISTORY_ITEMS = 500
    const val MAX_RECENT_PODCASTS = 10

    @Volatile private var memCachedList: List<SavedProgress>? = null

    fun isPositionConsideredCompleted(positionMs: Long, durationMs: Long): Boolean {
        if (durationMs <= 0L || positionMs <= 0L) return false
        val ratio = positionMs.toDouble() / durationMs.toDouble()
        val remaining = durationMs - positionMs
        return ratio >= 0.95 || (durationMs >= 90_000L && remaining <= 30_000L)
    }

    /**
     * Wywoływane natychmiast w chwili włączenia odcinka podcastu:
     * od razu przesuwa odcinek na 1. miejsce w „↺ Ostatnio” z zachowaniem dotychczasowego postępu.
     */
    @Synchronized
    fun recordEpisodeStarted(
        context: Context,
        podcastName: String,
        ep: EpisodeItem,
        accentHex: String = "#FF8A00",
        fallbackArtworkUrl: String = ""
    ) {
        if (ep.audioUrl.isBlank()) return
        val existing = getAll(context).toMutableList()
        val prev = existing.firstOrNull {
            it.audioUrl == ep.audioUrl || (ep.title.isNotBlank() && it.episodeTitle == ep.title)
        }
        val prevWasDone = prev?.isCompleted == true
        val startPos = if (prev != null && !prevWasDone) prev.positionMs else 0L
        val dur = when {
            ep.durationMs > 0L -> ep.durationMs
            (prev?.durationMs ?: 0L) > 0L -> prev!!.durationMs
            else -> 0L
        }

        val updated = SavedProgress(
            audioUrl = ep.audioUrl,
            podcastName = podcastName,
            episodeTitle = ep.title,
            positionMs = startPos,
            durationMs = dur,
            accentHex = accentHex,
            updatedAt = System.currentTimeMillis(),
            artworkUrl = ep.artworkUrl.ifBlank { fallbackArtworkUrl.ifBlank { prev?.artworkUrl.orEmpty() } },
            isCompleted = false
        )

        existing.removeAll {
            it.audioUrl == updated.audioUrl ||
                (updated.episodeTitle.isNotBlank() && it.episodeTitle == updated.episodeTitle)
        }
        existing.add(0, updated)
        persistList(context, existing)
        FavoritesAndRecentsStore.notifyStoreChanged()
    }

    @Synchronized
    fun save(context: Context, item: SavedProgress) {
        if (!item.isCompleted && item.positionMs < 2000L) return
        val existing = getAll(context).toMutableList()
        val prev = existing.firstOrNull {
            it.audioUrl == item.audioUrl || (item.episodeTitle.isNotBlank() && it.episodeTitle == item.episodeTitle)
        }
        val effectiveDuration = if (item.durationMs > 0L) item.durationMs else (prev?.durationMs ?: 0L)
        val autoCompleted = item.isCompleted || isPositionConsideredCompleted(item.positionMs, effectiveDuration)
        val finalPos = if (autoCompleted && effectiveDuration > 0L) {
            max(item.positionMs, effectiveDuration)
        } else {
            item.positionMs
        }

        val wasHead = existing.firstOrNull()?.audioUrl == item.audioUrl
        val normalizedItem = item.copy(
            positionMs = finalPos,
            durationMs = effectiveDuration,
            artworkUrl = item.artworkUrl.ifBlank { prev?.artworkUrl.orEmpty() },
            isCompleted = autoCompleted,
            updatedAt = System.currentTimeMillis()
        )

        existing.removeAll {
            it.audioUrl == normalizedItem.audioUrl ||
                (normalizedItem.episodeTitle.isNotBlank() && it.episodeTitle == normalizedItem.episodeTitle)
        }
        existing.add(0, normalizedItem)
        persistList(context, existing)
        if (!wasHead || prev?.isCompleted != autoCompleted) {
            FavoritesAndRecentsStore.notifyStoreChanged()
        }
    }

    @Synchronized
    fun markEpisodeCompleted(
        context: Context,
        podcastName: String,
        ep: EpisodeItem,
        accentHex: String = "#34D399",
        fallbackArtworkUrl: String = ""
    ) {
        val existing = getAll(context).toMutableList()
        val prev = existing.firstOrNull {
            it.audioUrl == ep.audioUrl || (ep.title.isNotBlank() && it.episodeTitle == ep.title)
        }
        val dur = when {
            ep.durationMs > 0L -> ep.durationMs
            (prev?.durationMs ?: 0L) > 0L -> prev!!.durationMs
            else -> max(prev?.positionMs ?: 0L, 60_000L)
        }
        val completedItem = SavedProgress(
            audioUrl = ep.audioUrl,
            podcastName = podcastName,
            episodeTitle = ep.title,
            positionMs = dur,
            durationMs = dur,
            accentHex = accentHex,
            updatedAt = System.currentTimeMillis(),
            artworkUrl = ep.artworkUrl.ifBlank { fallbackArtworkUrl.ifBlank { prev?.artworkUrl.orEmpty() } },
            isCompleted = true
        )
        existing.removeAll {
            it.audioUrl == ep.audioUrl || (ep.title.isNotBlank() && it.episodeTitle == ep.title)
        }
        existing.add(0, completedItem)
        persistList(context, existing)
        FavoritesAndRecentsStore.notifyStoreChanged()
    }

    @Synchronized
    fun markEpisodeUnplayed(context: Context, audioUrl: String, episodeTitle: String = "") {
        val existing = getAll(context).toMutableList()
        val changed = existing.removeAll {
            (audioUrl.isNotBlank() && it.audioUrl == audioUrl) ||
                (episodeTitle.isNotBlank() && it.episodeTitle == episodeTitle)
        }
        if (changed) {
            persistList(context, existing)
            FavoritesAndRecentsStore.notifyStoreChanged()
        }
    }

    @Synchronized
    fun toggleEpisodeCompleted(
        context: Context,
        podcastName: String,
        ep: EpisodeItem,
        accentHex: String = "#34D399",
        fallbackArtworkUrl: String = ""
    ): Boolean {
        return if (isEpisodeCompleted(context, ep.audioUrl, ep.title)) {
            markEpisodeUnplayed(context, ep.audioUrl, ep.title)
            false
        } else {
            markEpisodeCompleted(context, podcastName, ep, accentHex, fallbackArtworkUrl)
            true
        }
    }

    /**
     * Zwraca dokładnie 10 ostatnio słuchanych odcinków dla zakładki „↺ Ostatnio” (telefon + Android Auto).
     */
    fun getRecentEpisodes(context: Context, limit: Int = MAX_RECENT_PODCASTS): List<SavedProgress> =
        getAll(context).take(limit.coerceAtLeast(1))

    fun getForUrl(context: Context, audioUrl: String): SavedProgress? {
        if (audioUrl.isBlank()) return null
        return getAll(context).firstOrNull { it.audioUrl == audioUrl }
    }

    fun getForEpisode(context: Context, audioUrl: String, episodeTitle: String = ""): SavedProgress? {
        val all = getAll(context)
        if (audioUrl.isNotBlank()) {
            all.firstOrNull { it.audioUrl == audioUrl }?.let { return it }
        }
        if (episodeTitle.isNotBlank()) {
            val normTitle = normalizePl(episodeTitle)
            if (normTitle.length >= 5) {
                all.firstOrNull { normalizePl(it.episodeTitle) == normTitle }?.let { return it }
            }
        }
        return null
    }

    fun isEpisodeCompleted(context: Context, audioUrl: String, episodeTitle: String = ""): Boolean {
        val saved = getForEpisode(context, audioUrl, episodeTitle) ?: return false
        return saved.isCompleted || isPositionConsideredCompleted(saved.positionMs, saved.durationMs)
    }

    fun getLatestForPodcast(context: Context, podcastName: String): SavedProgress? {
        val targetNorm = normalizePl(podcastName)
        if (targetNorm.isBlank()) return null
        return getAll(context).firstOrNull { saved ->
            val savedNorm = normalizePl(saved.podcastName)
            val completed = saved.isCompleted || isPositionConsideredCompleted(saved.positionMs, saved.durationMs)
            !completed && saved.positionMs >= 5_000L &&
                (savedNorm == targetNorm || savedNorm.contains(targetNorm) || targetNorm.contains(savedNorm))
        }
    }

    fun formatRemainingTimePl(remainingMs: Long): String {
        val totalMins = (remainingMs / 60_000L).coerceAtLeast(1L)
        val hours = totalMins / 60L
        val mins = totalMins % 60L
        return if (hours > 0L) {
            if (mins > 0L) "pozostało: $hours godz. $mins min" else "pozostało: $hours godz."
        } else {
            "pozostało: $mins min"
        }
    }

    @Synchronized
    fun getAll(context: Context): List<SavedProgress> {
        memCachedList?.let { return it }
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_JSON, null)
        if (raw.isNullOrBlank()) {
            memCachedList = emptyList()
            return emptyList()
        }
        val out = mutableListOf<SavedProgress>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val pos = o.optLong("positionMs", 0L)
                val dur = o.optLong("durationMs", 0L)
                val storedDone = o.optBoolean("isCompleted", false)
                out.add(SavedProgress(
                    audioUrl = o.optString("audioUrl"),
                    podcastName = o.optString("podcastName"),
                    episodeTitle = o.optString("episodeTitle"),
                    positionMs = pos,
                    durationMs = dur,
                    accentHex = o.optString("accentHex", "#FF8A00"),
                    updatedAt = o.optLong("updatedAt", 0L),
                    artworkUrl = o.optString("artworkUrl", ""),
                    isCompleted = storedDone || isPositionConsideredCompleted(pos, dur)
                ))
            }
        } catch (_: Exception) {}
        val sorted = out.sortedByDescending { it.updatedAt }
        memCachedList = sorted
        return sorted
    }

    private fun persistList(context: Context, list: List<SavedProgress>) {
        val trimmed = list.sortedByDescending { it.updatedAt }.take(MAX_HISTORY_ITEMS)
        memCachedList = trimmed
        val arr = JSONArray()
        trimmed.forEach { s ->
            arr.put(JSONObject().apply {
                put("audioUrl", s.audioUrl)
                put("podcastName", s.podcastName)
                put("episodeTitle", s.episodeTitle)
                put("positionMs", s.positionMs)
                put("durationMs", s.durationMs)
                put("accentHex", s.accentHex)
                put("updatedAt", s.updatedAt)
                put("artworkUrl", s.artworkUrl)
                put("isCompleted", s.isCompleted)
            })
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, arr.toString())
            .apply()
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
    const val ICON_OFFLINE = "ICON_OFFLINE"

    fun getTabIconPngBytes(iconType: String): ByteArray {
        val cacheKey = "TAB_ICON_V5_$iconType"
        cache[cacheKey]?.let { return it }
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
            ICON_OFFLINE -> {
                c.drawLine(f * 0.5f, f * 0.20f, f * 0.5f, f * 0.64f, stroke)
                c.drawLine(f * 0.32f, f * 0.47f, f * 0.5f, f * 0.66f, stroke)
                c.drawLine(f * 0.68f, f * 0.47f, f * 0.5f, f * 0.66f, stroke)
                c.drawLine(f * 0.22f, f * 0.80f, f * 0.78f, f * 0.80f, stroke)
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
        return bos.toByteArray().also { cache[cacheKey] = it }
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
        val acc = accents[(name.hashCode() and Int.MAX_VALUE) % accents.size]
        return getPngBytes("ONLINE_R_V4_$name", top, bot, "#1E293B", "#0F172A", acc)
    }

    fun getPngBytes(key: String, top: String, bot: String, bg1Hex: String, bg2Hex: String, accentHex: String): ByteArray {
        cache[key]?.let { return it }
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
        return bos.toByteArray().also { cache[key] = it }
    }
}
