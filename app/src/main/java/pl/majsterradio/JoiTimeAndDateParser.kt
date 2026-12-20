package pl.majsterradio

import java.util.Calendar
import java.util.Locale

/**
 * Wynik parsowania komendy przewijania czasu w podcaście (Joi 3.0).
 */
sealed class JoiSeekSpec {
    data object Restart : JoiSeekSpec()
    data class AbsoluteMs(val targetMs: Long, val spokenLabel: String) : JoiSeekSpec()
    data class RelativeMs(val deltaMs: Long, val spokenLabel: String) : JoiSeekSpec()
    data class FractionOfDuration(val fraction: Float, val spokenLabel: String) : JoiSeekSpec()
}

/**
 * Rozpoznany zakres dat (pojedynczy dzień, tydzień, miesiąc, rok lub dowolny przedział od–do).
 */
data class JoiDateRangeSpec(
    val startMs: Long,
    val endMs: Long,
    val spokenLabel: String
)

/**
 * Polski parser czasu, przewijania, ułamków odcinka, liczebników słownych (głównych i porządkowych)
 * oraz dat i dowolnych okresów — uodporniony na mowę potoczną i przekręcenia Google STT.
 */
object JoiTimeAndDateParser {

    private val numberTokens: Map<String, Int> = mapOf(
        "zero" to 0,
        "jeden" to 1, "jedna" to 1, "jednej" to 1, "jednego" to 1, "pierwszy" to 1, "pierwsza" to 1, "pierwszej" to 1, "pierwszego" to 1,
        "dwa" to 2, "dwie" to 2, "dwoch" to 2, "drugi" to 2, "druga" to 2, "drugiej" to 2, "drugiego" to 2,
        "trzy" to 3, "trzech" to 3, "trzeci" to 3, "trzecia" to 3, "trzeciej" to 3, "trzeciego" to 3,
        "cztery" to 4, "czterech" to 4, "czwarty" to 4, "czwarta" to 4, "czwartej" to 4, "czwartego" to 4,
        "piec" to 5, "pieciu" to 5, "piaty" to 5, "piata" to 5, "piatej" to 5, "piatego" to 5,
        "szesc" to 6, "szesciu" to 6, "szosty" to 6, "szosta" to 6, "szostej" to 6, "szostego" to 6,
        "siedem" to 7, "siedmiu" to 7, "siodmy" to 7, "siodma" to 7, "siodmej" to 7, "siodmego" to 7,
        "osiem" to 8, "osmiu" to 8, "osmy" to 8, "osma" to 8, "osmej" to 8, "osmego" to 8,
        "dziewiec" to 9, "dziewieciu" to 9, "dziewiaty" to 9, "dziewiata" to 9, "dziewiatej" to 9, "dziewiatego" to 9,
        "dziesiec" to 10, "dziesieciu" to 10, "dziesiaty" to 10, "dziesiata" to 10, "dziesiatej" to 10, "dziesiatego" to 10,
        "jedenascie" to 11, "jedenastu" to 11, "jedenasty" to 11, "jedenastej" to 11,
        "dwanascie" to 12, "dwunastu" to 12, "dwunasty" to 12, "dwunastej" to 12,
        "trzynascie" to 13, "trzynasty" to 13, "trzynastej" to 13,
        "czternascie" to 14, "czternasty" to 14, "czternastej" to 14,
        "pietnascie" to 15, "pietnastu" to 15, "pietnasty" to 15, "pietnastej" to 15,
        "szesnascie" to 16, "szesnasty" to 16, "szesnastej" to 16,
        "siedemnascie" to 17, "siedemnasty" to 17, "siedemnastej" to 17,
        "osiemnascie" to 18, "osiemnasty" to 18, "osiemnastej" to 18,
        "dziewietnascie" to 19, "dziewietnasty" to 19, "dziewietnastej" to 19,
        "dwadziescia" to 20, "dwudziestu" to 20, "dwudziesty" to 20, "dwudziesta" to 20, "dwudziestej" to 20, "dwudziestego" to 20,
        "trzydziesci" to 30, "trzydziestu" to 30, "trzydziesty" to 30, "trzydziesta" to 30, "trzydziestej" to 30, "trzydziestego" to 30,
        "czterdziesci" to 40, "czterdziestu" to 40, "czterdziesty" to 40, "czterdziesta" to 40, "czterdziestej" to 40, "czterdziestego" to 40,
        "piecdziesiat" to 50, "piecdziesieciu" to 50, "piecdziesiaty" to 50, "piecdziesiatej" to 50,
        "szescdziesiat" to 60, "szescdziesiaty" to 60, "szescdziesiatej" to 60,
        "siedemdziesiat" to 70, "siedemdziesiaty" to 70,
        "osiemdziesiat" to 80, "osiemdziesiaty" to 80,
        "dziewiecdziesiat" to 90, "dziewiecdziesiaty" to 90,
        "sto" to 100, "setny" to 100, "setnego" to 100,
        "dwiescie" to 200, "dwusetny" to 200,
        "trzysta" to 300, "trzysetny" to 300,
        "czterysta" to 400,
        "piecset" to 500,
        "szescset" to 600,
        "siedemset" to 700,
        "osiemset" to 800,
        "dziewiecset" to 900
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

    private val monthNamesGenitive = arrayOf(
        "stycznia", "lutego", "marca", "kwietnia", "maja", "czerwca",
        "lipca", "sierpnia", "września", "października", "listopada", "grudnia"
    )

    /**
     * Zamienia polskie liczebniki słowne (lub mieszane, np. „sto dwadzieścia pięć”) na liczbę całkowitą.
     */
    fun parseSpokenInt(rawOrFolded: String): Int? {
        val folded = JoiPolishGrammarCatalog.foldPl(rawOrFolded)
        Regex("\\b(\\d{1,4})\\b").find(folded)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }

        val words = folded.split(" ")
        var total = 0
        var matchedAny = false
        for (w in words) {
            val v = numberTokens[w]
            if (v != null) {
                total += v
                matchedAny = true
            } else if (matchedAny) {
                break
            }
        }
        return if (matchedAny) total else null
    }

