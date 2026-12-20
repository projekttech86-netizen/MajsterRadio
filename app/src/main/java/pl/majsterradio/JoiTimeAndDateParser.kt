package pl.majsterradio

import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Wynik parsowania komendy przewijania czasu w podcaście (Joi 3.0).
 */
sealed class JoiSeekCommand {
    /** Skok do konkretnego punktu na osi czasu (np. „przewiń do 5 minuty”, „od 1 godziny 15 minut”). */
    data class AbsoluteMs(val positionMs: Long, val spokenLabel: String) : JoiSeekCommand()

    /** Skok do ułamka długości odcinka (np. „od połowy odcinka”, „na trzy czwarte”, „na końcówkę”). */
    data class FractionOfDuration(val fraction: Float, val spokenLabel: String) : JoiSeekCommand()

    /** Przeskok względny +/- (np. „cofnij o 45 sekund”, „przewiń o 2 minuty do przodu”). */
    data class RelativeDeltaMs(val deltaMs: Long, val spokenLabel: String) : JoiSeekCommand()
}

/**
 * Przedział dat [startMs..endMs] wyznaczony z polskiej wypowiedzi użytkownika.
 */
data class JoiDateRange(
    val startMs: Long,
    val endMs: Long,
    val spokenLabel: String
)

/**
 * Polski parser czasu, przewijania, prędkości, wyłącznika snu, liczebników słownych (głównych i porządkowych)
 * oraz pojedynczych dat i dowolnych okresów dla asystentki Joi 3.0.
 */
object JoiTimeAndDateParser {

    private val volumeCollisionWords = listOf(
        "glos", "scisz", "ciszej", "podglos", "glosniej", "wycisz", "odcisz"
    )

    private val unitsMap: Map<String, Int> = mapOf(
        "zero" to 0,
        "jeden" to 1, "jedna" to 1, "jedno" to 1, "jednego" to 1, "jednej" to 1,
        "pierwszy" to 1, "pierwsza" to 1, "pierwsze" to 1, "pierwszego" to 1, "pierwszej" to 1,
        "dwa" to 2, "dwie" to 2, "dwoch" to 2, "dwoma" to 2,
        "drugi" to 2, "druga" to 2, "drugie" to 2, "drugiego" to 2, "drugiej" to 2,
        "trzy" to 3, "trzech" to 3, "trzema" to 3,
        "trzeci" to 3, "trzecia" to 3, "trzecie" to 3, "trzeciego" to 3, "trzeciej" to 3,
        "cztery" to 4, "czterech" to 4,
        "czwarty" to 4, "czwarta" to 4, "czwarte" to 4, "czwartego" to 4, "czwartej" to 4,
        "piec" to 5, "pieciu" to 5,
        "piaty" to 5, "piata" to 5, "piate" to 5, "piatego" to 5, "piatej" to 5,
        "szesc" to 6, "szesciu" to 6,
        "szosty" to 6, "szosta" to 6, "szoste" to 6, "szostego" to 6, "szostej" to 6,
        "siedem" to 7, "siedmiu" to 7,
        "siodmy" to 7, "siodma" to 7, "siodme" to 7, "siodmego" to 7, "siodmej" to 7,
        "osiem" to 8, "osmiu" to 8,
        "osmy" to 8, "osma" to 8, "osme" to 8, "osmego" to 8, "osmej" to 8,
        "dziewiec" to 9, "dziewieciu" to 9,
        "dziewiaty" to 9, "dziewiata" to 9, "dziewiate" to 9, "dziewiatego" to 9, "dziewiatej" to 9,
        "dziesiec" to 10, "dziesieciu" to 10,
        "dziesiaty" to 10, "dziesiata" to 10, "dziesiatego" to 10, "dziesiatej" to 10,
        "jedenascie" to 11, "jedenastu" to 11, "jedenasty" to 11, "jedenastej" to 11,
        "dwanascie" to 12, "dwunastu" to 12, "dwunasty" to 12, "dwunastej" to 12,
        "trzynascie" to 13, "trzynastu" to 13, "trzynasty" to 13, "trzynastej" to 13,
        "czternascie" to 14, "czternastu" to 14, "czternasty" to 14, "czternastej" to 14,
        "pietnascie" to 15, "pietnastu" to 15, "pietnasty" to 15, "pietnastej" to 15,
        "szesnascie" to 16, "szesnastu" to 16, "szesnasty" to 16, "szesnastej" to 16,
        "siedemnascie" to 17, "siedemnastu" to 17, "siedemnasty" to 17, "siedemnastej" to 17,
        "osiemnascie" to 18, "osiemnastu" to 18, "osiemnasty" to 18, "osiemnastej" to 18,
        "dziewietnascie" to 19, "dziewietnastu" to 19, "dziewietnasty" to 19, "dziewietnastej" to 19
    )

