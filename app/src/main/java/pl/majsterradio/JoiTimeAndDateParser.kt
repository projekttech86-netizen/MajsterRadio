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
        "jedenascie" to 11, "jedenastu" to 11, "jedenasty" to 11, "jedenastej" to 11, "jedenastego" to 11,
        "dwanascie" to 12, "dwunastu" to 12, "dwunasty" to 12, "dwunastej" to 12, "dwunastego" to 12,
        "trzynascie" to 13, "trzynasty" to 13, "trzynastej" to 13, "trzynastego" to 13,
        "czternascie" to 14, "czternasty" to 14, "czternastej" to 14, "czternastego" to 14,
        "pietnascie" to 15, "pietnastu" to 15, "pietnasty" to 15, "pietnastej" to 15, "pietnastego" to 15,
        "szesnascie" to 16, "szesnasty" to 16, "szesnastej" to 16, "szesnastego" to 16,
        "siedemnascie" to 17, "siedemnasty" to 17, "siedemnastej" to 17, "siedemnastego" to 17,
        "osiemnascie" to 18, "osiemnasty" to 18, "osiemnastej" to 18, "osiemnastego" to 18,
        "dziewietnascie" to 19, "dziewietnasty" to 19, "dziewietnastej" to 19, "dziewietnastego" to 19,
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

        if (f.contains("glosn") || f.contains("scisz") || f.contains("ciszej") ||
            f.contains("podglos") || f.contains("glosniej") || f.contains("procent") || f.contains("%") ||
            f.contains("wylacz za ") || f.contains("uspij ")
        ) {
            return null
        }

        // Unikamy mylenia „z połowy maja” (daty) z „od połowy odcinka”
        if (monthStems.any { (stem, _) -> Regex("\\b$stem[a-z]*\\b").containsMatchIn(f) } &&
            !f.contains("minut") && !f.contains("sekund") && !f.contains("godzin") && !f.contains("przewin")
        ) {
            return null
        }

        if (f.contains("na poczatek") || f.contains("od poczatku") ||
            f.contains("od zera") || f.contains("od nowa") || f == "poczatek"
        ) {
            return JoiSeekSpec.Restart
        }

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
        if (f.contains("na koncowke") || f.contains("pod koniec odcinka") || f.contains("koncowke odcinka")) {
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

        val extractedMs = extractDurationMs(f)
        if (extractedMs != null && extractedMs > 0L) {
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
            readNumberAt(tokens, epIdx + 1)?.let { (v, _) ->
                if (v in 1..2500) return v
            }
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
     * Rozpoznaje pojedyncze daty oraz dowolne okresy czasu we wszystkich potocznych wariantach:
     * - „z dzisiaj”, „z wczoraj”, „przedwczoraj”, „sprzed 10 dni”, „z zeszłego tygodnia / miesiąca”
     * - „z okresu 1 maja do 20 maja”, „od 1 do 20 maja”, „1–20 maja”, „od pierwszego do dwudziestego maja”
     * - zapisy kropkowe STT: „1.05 do 20.05”, „01.05.2025 - 20.05.2025”, „z 14.05”
     * - części miesiąca: „z początku maja” (1–10), „z połowy maja” (10–20), „z końca maja” (21–31), „z pierwszej/drugiej połowy maja”
     * - „w maju”, „z maja 2024”, „z maja zeszłego roku”, „z 2024 roku”.
     */
    fun parseDateRange(rawText: String): JoiDateRangeSpec? {
        val f = JoiPolishGrammarCatalog.foldPl(rawText)
            .replace(Regex("(\\d{1,2})\\s*[-–—]\\s*(\\d{1,2})"), "$1 do $2")
        if (f.isBlank()) return null

        val nowCal = Calendar.getInstance()
        val nowMs = nowCal.timeInMillis
        val curYear = nowCal.get(Calendar.YEAR)
        val curMonth = nowCal.get(Calendar.MONTH)
        val curDay = nowCal.get(Calendar.DAY_OF_MONTH)
        val mentionsLastYear = f.contains("zeszlego roku") || f.contains("poprzedniego roku") || f.contains("ubieglego roku")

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

        // 2. Tygodnie i miesiące względne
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
        if (f.contains("zeszlego miesiaca") || f.contains("poprzedniego miesiaca") || f.contains("ostatniego miesiaca")) {
            val cal = (nowCal.clone() as Calendar).apply { add(Calendar.MONTH, -1) }
            val y = cal.get(Calendar.YEAR)
            val m = cal.get(Calendar.MONTH)
            return monthBoundsSpec(y, m, "${monthNamesGenitive[m]} $y")
        }
        if (f.contains("tego miesiaca") || f.contains("w tym miesiacu")) {
            return monthBoundsSpec(curYear, curMonth, "ten miesiąc")
        }

        // 3. Zapis cyfrowy zakresu DD.MM[.YYYY] do DD.MM[.YYYY] (częsty wynik Google STT, np. „1.05 do 20.05”)
        val numericRange = Regex(
            "\\b(\\d{1,2})[./](\\d{1,2})(?:[./](20\\d{2}))?\\s+(?:do|a|i)\\s+(\\d{1,2})[./](\\d{1,2})(?:[./](20\\d{2}))?\\b"
        ).find(f)
        if (numericRange != null) {
            val d1 = numericRange.groupValues[1].toIntOrNull()
            val m1 = numericRange.groupValues[2].toIntOrNull()?.minus(1)
            val y1Raw = numericRange.groupValues[3].toIntOrNull()
            val d2 = numericRange.groupValues[4].toIntOrNull()
            val m2 = numericRange.groupValues[5].toIntOrNull()?.minus(1)
            val y2Raw = numericRange.groupValues[6].toIntOrNull()
            if (d1 != null && m1 != null && m1 in 0..11 && d2 != null && m2 != null && m2 in 0..11) {
                val endY = y2Raw ?: y1Raw ?: if (mentionsLastYear) curYear - 1 else inferYearForMonth(m2, curMonth, curYear, d2, curDay)
                val startY = y1Raw ?: if (m1 > m2) endY - 1 else endY
                val s = dayStartMs(startY, m1, d1)
                val e = dayEndMs(endY, m2, d2)
                val lbl = if (m1 == m2) {
                    "od ${minOf(d1, d2)} do ${maxOf(d1, d2)} ${monthNamesGenitive[m1]}"
                } else {
                    "od $d1 ${monthNamesGenitive[m1]} do $d2 ${monthNamesGenitive[m2]}"
                }
                return JoiDateRangeSpec(minOf(s, e), maxOf(s, e), lbl)
            }
        }

        // 4. Części miesiąca: „z początku maja”, „z pierwszej/drugiej połowy maja”, „z połowy maja”, „z końca maja”
        val partOfMonthMatch = Regex(
            "(poczatku|poczatek|pierwszej polowy|drugiej polowy|polowy|srodka|konca|koncowki)\\s+([a-z]{3,12})(?:\\s+(20\\d{2}))?"
        ).find(f)
        if (partOfMonthMatch != null) {
            val partKey = partOfMonthMatch.groupValues[1]
            val mIdx = matchMonthIndex(partOfMonthMatch.groupValues[2])
            val explicitY = partOfMonthMatch.groupValues[3].toIntOrNull()
            if (mIdx != null) {
                val y = explicitY ?: if (mentionsLastYear) curYear - 1 else inferYearForMonth(mIdx, curMonth, curYear, null, curDay)
                val maxDay = maxDayInMonth(y, mIdx)
                val (dStart, dEnd, partLabel) = when {
                    partKey.startsWith("poczat") -> Triple(1, 10, "początek ${monthNamesGenitive[mIdx]}")
                    partKey.startsWith("pierwszej") -> Triple(1, 15, "pierwsza połowa ${monthNamesGenitive[mIdx]}")
                    partKey.startsWith("drugiej") -> Triple(16, maxDay, "druga połowa ${monthNamesGenitive[mIdx]}")
                    partKey.startsWith("polow") || partKey.startsWith("srodk") -> Triple(10, 20, "połowa ${monthNamesGenitive[mIdx]}")
                    else -> Triple(21, maxDay, "koniec ${monthNamesGenitive[mIdx]}")
                }
                return JoiDateRangeSpec(dayStartMs(y, mIdx, dStart), dayEndMs(y, mIdx, dEnd), "$partLabel $y")
            }
        }

        // 5. Zakres dni w jednym miesiącu (cyframi lub słownie), gdy miesiąc pada na końcu:
        //    np. „od 1 do 20 maja”, „między 1 a 20 maja”, „z okresu pierwszego do dwudziestego maja [2025]”
        val tokens = f.split(" ").filter { it.isNotBlank() }
        for (idx in tokens.indices) {
            val firstDayPair = readNumberAt(tokens, idx)?.takeIf { it.first in 1..31 } ?: continue
            val bridgeIdx = idx + firstDayPair.second
            val bridgeWord = tokens.getOrNull(bridgeIdx) ?: continue
            if (bridgeWord !in listOf("do", "a", "i")) continue
            val secondDayPair = readNumberAt(tokens, bridgeIdx + 1)?.takeIf { it.first in 1..31 } ?: continue
            val monthTokIdx = bridgeIdx + 1 + secondDayPair.second
            val mIdx = tokens.getOrNull(monthTokIdx)?.let { matchMonthIndex(it) } ?: continue
            val explicitY = tokens.getOrNull(monthTokIdx + 1)?.toIntOrNull()?.takeIf { it in 2015..2035 }
            val dLow = minOf(firstDayPair.first, secondDayPair.first)
            val dHigh = maxOf(firstDayPair.first, secondDayPair.first)
            val y = explicitY ?: if (mentionsLastYear) curYear - 1 else inferYearForMonth(mIdx, curMonth, curYear, dLow, curDay)
            return JoiDateRangeSpec(
                startMs = dayStartMs(y, mIdx, dLow),
                endMs = dayEndMs(y, mIdx, dHigh),
                spokenLabel = "od $dLow do $dHigh ${monthNamesGenitive[mIdx]} $y"
            )
        }

        // 6. Pojedyncza data cyfrowa DD.MM[.YYYY] (np. „z 14.05” lub „14.05.2025”)
        val numericSingle = Regex("\\b(\\d{1,2})[./](\\d{1,2})(?:[./](20\\d{2}))?\\b").find(f)
        if (numericSingle != null) {
            val day = numericSingle.groupValues[1].toIntOrNull()
            val monthOneBased = numericSingle.groupValues[2].toIntOrNull()
            val explicitY = numericSingle.groupValues[3].toIntOrNull()
            if (day != null && day in 1..31 && monthOneBased != null && monthOneBased in 1..12) {
                val mIdx = monthOneBased - 1
                val y = explicitY ?: if (mentionsLastYear) curYear - 1 else inferYearForMonth(mIdx, curMonth, curYear, day, curDay)
                return JoiDateRangeSpec(dayStartMs(y, mIdx, day), dayEndMs(y, mIdx, day), "$day ${monthNamesGenitive[mIdx]} $y")
            }
        }

        // 7. Punkty dat z nazwą miesiąca (np. „z okresu 1 maja do 20 maja [2024]”, „od 10 kwietnia do 5 maja”, „z 14 maja”, „w maju”)
        data class ParsedPoint(val explicitYear: Int?, val month: Int, val day: Int?)
        val points = ArrayList<ParsedPoint>()
        var i = 0
        while (i < tokens.size) {
            val maybeDay = readNumberAt(tokens, i)?.takeIf { it.first in 1..31 }
            val monthTokenIdx = if (maybeDay != null) i + maybeDay.second else i
            val mIdx = tokens.getOrNull(monthTokenIdx)?.let { matchMonthIndex(it) }
            if (mIdx != null) {
                val afterMonth = tokens.getOrNull(monthTokenIdx + 1)
                val explicitY = afterMonth?.toIntOrNull()?.takeIf { it in 2015..2035 }
                points.add(ParsedPoint(explicitY, mIdx, maybeDay?.first))
                i = if (explicitY != null) monthTokenIdx + 2 else monthTokenIdx + 1
                continue
            }
            i++
        }

        if (points.size >= 2) {
            val p1 = points[0]
            val p2 = points[1]
            val endY = p2.explicitYear ?: p1.explicitYear
                ?: if (mentionsLastYear) curYear - 1 else inferYearForMonth(p2.month, curMonth, curYear, p2.day, curDay)
            val startY = p1.explicitYear ?: if (p1.month > p2.month) endY - 1 else endY

            val start = if (p1.day != null) dayStartMs(startY, p1.month, p1.day) else monthStartMs(startY, p1.month)
            val end = if (p2.day != null) dayEndMs(endY, p2.month, p2.day) else monthEndMs(endY, p2.month)
            val label = when {
                p1.day != null && p2.day != null && p1.month == p2.month ->
                    "od ${minOf(p1.day, p2.day)} do ${maxOf(p1.day, p2.day)} ${monthNamesGenitive[p1.month]} $endY"
                p1.day != null && p2.day != null ->
                    "od ${p1.day} ${monthNamesGenitive[p1.month]} do ${p2.day} ${monthNamesGenitive[p2.month]} $endY"
                else ->
                    "od ${monthNamesGenitive[p1.month]} do ${monthNamesGenitive[p2.month]} $endY"
            }
            return JoiDateRangeSpec(minOf(start, end), maxOf(start, end), label)
        }

        if (points.size == 1) {
            val p = points[0]
            val y = p.explicitYear ?: if (mentionsLastYear) curYear - 1 else inferYearForMonth(p.month, curMonth, curYear, p.day, curDay)
            return if (p.day != null) {
                JoiDateRangeSpec(
                    startMs = dayStartMs(y, p.month, p.day),
                    endMs = dayEndMs(y, p.month, p.day),
                    spokenLabel = "${p.day} ${monthNamesGenitive[p.month]} $y"
                )
            } else {
                monthBoundsSpec(y, p.month, "${monthNamesGenitive[p.month]} $y")
            }
        }

        // 8. Sam rok („z 2024 roku”, „z zeszłego roku”)
        if (mentionsLastYear) {
            val y = curYear - 1
            return JoiDateRangeSpec(dayStartMs(y, Calendar.JANUARY, 1), dayEndMs(y, Calendar.DECEMBER, 31), "$y rok")
        }
        val yearOnly = Regex("\\b(20[1-3]\\d)\\s*(?:roku|rok)?\\b").find(f)?.groupValues?.get(1)?.toIntOrNull()
        if (yearOnly != null && (f.contains(" z ") || f.startsWith("z ") || f.contains("w ") || f.contains("roku"))) {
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

    private fun inferYearForMonth(
        targetMonth: Int,
        curMonth: Int,
        curYear: Int,
        targetDay: Int?,
        curDay: Int
    ): Int {
        if (targetMonth > curMonth) return curYear - 1
        if (targetMonth == curMonth && targetDay != null && targetDay > curDay) return curYear - 1
        return curYear
    }

    private fun maxDayInMonth(year: Int, month: Int): Int {
        val cal = Calendar.getInstance(Locale.US).apply { set(year, month, 1) }
        return cal.getActualMaximum(Calendar.DAY_OF_MONTH)
    }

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
            val safeDay = day.coerceIn(1, maxDayInMonth(year, month))
            set(year, month, safeDay, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun dayEndMs(year: Int, month: Int, day: Int): Long =
        Calendar.getInstance(Locale.US).apply {
            val safeDay = day.coerceIn(1, maxDayInMonth(year, month))
            set(year, month, safeDay, 23, 59, 59)
            set(Calendar.MILLISECOND, 999)
        }.timeInMillis

    private fun monthStartMs(year: Int, month: Int): Long = dayStartMs(year, month, 1)

    private fun monthEndMs(year: Int, month: Int): Long = dayEndMs(year, month, maxDayInMonth(year, month))

    private fun monthBoundsSpec(year: Int, month: Int, label: String): JoiDateRangeSpec =
        JoiDateRangeSpec(monthStartMs(year, month), monthEndMs(year, month), label)
}