    /**
     * Rozpoznaje pełen wachlarz komend przewijania:
     * - „wróć na początek / od zera”
     * - „od połowy odcinka / w połowie / na środek / na trzy czwarte / pod koniec”
     * - „przewiń do 5 minuty / 30 sekundy / 1 godziny 15 minut / ustaw na 12:30”
     * - „przewiń o 2 minuty i 30 sekund / cofnij o 45 sekund / cofnij kawałek”
     */
    fun parseSeekCommand(rawText: String): JoiSeekSpec? {
        val f = JoiPolishGrammarCatalog.foldPl(rawText)
        if (f.isBlank()) return null

        // Nie wchodzimy w paradę komendom głośności i wyłącznika snu
        if (f.contains("glosn") || f.contains("scisz") || f.contains("ciszej") ||
            f.contains("podglos") || f.contains("glosniej") || f.contains("procent") || f.contains("%") ||
            f.contains("wylacz za ") || f.contains("uspij ")
        ) {
            return null
        }

        // 1. Od początku / od zera
        if (f.contains("na poczatek") || f.contains("od poczatku") ||
            f.contains("od zera") || f.contains("od nowa") || f == "poczatek"
        ) {
            return JoiSeekSpec.Restart
        }

        // 2. Ułamki długości odcinka („od połowy”, „w połowie”, „na środek”, „trzy czwarte”, „końcówka”)
        if (f.contains("trzy czwarte") || f.contains("trzech czwartych")) {
            return JoiSeekSpec.FractionOfDuration(0.75f, "trzy czwarte odcinka")
        }
        if (f.contains("jedna czwarta") || f.contains("jednej czwartej") ||
            (f.contains("cwierc") && (f.contains("odcink") || f.contains("przewin") || f.contains("skocz") || f.contains("ustaw")))
        ) {
            return JoiSeekSpec.FractionOfDuration(0.25f, "jedną czwartą odcinka")
        }
        if (f.contains("od polowy") || f.contains("w polowie") || f.contains("do polowy") ||
            f.contains("na polowe") || f.contains("pol odcinka") || f.contains("polowe odcinka") ||
            f.contains("na srodek") || f.contains("od srodka") || f.contains("w srodku odcinka")
        ) {
            return JoiSeekSpec.FractionOfDuration(0.50f, "połowę odcinka")
        }
        if (f.contains("na koncowke") || f.contains("pod koniec") || f.contains("koncowke odcinka")) {
            return JoiSeekSpec.FractionOfDuration(0.90f, "końcówkę odcinka")
        }

        val isBackward = f.contains("cofnij") || f.contains("do tylu") ||
            f.contains("wstecz") || f.contains("wroc o ")
        val isForward = f.contains("do przodu") || f.contains("dalej o ") || f.contains("przeskocz o ")

        val hasAbsoluteMarker = (f.contains("przewin do ") || f.contains("skocz do ") ||
            f.contains("ustaw na ") || f.contains("przejdz do ") || f.contains("wlacz od ") ||
            f.contains("pusc od ") || f.contains("zacznij od ") || f.startsWith("do ") ||
            f.startsWith("na ") || f.startsWith("od ")) && !isBackward && !isForward && !f.contains(" o ")

        val hasSeekVerb = hasAbsoluteMarker || isBackward || isForward ||
            f.contains("przewin") || f.contains("przeskocz") || f.contains("skocz") ||
            f.contains("ustaw") || f.contains("przesun")

        // 3. Zapis zegarowy ze SpeechRecognizera (np. „ustaw na 12:30” lub „do 1:15:00”)
        val clockMatch = Regex("\\b(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\b").find(f)
        if (clockMatch != null && (hasSeekVerb || f.length <= 12)) {
            val p1 = clockMatch.groupValues[1].toLongOrNull() ?: 0L
            val p2 = clockMatch.groupValues[2].toLongOrNull() ?: 0L
            val p3 = clockMatch.groupValues[3].takeIf { it.isNotEmpty() }?.toLongOrNull()
            val ms = if (p3 != null) {
                (p1 * 3600L + p2 * 60L + p3) * 1000L
            } else {
                (p1 * 60L + p2) * 1000L
            }
            return if (isBackward) {
                JoiSeekSpec.RelativeMs(-ms, formatDurationPolish(ms))
            } else if (f.contains(" o ") || isForward) {
                JoiSeekSpec.RelativeMs(ms, formatDurationPolish(ms))
            } else {
                JoiSeekSpec.AbsoluteMs(ms, formatDurationPolish(ms))
            }
        }

        // 4. Ekstrakcja godzin, minut i sekund (cyframi lub słownie)
        val extractedMs = extractDurationMs(f)
        if (extractedMs != null && extractedMs > 0L) {
            // Sama fraza „piąta minuta” / „do 5 minuty” też jest skokiem bezwzględnym, jeśli nie ma „o”
            val ordinalMinuteStyle = Regex("\\b(minut[ae]|minucie|minuty|sekund[ae]|sekundzie|sekundy|godzin[ae]|godzinie|godziny)\\b")
                .containsMatchIn(f) && !f.contains(" o ") && !isBackward && !isForward

            if (hasAbsoluteMarker || (ordinalMinuteStyle && hasSeekVerb)) {
                return JoiSeekSpec.AbsoluteMs(extractedMs, formatDurationPolish(extractedMs))
            }
            if (hasSeekVerb || isBackward || isForward) {
                val signed = if (isBackward) -extractedMs else extractedMs
                return JoiSeekSpec.RelativeMs(signed, formatDurationPolish(extractedMs))
            }
        }

        // 5. Potoczne skoki bez konkretnej liczby („cofnij kawałek”, „przewiń trochę”)
        if (hasSeekVerb) {
            if (isBackward && (f.contains("kawalek") || f.contains("troche") || f.contains("chwile") || f == "cofnij")) {
                return JoiSeekSpec.RelativeMs(-20_000L, "20 sekund")
            }
            if ((isForward || f.contains("przewin") || f.contains("przeskocz")) &&
                (f.contains("kawalek") || f.contains("troche") || f.contains("chwile") || f == "przewin" || f == "przewin dalej")
            ) {
                return JoiSeekSpec.RelativeMs(30_000L, "30 sekund")
            }
        }

        return null
    }