    private val tensMap: Map<String, Int> = mapOf(
        "dwadziescia" to 20, "dwudziesty" to 20, "dwudziesta" to 20, "dwudziestego" to 20, "dwudziestej" to 20, "dwudziestu" to 20,
        "trzydziesci" to 30, "trzydziesty" to 30, "trzydziesta" to 30, "trzydziestego" to 30, "trzydziestej" to 30, "trzydziestu" to 30,
        "czterdziesci" to 40, "czterdziesty" to 40, "czterdziesta" to 40, "czterdziestego" to 40, "czterdziestej" to 40, "czterdziestu" to 40,
        "piecdziesiat" to 50, "piecdziesiaty" to 50, "piecdziesiata" to 50, "piecdziesiatego" to 50, "piecdziesiatej" to 50, "piecdziesieciu" to 50,
        "szescdziesiat" to 60, "szescdziesiaty" to 60, "szescdziesiatej" to 60, "szescdziesieciu" to 60,
        "siedemdziesiat" to 70, "siedemdziesiaty" to 70, "siedemdziesiatej" to 70, "siedemdziesieciu" to 70,
        "osiemdziesiat" to 80, "osiemdziesiaty" to 80, "osiemdziesiatej" to 80, "osiemdziesieciu" to 80,
        "dziewiecdziesiat" to 90, "dziewiecdziesiaty" to 90, "dziewiecdziesiatej" to 90, "dziewiecdziesieciu" to 90
    )

    private val hundredsMap: Map<String, Int> = mapOf(
        "sto" to 100, "setny" to 100, "setnego" to 100, "stu" to 100,
        "dwiescie" to 200, "dwusetny" to 200, "dwustu" to 200,
        "trzysta" to 300, "trzysetny" to 300, "trzystu" to 300,
        "czterysta" to 400, "czterystu" to 400,
        "piecset" to 500, "pieciuset" to 500,
        "szescset" to 600, "siedemset" to 700, "osiemset" to 800, "dziewiecset" to 900
    )

    private val monthStems: List<Pair<String, Int>> = listOf(
        "stycz" to Calendar.JANUARY,
        "lut" to Calendar.FEBRUARY,
        "marz" to Calendar.MARCH,
        "marc" to Calendar.MARCH,
        "kwiet" to Calendar.APRIL,
        "kwiec" to Calendar.APRIL,
        "maj" to Calendar.MAY,
        "czerw" to Calendar.JUNE,
        "lip" to Calendar.JULY,
        "sierp" to Calendar.AUGUST,
        "wrzes" to Calendar.SEPTEMBER,
        "pazdzier" to Calendar.OCTOBER,
        "listop" to Calendar.NOVEMBER,
        "grudz" to Calendar.DECEMBER
    )

    private val monthGenitiveNames = arrayOf(
        "stycznia", "lutego", "marca", "kwietnia", "maja", "czerwca",
        "lipca", "sierpnia", "września", "października", "listopada", "grudnia"
    )