    /**
     * Wyciąga łączny czas w milisekundach z polskiego zdania (obsługuje h + min + s, „pół godziny”, „kwadrans” itp.).
     */
    fun extractDurationMs(foldedText: String): Long? {
        var totalMs = 0L
        var found = false

        if (foldedText.contains("poltorej godziny") || foldedText.contains("poltora godziny")) {
            totalMs += 90L * 60_000L
            found = true
        } else if (foldedText.contains("pol godziny")) {
            totalMs += 30L * 60_000L
            found = true
        }
        if (foldedText.contains("trzy kwadranse")) {
            totalMs += 45L * 60_000L
            found = true
        } else if (foldedText.contains("kwadrans")) {
            totalMs += 15L * 60_000L
            found = true
        }
        if (foldedText.contains("pol minuty")) {
            totalMs += 30_000L
            found = true
        }

        val tokens = foldedText.split(" ").filter { it.isNotBlank() }
        var idx = 0
        while (idx < tokens.size) {
            val tok = tokens[idx]
            if (tok == "i" || tok == "oraz" || tok == "z") {
                idx++
                continue
            }

            // Zlepione zapisy typu „15m”, „45s”, „1h”
            val compact = Regex("^(\\d{1,3})(h|godz|m|min|s|sek)$").find(tok)
            if (compact != null) {
                val v = compact.groupValues[1].toLong()
                val u = compact.groupValues[2]
                totalMs += when {
                    u.startsWith("h") || u.startsWith("g") -> v * 3_600_000L
                    u.startsWith("m") -> v * 60_000L
                    else -> v * 1_000L
                }
                found = true
                idx++
                continue
            }

            // Liczba (cyframi lub 1–2 słowami) przed jednostką czasu
            val numPair = readNumberAt(tokens, idx)
            if (numPair != null) {
                val (numVal, consumed) = numPair
                val unitTok = tokens.getOrNull(idx + consumed).orEmpty()
                val mult = unitMultiplierMs(unitTok)
                if (mult != null) {
                    totalMs += numVal.toLong() * mult
                    found = true
                    idx += consumed + 1
                    continue
                }
            }

            // Sama jednostka w liczbie pojedynczej („o godzinę”, „o minutę”, „do minuty” bez liczby)
            val bareMult = when (tok) {
                "godzine", "godzina" -> 3_600_000L
                "minute", "minuta" -> 60_000L
                "sekunde", "sekunda" -> 1_000L
                else -> null
            }
            if (bareMult != null && !found) {
                totalMs += bareMult
                found = true
            }
            idx++
        }

        return if (found && totalMs > 0L) totalMs else null
    }

    /**
     * Wyciąga czas dla wyłącznika snu (Sleep Timer) w minutach.
     */
    fun parseSleepTimerMinutes(rawText: String): Int? {
        val f = JoiPolishGrammarCatalog.foldPl(rawText)
        if (!f.contains("wylacz za ") && !f.contains("uspij") && !f.contains("timer") && !f.contains("wylacznik")) {
            return null
        }
        val durMs = extractDurationMs(f)
        if (durMs != null && durMs >= 60_000L) {
            return (durMs / 60_000L).toInt().coerceIn(1, 480)
        }
        val num = Regex("\\b(\\d{1,3})\\b").find(f)?.groupValues?.get(1)?.toIntOrNull()
        return num?.coerceIn(1, 480)
    }

    /**
     * Wyciąga numer odcinka (cyframi lub słownie), ignorując daty i jednostki czasu.
     */
    fun extractEpisodeNumber(rawText: String): Int? {
        val f = JoiPolishGrammarCatalog.foldPl(rawText)
        if (parseDateRange(f) != null) return null

        Regex("(?:odcinek|odc|numer|nr|#)\\s*(\\d{1,4})\\b").find(f)
            ?.groupValues?.get(1)?.toIntOrNull()?.let { return it }

        val tokens = f.split(" ").filter { it.isNotBlank() }
        val epIdx = tokens.indexOfFirst { it in listOf("odcinek", "odcinka", "odc", "numer", "nr") }
        if (epIdx >= 0) {
            // Np. „odcinek sto dwudziesty”
            readNumberAt(tokens, epIdx + 1)?.let { (v, _) ->
                if (v in 1..2500) return v
            }
            // Np. „czterdziesty piąty odcinek”
            if (epIdx >= 1) {
                val prevStart = (epIdx - 3).coerceAtLeast(0)
                for (start in prevStart until epIdx) {
                    val pair = readNumberAt(tokens, start)
                    if (pair != null && start + pair.second == epIdx && pair.first in 1..2500) {
                        return pair.first
                    }
                }
            }
        }
        return null
    }