    fun fold(raw: String): String {
        val lower = raw.lowercase(Locale("pl", "PL"))
            .replace('ł', 'l').replace('ą', 'a').replace('ć', 'c')
            .replace('ę', 'e').replace('ń', 'n').replace('ó', 'o')
            .replace('ś', 's').replace('ź', 'z').replace('ż', 'z')
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
            .replace("\\p{InCombiningDiacriticalMarks}+".toRegex(), "")
        return decomposed
            .replace("[^a-z0-9:.,%/-]+".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()
    }

    /**
     * Zamienia polskie liczebniki słowne (np. „czterdziesty piąty”, „sto dwadzieścia”) lub cyfry na Int.
     */
    fun parseSpokenInt(rawText: String): Int? {
        val f = fold(rawText)
        Regex("\\b(\\d{1,4})\\b").find(f)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        val tokens = f.split(" ")
        var current = 0
        var matched = false
        for (tok in tokens) {
            val h = hundredsMap[tok]
            val t = tensMap[tok]
            val u = unitsMap[tok]
            when {
                h != null -> { current += h; matched = true }
                t != null -> { current += t; matched = true }
                u != null -> { current += u; matched = true }
                matched -> break
            }
        }
        return if (matched) current else null
    }

    /**
     * Wyciąga numer odcinka (cyfrowo lub słownie, np. „odcinek 120”, „czterdziesty piąty odcinek”, „nr 300”).
     */
    fun parseEpisodeNumber(rawText: String): Int? {
        val f = fold(rawText)
        if (f.contains("godz") || f.contains("min") || f.contains("sek")) return null

        Regex("(?:odcinek|odcinka|odc|numer|nr|#)\\s*(\\d{1,4})\\b").find(f)
            ?.groupValues?.get(1)?.toIntOrNull()?.let { return it }

        if (f.contains("odcinek") || f.contains("numer")) {
            val after = when {
                f.contains("numer ") -> f.substringAfter("numer ")
                else -> f.substringAfter("odcinek ")
            }
            parseSpokenInt(after)?.takeIf { it in 1..2500 }?.let { return it }

            val before = f.substringBefore(" odcinek").trim()
            val tailWords = before.split(" ").takeLast(3).joinToString(" ")
            parseSpokenInt(tailWords)?.takeIf { it in 1..2500 }?.let { return it }
        }
        return null
    }

    /**
     * Parsuje pełen zakres komend przewijania podcastu:
     * - ułamki odcinka („od połowy odcinka”, „na środek”, „na ćwierć”, „na trzy czwarte”, „na końcówkę”, „od początku”),
     * - konkretny punkt czasu („przewiń do 5 minuty”, „do 1 godziny 15 minut”, „ustaw na 12:30”, „od 30 sekundy”),
     * - przeskok względny („cofnij o 45 sekund”, „przewiń o 2 minuty i 30 sekund”, „cofnij kawałek”).
     */
    fun parseSeekCommand(rawText: String): JoiSeekCommand? {
        val f = fold(rawText)
        if (f.isBlank() || volumeCollisionWords.any { f.contains(it) }) return null
        if (f.contains("wylacz za ") || f.contains("uspij ") || f.contains("timer")) return null

        // 1. Początek / od zera
        if (f.contains("na poczatek") || f.contains("od poczatku") || f.contains("od zera") || f.contains("od nowa")) {
            return JoiSeekCommand.AbsoluteMs(0L, "początku odcinka")
        }

        // 2. Ułamki długości odcinka („od połowy odcinka”, „w połowie”, „na środek”, „trzy czwarte”, „końcówka”)
        val mentionsHalf = f.contains("od polowy") || f.contains("do polowy") || f.contains("w polowie") ||
            f.contains("na polowe") || f.contains("polowe odcinka") || f.contains("polowa odcinka") ||
            f.contains("na srodek") || f.contains("od srodka") || f.contains("w srodku odcinka")
        if (mentionsHalf && !f.contains("pol godziny") && !f.contains("pol minuty")) {
            return JoiSeekCommand.FractionOfDuration(0.50f, "połowy odcinka")
        }
        if (f.contains("trzy czwarte") || f.contains("trzech czwartych")) {
            return JoiSeekCommand.FractionOfDuration(0.75f, "trzech czwartych odcinka")
        }
        if ((f.contains("cwierc odcinka") || f.contains("jedna czwarta") || f.contains("jednej czwartej")) &&
            !f.contains("kwadrans")
        ) {
            return JoiSeekCommand.FractionOfDuration(0.25f, "jednej czwartej odcinka")
        }
        if (f.contains("na koncowke") || f.contains("pod koniec odcinka") || f.contains("do koncowki")) {
            return JoiSeekCommand.FractionOfDuration(0.90f, "końcówki odcinka")
        }

        val isBackward = f.contains("cofnij") || f.contains("do tylu") || f.contains("wstecz") || f.contains("wroc o ")
        val isExplicitRelative = isBackward ||
            Regex("\\b(przewin|przeskocz|skocz|idz|posun|pchnij)\\s+o\\b").containsMatchIn(f) ||
            f.contains("do przodu") || f.contains("dalej o ")

        val isExplicitAbsolute = !isExplicitRelative && (
            Regex("\\b(przewin|przeskocz|skocz|ustaw|idz|wlacz|pusc|zacznij|odtworz)\\s+(do|na|od|w)\\b").containsMatchIn(f) ||
                f.startsWith("do ") || f.startsWith("od ") || f.startsWith("na ")
            )

        val hasSeekVerb = isExplicitRelative || isExplicitAbsolute ||
            f.contains("przewin") || f.contains("przeskocz") || f.contains("skocz")

        // 3. Zapis zegarowy HH:MM:SS lub MM:SS (np. „ustaw na 12:30” / „skocz do 1:05:20”)
        Regex("\\b(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\b").find(f)?.let { m ->
            val p1 = m.groupValues[1].toLongOrNull() ?: 0L
            val p2 = m.groupValues[2].toLongOrNull() ?: 0L
            val p3 = m.groupValues.getOrNull(3)?.takeIf { it.isNotEmpty() }?.toLongOrNull()
            val totalMs = if (p3 != null) {
                (p1 * 3600L + p2 * 60L + p3) * 1000L
            } else {
                (p1 * 60L + p2) * 1000L
            }
            return JoiSeekCommand.AbsoluteMs(totalMs, formatDurationSpokenPl(totalMs))
        }

        if (!hasSeekVerb) return null

        // 4. Wyliczenie sumy godzin / minut / sekund (cyfry + liczebniki słowne + pół godziny / kwadrans)
        val parsedMs = extractDurationMsFromText(f)
        if (parsedMs != null && parsedMs > 0L) {
            val label = formatDurationSpokenPl(parsedMs)
            return if (isExplicitAbsolute) {
                JoiSeekCommand.AbsoluteMs(parsedMs, label)
            } else {
                val signed = if (isBackward) -parsedMs else parsedMs
                JoiSeekCommand.RelativeDeltaMs(signed, label)
            }
        }

        // 5. Potoczne „cofnij kawałek / trochę” lub samo „cofnij / przewiń do przodu”
        if (isBackward && !f.contains("odcinek") && !f.contains("stacj") && !f.contains("radio")) {
            return JoiSeekCommand.RelativeDeltaMs(-15_000L, "15 sekund")
        }
        if ((f.contains("przewin kawalek") || f.contains("przewin troche") || f.contains("przeskocz kawalek") || f == "do przodu") &&
            !f.contains("odcinek")
        ) {
            return JoiSeekCommand.RelativeDeltaMs(30_000L, "30 sekund")
        }

        return null
    }

    /**
     * Wyciąga wartość czasu w milisekundach z polskiego tekstu (godziny + minuty + sekundy).
     */
    fun extractDurationMsFromText(foldedText: String): Long? {
        var totalMs = 0L
        var matchedAny = false

        if (foldedText.contains("poltorej godziny") || foldedText.contains("poltora godziny")) {
            totalMs += 90L * 60_000L
            matchedAny = true
        } else if (foldedText.contains("pol godziny")) {
            totalMs += 30L * 60_000L
            matchedAny = true
        }
        if (foldedText.contains("kwadrans")) {
            totalMs += 15L * 60_000L
            matchedAny = true
        }
        if (foldedText.contains("pol minuty")) {
            totalMs += 30_000L
            matchedAny = true
        }

        val tokens = foldedText.split(" ").filter { it.isNotBlank() }
        var pendingNum: Int? = null
        var wordAccum = 0
        var hasWordAccum = false

        fun flushNumber(): Int? {
            if (pendingNum != null) {
                val r = pendingNum
                pendingNum = null
                hasWordAccum = false
                wordAccum = 0
                return r
            }
            if (hasWordAccum) {
                val r = wordAccum
                wordAccum = 0
                hasWordAccum = false
                return r
            }
            return null
        }

        for (tok in tokens) {
            val cleanTok = tok.trim(',', '.')
            val asDigit = cleanTok.toIntOrNull()
            if (asDigit != null) {
                pendingNum = asDigit
                continue
            }
            val hVal = hundredsMap[cleanTok]
            val tVal = tensMap[cleanTok]
            val uVal = unitsMap[cleanTok]
            if (hVal != null || tVal != null || uVal != null) {
                wordAccum += (hVal ?: 0) + (tVal ?: 0) + (uVal ?: 0)
                hasWordAccum = true
                continue
            }
            if (cleanTok in listOf("i", "oraz", "z")) continue

            when {
                cleanTok.startsWith("godz") || cleanTok == "h" -> {
                    val n = flushNumber() ?: 1
                    if (!foldedText.contains("pol godziny") && !foldedText.contains("poltorej godziny")) {
                        totalMs += n * 3_600_000L
                        matchedAny = true
                    }
                }
                cleanTok.startsWith("min") -> {
                    val n = flushNumber() ?: 1
                    if (!foldedText.contains("pol minuty")) {
                        totalMs += n * 60_000L
                        matchedAny = true
                    }
                }
                cleanTok.startsWith("sek") || cleanTok == "s" -> {
                    val n = flushNumber() ?: 1
                    totalMs += n * 1_000L
                    matchedAny = true
                }
                else -> {
                    pendingNum = null
                    wordAccum = 0
                    hasWordAccum = false
                }
            }
        }
        return if (matchedAny && totalMs > 0L) totalMs else null
    }

    /**
     * Parsuje prędkość odtwarzania (np. „prędkość 1.25”, „jeden przecinek pięć”, „półtora”).
     */
    fun parsePlaybackSpeed(rawText: String): Float? {
        val f = fold(rawText)
        if (!f.contains("predkosc") && !f.contains("tempo") && !f.contains("przyspiesz") && !f.contains("zwolnij")) {
            return null
        }
        if (f.contains("normaln") || f.contains("zwykl")) return 1.0f
        if (f.contains("poltora") || f.contains("jeden i pol")) return 1.5f
        if (f.contains("jeden przecinek dwadziescia piec") || f.contains("jeden dwadziescia piec")) return 1.25f
        if (f.contains("jeden przecinek piec") || f.contains("jeden piec")) return 1.5f
        if (f.contains("dwa razy")) return 2.0f

        val normalizedDecimal = f.replace(" przecinek ", ".").replace(',', '.')
        Regex("(\\d(?:\\.\\d{1,2})?)").find(normalizedDecimal)?.groupValues?.get(1)?.toFloatOrNull()?.let { spd ->
            if (spd in 0.5f..2.5f) return spd
        }
        return null
    }

    /**
     * Parsuje wyłącznik snu: zwraca >0 (minuty), -1 (koniec odcinka), 0 (anuluj) lub null (brak intencji timera).
     */
    fun parseSleepTimerMinutes(rawText: String): Int? {
        val f = fold(rawText)
        if (f.contains("anuluj wylacznik") || f.contains("wylacz timer") || f.contains("anuluj timer") || f.contains("skasuj timer")) {
            return 0
        }
        if ((f.contains("wylacz") || f.contains("zatrzymaj") || f.contains("uspij")) && f.contains("po tym odcinku") ||
            f.contains("na koncu odcinka")
        ) {
            return -1
        }
        if (f.contains("wylacz za ") || f.contains("uspij za ") || f.contains("uspij radio za ") || f.contains("timer na ")) {
            val ms = extractDurationMsFromText(f)
            if (ms != null && ms >= 60_000L) return (ms / 60_000L).toInt().coerceIn(1, 480)
            val fallback = parseSpokenInt(f)
            if (fallback != null && fallback in 1..480) return fallback
        }
        return null
    }

    /**
     * Parsuje pojedyncze daty i dowolne okresy czasu po polsku:
     * - „z dzisiaj”, „z wczoraj”, „sprzedwczoraj”
     * - „z tego tygodnia”, „z zeszłego tygodnia”, „sprzed dwóch tygodni”, „z ostatnich 10 dni”
     * - „z tego miesiąca”, „z poprzedniego miesiąca”, „z ostatnich 3 miesięcy”, „sprzed miesiąca”
     * - „z 14 marca”, „z marca”, „z lutego 2024”, „z 2023 roku”, „z zeszłego roku”
     * - zakresy: „między 1 a 15 lutego”, „od 5 do 20 marca”, „od stycznia do marca”
     */
    fun parseDateRange(rawText: String, nowMs: Long = System.currentTimeMillis()): JoiDateRange? {
        val f = fold(rawText)
        if (f.isBlank()) return null

        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val curYear = nowCal.get(Calendar.YEAR)
        val curMonth = nowCal.get(Calendar.MONTH)
        val dayMs = 86_400_000L

        fun dayBounds(year: Int, month: Int, day: Int): Pair<Long, Long> {
            val start = Calendar.getInstance().apply {
                set(year, month, day.coerceIn(1, 31), 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            return start to (start + dayMs - 1L)
        }

        fun monthBounds(year: Int, month: Int): Pair<Long, Long> {
            val cal = Calendar.getInstance().apply {
                set(year, month, 1, 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val start = cal.timeInMillis
            cal.set(Calendar.DAY_OF_MONTH, cal.getActualMaximum(Calendar.DAY_OF_MONTH))
            cal.set(Calendar.HOUR_OF_DAY, 23)
            cal.set(Calendar.MINUTE, 59)
            cal.set(Calendar.SECOND, 59)
            return start to cal.timeInMillis
        }

        // 1. Dni względne: dzisiaj / wczoraj / przedwczoraj
        if (f.contains("przedwczoraj") || f.contains("sprzedwczoraj")) {
            val cal = (nowCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -2) }
            val (s, e) = dayBounds(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH))
            return JoiDateRange(s, e, "przedwczoraj")
        }
        if (f.contains("wczoraj")) {
            val cal = (nowCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
            val (s, e) = dayBounds(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH))
            return JoiDateRange(s, e, "wczoraj")
        }
        if (f.contains("dzisiaj") || f.contains("z dzis")) {
            val (s, e) = dayBounds(curYear, curMonth, nowCal.get(Calendar.DAY_OF_MONTH))
            return JoiDateRange(s, e, "dzisiaj")
        }

        // 2. Okresy względne: „z ostatnich X dni / tygodni / miesięcy”
        if (f.contains("ostatni") && (f.contains("dni") || f.contains("tygod") || f.contains("miesiec"))) {
            val after = f.substringAfter("ostatni")
            val n = parseSpokenInt(after)?.coerceIn(1, 365) ?: 7
            return when {
                f.contains("dni") -> JoiDateRange(nowMs - n * dayMs, nowMs, "ostatnich $n dni")
                f.contains("tygod") -> JoiDateRange(nowMs - n * 7L * dayMs, nowMs, "ostatnich $n tygodni")
                else -> JoiDateRange(nowMs - n * 30L * dayMs, nowMs, "ostatnich $n miesięcy")
            }
        }

        // 3. Tygodnie i miesiące względne
        if (f.contains("z tego tygodnia") || f.contains("w tym tygodniu")) {
            val cal = (nowCal.clone() as Calendar).apply {
                firstDayOfWeek = Calendar.MONDAY
                set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
            }
            if (cal.timeInMillis > nowMs) cal.add(Calendar.DAY_OF_YEAR, -7)
            return JoiDateRange(cal.timeInMillis, nowMs, "tego tygodnia")
        }
        if (f.contains("zeszlego tygodnia") || f.contains("poprzedniego tygodnia") || f.contains("ostatniego tygodnia")) {
            return JoiDateRange(nowMs - 14L * dayMs, nowMs, "zeszłego tygodnia")
        }
        if (f.contains("sprzed") && f.contains("tygod")) {
            val n = parseSpokenInt(f.substringAfter("sprzed"))?.coerceIn(1, 52) ?: 1
            val center = nowMs - n * 7L * dayMs
            return JoiDateRange(center - 4L * dayMs, center + 4L * dayMs, "sprzed $n tygodni")
        }
        if (f.contains("z tego miesiaca") || f.contains("w tym miesiacu")) {
            val (s, _) = monthBounds(curYear, curMonth)
            return JoiDateRange(s, nowMs, "tego miesiąca")
        }
        if (f.contains("zeszlego miesiaca") || f.contains("poprzedniego miesiaca") || f.contains("sprzed miesiaca")) {
            val prev = (nowCal.clone() as Calendar).apply { add(Calendar.MONTH, -1) }
            val (s, e) = monthBounds(prev.get(Calendar.YEAR), prev.get(Calendar.MONTH))
            return JoiDateRange(s, e, "zeszłego miesiąca")
        }
        if (f.contains("zeszlego roku") || f.contains("poprzedniego roku")) {
            val (s, _) = monthBounds(curYear - 1, Calendar.JANUARY)
            val (_, e) = monthBounds(curYear - 1, Calendar.DECEMBER)
            return JoiDateRange(s, e, "${curYear - 1} roku")
        }
        if (f.contains("z tego roku") || f.contains("w tym roku")) {
            val (s, _) = monthBounds(curYear, Calendar.JANUARY)
            return JoiDateRange(s, nowMs, "tego roku")
        }

        val explicitYear = Regex("\\b(20[1-3]\\d)\\b").find(f)?.groupValues?.get(1)?.toIntOrNull()

        // 4. Zakres w obrębie jednego miesiąca: „między 1 a 15 lutego” / „od 5 do 20 marca”
        Regex("(?:miedzy|od)\\s+(\\d{1,2})\\s+(?:a|do|i)\\s+(\\d{1,2})\\s+([a-z]{3,12})").find(f)?.let { m ->
            val d1 = m.groupValues[1].toIntOrNull()
            val d2 = m.groupValues[2].toIntOrNull()
            val monthIdx = matchMonthIndex(m.groupValues[3])
            if (d1 != null && d2 != null && monthIdx != null) {
                val yr = explicitYear ?: resolveSmartPastYear(curYear, curMonth, monthIdx)
                val (s, _) = dayBounds(yr, monthIdx, minOf(d1, d2))
                val (_, e) = dayBounds(yr, monthIdx, maxOf(d1, d2))
                return JoiDateRange(s, e, "od ${minOf(d1, d2)} do ${maxOf(d1, d2)} ${monthGenitiveNames[monthIdx]}")
            }
        }

        // 5. Wyszukanie wszystkich wystąpień [dzień + miesiąc] lub samych miesięcy
        val words = f.split(" ")
        val foundDaysAndMonths = mutableListOf<Triple<Int?, Int, Int>>()
        for (i in words.indices) {
            val mIdx = matchMonthIndex(words[i]) ?: continue
            val prevDay = if (i > 0) {
                words[i - 1].toIntOrNull() ?: unitsMap[words[i - 1]] ?: tensMap[words[i - 1]]
            } else null
            val prevTwoWordDay = if (i > 1) {
                val tens = tensMap[words[i - 2]]
                val unit = unitsMap[words[i - 1]]
                if (tens != null && unit != null) tens + unit else null
            } else null
            val validDay = (prevTwoWordDay ?: prevDay)?.takeIf { it in 1..31 }
            val localYear = words.getOrNull(i + 1)?.toIntOrNull()?.takeIf { it in 2010..2035 }
                ?: explicitYear
                ?: resolveSmartPastYear(curYear, curMonth, mIdx)
            foundDaysAndMonths.add(Triple(validDay, mIdx, localYear))
        }

        if (foundDaysAndMonths.size >= 2) {
            val first = foundDaysAndMonths.first()
            val second = foundDaysAndMonths[1]
            val start = if (first.first != null) {
                dayBounds(first.third, first.second, first.first!!).first
            } else {
                monthBounds(first.third, first.second).first
            }
            val end = if (second.first != null) {
                dayBounds(second.third, second.second, second.first!!).second
            } else {
                monthBounds(second.third, second.second).second
            }
            return JoiDateRange(minOf(start, end), maxOf(start, end), "wybranego okresu")
        }

        if (foundDaysAndMonths.size == 1) {
            val (day, mIdx, yr) = foundDaysAndMonths.first()
            return if (day != null) {
                val (s, e) = dayBounds(yr, mIdx, day)
                JoiDateRange(s, e, "$day ${monthGenitiveNames[mIdx]} $yr")
            } else {
                val (s, e) = monthBounds(yr, mIdx)
                JoiDateRange(s, e, "${monthGenitiveNames[mIdx]} $yr")
            }
        }

        // 6. Sam rok: „z 2023 roku” / „odcinki z 2024”
        if (explicitYear != null && (f.contains("roku") || f.contains("z $explicitYear") || f.contains("w $explicitYear"))) {
            val (s, _) = monthBounds(explicitYear, Calendar.JANUARY)
            val (_, e) = monthBounds(explicitYear, Calendar.DECEMBER)
            return JoiDateRange(s, e, "$explicitYear roku")
        }

        return null
    }

    /**
     * Parsuje datę publikacji odcinka z kanału RSS (RFC-822 oraz ISO-8601) na milisekundy.
     */
    fun parseRssPubDateMs(pubDate: String): Long? {
        val clean = pubDate.trim()
        if (clean.isBlank()) return null
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, d MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm Z",
            "EEE, d MMM yyyy HH:mm Z",
            "dd MMM yyyy HH:mm:ss Z",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd"
        )
        for (pat in patterns) {
            runCatching {
                SimpleDateFormat(pat, Locale.US).parse(clean)?.time
            }.getOrNull()?.let { return it }
        }
        return null
    }

    fun formatDurationSpokenPl(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        val parts = mutableListOf<String>()
        if (h > 0L) parts.add("$h godz.")
        if (m > 0L) parts.add("$m min")
        if (s > 0L && h == 0L) parts.add("$s s")
        return parts.joinToString(" ").ifBlank { "0 s" }
    }

    private fun matchMonthIndex(word: String): Int? {
        if (word.length < 3) return null
        return monthStems.firstOrNull { (stem, _) -> word.startsWith(stem) }?.second
    }

    private fun resolveSmartPastYear(curYear: Int, curMonth: Int, targetMonth: Int): Int {
        return if (targetMonth > curMonth) curYear - 1 else curYear
    }
}