    /**
     * Rozpoznaje pojedyncze daty oraz dowolne okresy czasu:
     * „z dzisiaj”, „z wczoraj”, „z zeszłego tygodnia”, „sprzed 2 tygodni”, „z ostatnich 10 dni”,
     * „z marca”, „z 14 lutego”, „między 1 a 15 marca”, „od stycznia do marca”, „z 2024 roku”.
     */
    fun parseDateRange(rawText: String): JoiDateRangeSpec? {
        val f = JoiPolishGrammarCatalog.foldPl(rawText)
        if (f.isBlank()) return null

        val nowCal = Calendar.getInstance()
        val nowMs = nowCal.timeInMillis
        val curYear = nowCal.get(Calendar.YEAR)
        val curMonth = nowCal.get(Calendar.MONTH)

        // 1. Dni względne: dzisiaj / wczoraj / przedwczoraj / X dni temu
        if (f.contains("przedwczoraj")) {
            return singleDaySpec(daysAgo = 2, label = "przedwczoraj")
        }
        if (f.contains("wczoraj") || f.contains("wczorajsz")) {
            return singleDaySpec(daysAgo = 1, label = "wczoraj")
        }
        if (f.contains("dzisiaj") || f.contains("dzisiejsz") || f.contains("z dzis")) {
            return singleDaySpec(daysAgo = 0, label = "dzisiaj")
        }

        val daysAgoMatch = Regex("(?:sprzed|ostatnich|ostatnie)\\s+(\\d{1,3})\\s+dni|(\\d{1,3})\\s+dni\\s+temu").find(f)
        if (daysAgoMatch != null) {
            val d = (daysAgoMatch.groupValues[1].ifBlank { daysAgoMatch.groupValues[2] }).toIntOrNull()
            if (d != null && d in 1..365) {
                val start = startOfDayMs(nowCal.clone() as Calendar, -d)
                return JoiDateRangeSpec(start, nowMs, "ostatnie $d dni")
            }
        }

        // 2. Tygodnie względne
        if (f.contains("zeszlego tygodnia") || f.contains("poprzedniego tygodnia") ||
            f.contains("ostatniego tygodnia") || f.contains("sprzed tygodnia") || f.contains("tydzien temu")
        ) {
            val start = startOfDayMs(nowCal.clone() as Calendar, -9)
            return JoiDateRangeSpec(start, nowMs, "zeszły tydzień")
        }
        if (f.contains("dwoch tygodni") || f.contains("2 tygodni") || f.contains("dwa tygodnie temu")) {
            val start = startOfDayMs(nowCal.clone() as Calendar, -16)
            return JoiDateRangeSpec(start, nowMs, "ostatnie dwa tygodnie")
        }
        if (f.contains("tego tygodnia") || f.contains("w tym tygodniu")) {
            val cal = (nowCal.clone() as Calendar).apply {
                firstDayOfWeek = Calendar.MONDAY
                set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
            }
            return JoiDateRangeSpec(startOfDayMs(cal, 0), nowMs, "ten tydzień")
        }

        // 3. Miesiące względne
        if (f.contains("zeszlego miesiaca") || f.contains("poprzedniego miesiaca") || f.contains("ostatniego miesiaca")) {
            val cal = (nowCal.clone() as Calendar).apply { add(Calendar.MONTH, -1) }
            val y = cal.get(Calendar.YEAR)
            val m = cal.get(Calendar.MONTH)
            return monthBoundsSpec(y, m, "${monthNamesGenitive[m]} $y")
        }
        if (f.contains("tego miesiaca") || f.contains("w tym miesiacu")) {
            return monthBoundsSpec(curYear, curMonth, "ten miesiąc")
        }

        // 4. Zakres dni w jednym miesiącu: „między 1 a 15 lutego [2025]” / „od 1 do 15 lutego”
        val tokens = f.split(" ").filter { it.isNotBlank() }
        val sameMonthRange = Regex("(?:miedzy|od)\\s+(\\d{1,2})\\s+(?:a|do|i)\\s+(\\d{1,2})\\s+([a-z]{3,12})(?:\\s+(20\\d{2}))?").find(f)
        if (sameMonthRange != null) {
            val d1 = sameMonthRange.groupValues[1].toIntOrNull()
            val d2 = sameMonthRange.groupValues[2].toIntOrNull()
            val mIdx = matchMonthIndex(sameMonthRange.groupValues[3])
            val explicitY = sameMonthRange.groupValues[4].toIntOrNull()
            if (d1 != null && d2 != null && mIdx != null) {
                val y = explicitY ?: inferYearForMonth(mIdx, curMonth, curYear)
                val s = dayStartMs(y, mIdx, minOf(d1, d2))
                val e = dayEndMs(y, mIdx, maxOf(d1, d2))
                return JoiDateRangeSpec(s, e, "od ${minOf(d1, d2)} do ${maxOf(d1, d2)} ${monthNamesGenitive[mIdx]}")
            }
        }

        // 5. Zapis cyfrowy DD.MM[.YYYY]
        val numericDate = Regex("\\b(\\d{1,2})[./](\\d{1,2})(?:[./](20\\d{2}))?\\b").find(f)
        if (numericDate != null) {
            val day = numericDate.groupValues[1].toIntOrNull()
            val monthOneBased = numericDate.groupValues[2].toIntOrNull()
            val explicitY = numericDate.groupValues[3].toIntOrNull()
            if (day != null && day in 1..31 && monthOneBased != null && monthOneBased in 1..12) {
                val mIdx = monthOneBased - 1
                val y = explicitY ?: inferYearForMonth(mIdx, curMonth, curYear)
                return JoiDateRangeSpec(dayStartMs(y, mIdx, day), dayEndMs(y, mIdx, day), "$day ${monthNamesGenitive[mIdx]}")
            }
        }

        // 6. Konkretne daty dzienne i miesięczne (również przedziały „od stycznia do marca” lub „od 10 lutego do 5 marca”)
        data class ParsedPoint(val year: Int, val month: Int, val day: Int?)
        val points = ArrayList<ParsedPoint>()
        var i = 0
        while (i < tokens.size) {
            val maybeDay = readNumberAt(tokens, i)?.takeIf { it.first in 1..31 }
            val monthTokenIdx = if (maybeDay != null) i + maybeDay.second else i
            val mIdx = tokens.getOrNull(monthTokenIdx)?.let { matchMonthIndex(it) }
            if (mIdx != null) {
                val afterMonth = tokens.getOrNull(monthTokenIdx + 1)
                val explicitY = afterMonth?.toIntOrNull()?.takeIf { it in 2015..2035 }
                    ?: if (f.contains("zeszlego roku") || f.contains("poprzedniego roku")) curYear - 1 else null
                val y = explicitY ?: inferYearForMonth(mIdx, curMonth, curYear)
                points.add(ParsedPoint(y, mIdx, maybeDay?.first))
                i = monthTokenIdx + 1
                continue
            }
            i++
        }

        if (points.size >= 2) {
            val p1 = points[0]
            val p2 = points[1]
            val start = if (p1.day != null) dayStartMs(p1.year, p1.month, p1.day) else monthStartMs(p1.year, p1.month)
            val end = if (p2.day != null) dayEndMs(p2.year, p2.month, p2.day) else monthEndMs(p2.year, p2.month)
            return JoiDateRangeSpec(
                startMs = minOf(start, end),
                endMs = maxOf(start, end),
                spokenLabel = "od ${monthNamesGenitive[p1.month]} do ${monthNamesGenitive[p2.month]}"
            )
        }
        if (points.size == 1) {
            val p = points[0]
            return if (p.day != null) {
                JoiDateRangeSpec(
                    startMs = dayStartMs(p.year, p.month, p.day),
                    endMs = dayEndMs(p.year, p.month, p.day),
                    spokenLabel = "${p.day} ${monthNamesGenitive[p.month]} ${p.year}"
                )
            } else {
                monthBoundsSpec(p.year, p.month, "${monthNamesGenitive[p.month]} ${p.year}")
            }
        }

        // 7. Sam rok („z 2024 roku”, „z zeszłego roku”)
        if (f.contains("zeszlego roku") || f.contains("poprzedniego roku")) {
            val y = curYear - 1
            return JoiDateRangeSpec(dayStartMs(y, Calendar.JANUARY, 1), dayEndMs(y, Calendar.DECEMBER, 31), "$y rok")
        }
        val yearOnly = Regex("\\b(20[1-3]\\d)\\s*(?:roku|rok)?\\b").find(f)?.groupValues?.get(1)?.toIntOrNull()
        if (yearOnly != null && (f.contains(" z ") || f.startsWith("z ") || f.contains("roku"))) {
            return JoiDateRangeSpec(
                dayStartMs(yearOnly, Calendar.JANUARY, 1),
                dayEndMs(yearOnly, Calendar.DECEMBER, 31),
                "$yearOnly rok"
            )
        }

        return null
    }

    fun formatDurationPolish(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        val parts = ArrayList<String>(3)
        if (h > 0L) parts.add(if (h == 1L) "1 godzinę" else "$h godz.")
        if (m > 0L) parts.add("$m min")
        if (s > 0L && h == 0L) parts.add("$s s")
        return if (parts.isEmpty()) "0 s" else parts.joinToString(" ")
    }

    private fun readNumberAt(tokens: List<String>, startIdx: Int): Pair<Int, Int>? {
        val first = tokens.getOrNull(startIdx) ?: return null
        first.toIntOrNull()?.let { return it to 1 }

        var sum = 0
        var count = 0
        var idx = startIdx
        while (idx < tokens.size && count < 3) {
            val v = numberTokens[tokens[idx]] ?: break
            sum += v
            count++
            idx++
        }
        return if (count > 0) sum to count else null
    }

    private fun unitMultiplierMs(token: String): Long? = when {
        token.startsWith("godz") || token == "h" -> 3_600_000L
        token.startsWith("min") || token == "m" -> 60_000L
        token.startsWith("sek") || token == "s" -> 1_000L
        else -> null
    }

    private fun matchMonthIndex(word: String): Int? {
        if (word.length < 3) return null
        return monthStems.firstOrNull { (stem, _) -> word.startsWith(stem) }?.second
    }

    private fun inferYearForMonth(targetMonth: Int, curMonth: Int, curYear: Int): Int =
        if (targetMonth > curMonth) curYear - 1 else curYear

    private fun singleDaySpec(daysAgo: Int, label: String): JoiDateRangeSpec {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -daysAgo)
        val y = cal.get(Calendar.YEAR)
        val m = cal.get(Calendar.MONTH)
        val d = cal.get(Calendar.DAY_OF_MONTH)
        return JoiDateRangeSpec(dayStartMs(y, m, d), dayEndMs(y, m, d), label)
    }

    private fun startOfDayMs(cal: Calendar, addDays: Int): Long {
        cal.add(Calendar.DAY_OF_YEAR, addDays)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun dayStartMs(year: Int, month: Int, day: Int): Long =
        Calendar.getInstance(Locale.US).apply {
            set(year, month, day.coerceIn(1, 31), 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun dayEndMs(year: Int, month: Int, day: Int): Long =
        Calendar.getInstance(Locale.US).apply {
            set(year, month, day.coerceIn(1, 31), 23, 59, 59)
            set(Calendar.MILLISECOND, 999)
        }.timeInMillis

    private fun monthStartMs(year: Int, month: Int): Long = dayStartMs(year, month, 1)

    private fun monthEndMs(year: Int, month: Int): Long {
        val cal = Calendar.getInstance(Locale.US).apply {
            set(year, month, 1, 23, 59, 59)
            set(Calendar.MILLISECOND, 999)
        }
        cal.set(Calendar.DAY_OF_MONTH, cal.getActualMaximum(Calendar.DAY_OF_MONTH))
        return cal.timeInMillis
    }

    private fun monthBoundsSpec(year: Int, month: Int, label: String): JoiDateRangeSpec =
        JoiDateRangeSpec(monthStartMs(year, month), monthEndMs(year, month), label)
}
