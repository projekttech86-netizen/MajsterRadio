package pl.majsterradio

import java.util.Locale

/**
 * Twarda domena wyszukiwania wyznaczona przez lokalny mózg JOI 4.0:
 * - STRICT_POLISH_RADIO: absolutny zakaz przełączania na podcasty (szuka tylko w polskich stacjach),
 * - STRICT_POLISH_PODCAST: absolutny zakaz przełączania na stacje radiowe (szuka tylko w polskich podcastach),
 * - AUTO_CONTEXT: brak jawnego słowa kluczowego — decyduje kontekst i katalog.
 */
enum class JoiMediaDomainLock {
    STRICT_POLISH_RADIO,
    STRICT_POLISH_PODCAST,
    AUTO_CONTEXT
}

/**
 * Wynik analizy wstępnej JOI 4.0 (korekta fonetyczna STT + analiza kontekstu aktywnego odtwarzacza + mur domenowy).
 */
data class JoiBrain4Interpretation(
    val originalRaw: String,
    val repairedRaw: String,
    val repairedFolded: String,
    val domainLock: JoiMediaDomainLock,
    val cleanedStationOrPodcastQuery: String,
    val contextualEpisodeNumber: Int? = null,
    val isBlockedBareNoiseWord: Boolean = false,
    val repairNotes: List<String> = emptyList()
)

/**
 * Lokalny Mózg Semantyczny i Kontekstowy JOI 4.0 (100% Offline, zero zewnętrznych API).
 *
 * Zbudowany i trenowany bezpośrednio na rzeczywistych logach użytkownika:
 * 1. Naprawia typowe błędy polskiego Google STT na słuchawkach BT („czewin” -> „przewin”,
 *    „podczas” -> „podcast”, „przedni odcinek” -> „poprzedni odcinek”, „pisz/śpisz” -> „scisz”).
 * 2. Rozumie ucięte przez mikrofon BT początki zdań na podstawie tego, co AKTUALNIE GRA w odtwarzaczu
 *    (niezależnie od otwartej zakładki UI): np. samo „o 5 minut” lub sam numer „618” podczas słuchania podcastu.
 * 3. Stawia żelazny mur między polskimi stacjami radiowymi a polskimi podcastami oraz blokuje
 *    przypadkowe podcasty obcojęzyczne (hiszpańskie, angielskie itp.).
 */
object JoiLocalBrain4 {

    /**
     * Wielowyrazowe prefiksy oznaczające na 100% domenę RADIOWĄ — są wycinane z zapytania,
     * aby do wyszukiwarki trafiła czysta nazwa stacji (np. „Radio ZET na Święta”, a nie „radiowa radio zet”).
     */
    private val radioDomainPhrases = listOf(
        "stacje radiowa", "stacja radiowa", "stacji radiowej",
        "stacje muzyczna", "stacja muzyczna", "stacji muzycznej",
        "rozglosnie radiowa", "rozglosnia radiowa", "rozglosnie", "rozglosnia",
        "audycje radiowa", "audycja radiowa", "kanal radiowy", "kanalu radiowego",
        "polskie radio", "polska stacje", "polska stacja", "stacje fm", "stacja fm"
    )

    /**
     * Wielowyrazowe prefiksy oznaczające na 100% domenę PODCASTOWĄ.
     */
    private val podcastDomainPhrases = listOf(
        "kanal podcastowy", "kanalu podcastowego", "audycje podcastowa",
        "polski podcast", "polskie podcasty", "podcasty polskie", "seria podcastow"
    )

    /**
     * Markery jednoznacznie wskazujące polską markę radiową (nawet gdy użytkownik nie powie słowa „radio”,
     * np. „RMF FM na święta”, „Eska Rock”, „Złote Przeboje”, „Antyradio”, „TOK FM”).
     */
    private val knownPolishRadioBrands = listOf(
        "rmf", "radio zet", "zet na swieta", "zet gold", "chillizet", "chilli zet",
        "meloradio", "melo radio", "eska", "vox fm", "zlote przeboje", "antyradio",
        "anty radio", "tok fm", "radio 357", "357", "nowy swiat", "radio kolor",
        "radio plus", "radio pogoda", "muzo", "supernova", "radio wawa", "radio maryja",
        "radio kierowcow", "jedynka", "trojka", "czworka", "pr24", "kampus", "radio fama"
    )

    /**
     * Samotne słowa z uciętego STT, których NIGDY nie wolno wyszukiwać jako tytułu podcastu ani stacji
     * (zapobiega włączaniu „Radio Naukowe” po uciętym „stację radiową” albo „Odcinek po odcinku” po „odcinek”).
     */
    private val blockedBareNoiseQueries = setOf(
        "radio", "radia", "radiowa", "radiowe", "radiowy",
        "stacja", "stacje", "stacji", "muzyczna", "rozglosnia",
        "podcast", "podcasty", "podczas", "odcinek", "odcinki", "odcinka",
        "minuta", "minute", "minuty", "minut", "sekund", "sekundy", "godzina",
        "wlacz", "pusc", "odpal", "przelacz", "zmien", "znajdz"
    )

    /**
     * Sprawdza, czy w odtwarzaczu faktycznie załadowany/odtwarzany jest podcast —
     * całkowicie niezależnie od tego, jaką zakładkę użytkownik ogląda na ekranie smartfona!
     */
    fun isPodcastActuallyActiveInPlayer(): Boolean {
        return RadioCommander.isPodcastMode || RadioCommander.currentEpisodeItem != null
    }

    /**
     * Główny potok rozumienia JOI 4.0 dla pojedynczej hipotezy STT.
     */
    fun analyzeCandidate(
        rawPhrase: String,
        foreignRequested: Boolean = false
    ): JoiBrain4Interpretation {
        val notes = ArrayList<String>(3)
        var workingFolded = JoiPolishGrammarCatalog.stripLeadingFillers(
            JoiPolishGrammarCatalog.foldPl(rawPhrase)
        )

        if (workingFolded.isBlank()) {
            return JoiBrain4Interpretation(
                originalRaw = rawPhrase,
                repairedRaw = rawPhrase,
                repairedFolded = "",
                domainLock = JoiMediaDomainLock.AUTO_CONTEXT,
                cleanedStationOrPodcastQuery = "",
                isBlockedBareNoiseWord = true
            )
        }

        val podcastActiveNow = isPodcastActuallyActiveInPlayer()

        // 1. Naprawa fonetycznych przekręceń Google STT z prawdziwych logów BT
        val (phoneticFixed, phoneticNote) = repairPhoneticSttErrors(workingFolded, podcastActiveNow)
        if (phoneticNote != null) {
            workingFolded = phoneticFixed
            notes.add(phoneticNote)
        }

        // 2. Kontekstowe dopełnianie uciętych komend podczas słuchania podcastu:
        //    - ucięte „o 5 minut” / „do 5 minuty” -> dopisuje „przewin ...”
        //    - samotna liczba np. „618” podczas słuchania odcinka #619 -> odcinek nr 618 bieżącego podcastu!
        var contextualEpNum: Int? = null
        if (podcastActiveNow) {
            val bareDurationSeek = looksLikeClippedPodcastSeek(workingFolded)
            if (bareDurationSeek != null) {
                workingFolded = bareDurationSeek
                notes.add("ctx_seek_repair->$bareDurationSeek")
            } else {
                val bareNum = Regex("^(\\d{1,4})$").find(workingFolded)?.groupValues?.get(1)?.toIntOrNull()
                if (bareNum != null && bareNum in 1..2500 && bareNum != 357) {
                    contextualEpNum = bareNum
                    notes.add("ctx_episode_num->$bareNum")
                }
            }
        }

        // 3. Wyznaczenie twardej domeny: POLSKIE RADIO vs POLSKI PODCAST
        val domainLock = resolveDomainLock(workingFolded)

        // 4. Wyciągnięcie czystej nazwy stacji lub podcastu (bez śmieci typu „stację radiową”, „podczas” itp.)
        val cleanedQuery = extractCleanTargetQuery(workingFolded, domainLock)

        // 5. Ochrona przed uruchomieniem losowego podcastu/stacji z pojedynczego uciętego słowa („radiową”, „odcinek”, „minut”)
        val isBareNoise = cleanedQuery.isBlank() ||
            cleanedQuery in blockedBareNoiseQueries ||
            (!foreignRequested && Regex("^o?\\s*\\d+\\s*(min|sek|godz).*").matches(cleanedQuery))

        return JoiBrain4Interpretation(
            originalRaw = rawPhrase,
            repairedRaw = workingFolded,
            repairedFolded = workingFolded,
            domainLock = domainLock,
            cleanedStationOrPodcastQuery = cleanedQuery,
            contextualEpisodeNumber = contextualEpNum,
            isBlockedBareNoiseWord = isBareNoise,
            repairNotes = notes
        )
    }

    /**
     * Naprawia udokumentowane w logach błędy słuchawkowe Google STT.
     */
    private fun repairPhoneticSttErrors(
        folded: String,
        podcastActiveNow: Boolean
    ): Pair<String, String?> {
        var s = folded

        // Samotne „pisz” / „spisz” / „cisz” (ucięte „ścisz” z logu #4)
        if (s == "pisz" || s == "spisz" || s == "cisz" || s == "sciszaj") {
            return "scisz" to "stt:pisz->scisz"
        }

        // Przekręcone „przewiń”: „czewin”, „czewim”, „trzewin”, „przepij”, „film do przodu”
        val seekTypoRegex = Regex("^(czewin|czewim|trzewin|przewim|przepij|przebij|przemin)\\b")
        if (seekTypoRegex.containsMatchIn(s)) {
            s = s.replaceFirst(seekTypoRegex, "przewin")
            return s to "stt:seek_verb->przewin"
        }
        if (s.startsWith("film do przodu")) {
            s = s.replaceFirst("film do przodu", "przewin do przodu")
            return s to "stt:film->przewin"
        }
        if (s.startsWith("kopnij o ")) {
            s = s.replaceFirst("kopnij o ", "cofnij o ")
            return s to "stt:kopnij->cofnij"
        }

        // Ucięty „poprzedni odcinek” -> „przedni odcinek” / „badz poprzedni odcinek” (z logu #13 i #14)
        if (s == "przedni odcinek" || s.endsWith(" przedni odcinek") || s == "badz poprzedni odcinek") {
            return "poprzedni odcinek" to "stt:przedni->poprzedni_odcinek"
        }
        if (s == "stepny odcinek" || s.endsWith(" stepny odcinek")) {
            return "nastepny odcinek" to "stt:stepny->nastepny_odcinek"
        }

        // Typowy błąd Google STT: „podczas [Nazwa]” zamiast „podcast [Nazwa]” (z logu #16: „podczas Przemek górczyk”)
        val podczasAsPodcast = Regex("^(?:wlacz\\s+|pusc\\s+|odpal\\s+)?podczas\\s+(.+)$").find(s)
        if (podczasAsPodcast != null) {
            val tail = podczasAsPodcast.groupValues[1]
            // Nie ruszamy prawdziwego zdania czasowego typu „podczas jazdy”, ale nazwy kanałów naprawiamy
            if (!tail.startsWith("jazdy") && !tail.startsWith("biegania") && !tail.startsWith(" snu")) {
                return "wlacz podcast $tail" to "stt:podczas->podcast"
            }
        }

        // „łącz [X]” (ucięte „włącz”)
        if (s.startsWith("lacz ") && s.length >= 8) {
            return "wlacz ${s.removePrefix("lacz ").trim()}" to "stt:lacz->wlacz"
        }

        // Samotne „odcinek” gdy gra podcast -> nic nie rób z katalogiem
        if (podcastActiveNow && s == "odcinek") {
            return s to "ctx:bare_odcinek_blocked"
        }

        return s to null
    }

    /**
     * Wykrywa ucięte przez słuchawki BT komendy przewijania czasu (np. samo „o 5 minut”, „5 minut do przodu”,
     * „do 10 minuty”), aby NIGDY nie trafiły do wyszukiwarki podcastów.
     */
    private fun looksLikeClippedPodcastSeek(folded: String): String? {
        if (folded.startsWith("przewin") || folded.startsWith("cofnij") ||
            folded.startsWith("skocz") || folded.startsWith("ustaw") ||
            folded.contains("wylacz za ") || folded.contains("uspij") || folded.contains("timer")
        ) {
            return null
        }

        // Np. „o 5 minut”, „o 30 sekund”, „o jedna minute”
        if (Regex("^o\\s+(\\d{1,3}|[a-z]+)\\s*(min|sek|godz).*").matches(folded)) {
            return "przewin $folded"
        }
        // Np. „do 5 minuty”, „do 10:00 minuty”, „do piatej minuty”
        if (Regex("^do\\s+(\\d{1,3}(?::\\d{2})?|[a-z]+)\\s*(min|sek|godz).*").matches(folded)) {
            return "przewin $folded"
        }
        // Np. „5 minut do przodu” / „2 minuty do tylu”
        if (Regex("^(\\d{1,3}|[a-z]+)\\s*(min|sek)[a-z]*\\s+do\\s+(przodu|tylu)$").matches(folded)) {
            return if (folded.endsWith("tylu")) "cofnij o $folded" else "przewin o $folded"
        }
        return null
    }

    /**
     * Rozstrzyga twardą blokadę domeny: Radio vs Podcast.
     */
    private fun resolveDomainLock(folded: String): JoiMediaDomainLock {
        val padded = " $folded "

        // Wyjątek: „Radio Naukowe” to słynny polski podcast!
        if (folded.contains("radio naukowe") || folded.contains("radia naukowego")) {
            return JoiMediaDomainLock.STRICT_POLISH_PODCAST
        }

        val hasExplicitPodcastWord = podcastDomainPhrases.any { folded.contains(it) } ||
            padded.contains(" podcast ") || padded.contains(" podcasty ") ||
            padded.contains(" podcastu ") || padded.contains(" podkast ") ||
            padded.contains(" odcinek ") || padded.contains(" odcinki ")

        val hasExplicitRadioPhrase = radioDomainPhrases.any { folded.contains(it) } ||
            padded.contains(" radio ") || padded.contains(" radia ") ||
            padded.contains(" stacje ") || padded.contains(" stacja ") ||
            padded.contains(" radiowa ") || padded.contains(" fm ")

        if (hasExplicitRadioPhrase && !hasExplicitPodcastWord) {
            return JoiMediaDomainLock.STRICT_POLISH_RADIO
        }
        if (hasExplicitPodcastWord && !hasExplicitRadioPhrase) {
            return JoiMediaDomainLock.STRICT_POLISH_PODCAST
        }

        // Marki radiowe wypowiedziane bez słowa „radio” (np. „RMF FM na święta”, „Zet na święta”)
        if (!hasExplicitPodcastWord && knownPolishRadioBrands.any { brand ->
                folded == brand || folded.startsWith("$brand ") || padded.contains(" $brand ")
            }
        ) {
            return JoiMediaDomainLock.STRICT_POLISH_RADIO
        }

        return JoiMediaDomainLock.AUTO_CONTEXT
    }

    /**
     * Czyści zapytanie ze wszystkich czasowników i określników typu medium („włącz stację radiową Radio ZET na święta” -> „radio zet na swieta”).
     */
    private fun extractCleanTargetQuery(folded: String, domain: JoiMediaDomainLock): String {
        var q = folded.trim()

        // Usunięcie czasowników uruchomienia
        for (verb in JoiPolishGrammarCatalog.playVerbs.sortedByDescending { it.length }) {
            if (q.startsWith("$verb ")) {
                q = q.removePrefix("$verb ").trim()
                break
            }
        }
        q = q.removePrefix("mi ").removePrefix("teraz ").removePrefix("na ").trim()

        // Usunięcie pełnych zwrotów domenowych („stację radiową”, „stację muzyczną”, „rozgłośnię” itd.)
        for (phrase in (radioDomainPhrases + podcastDomainPhrases).sortedByDescending { it.length }) {
            if (q == phrase) return ""
            if (q.startsWith("$phrase ")) {
                q = q.removePrefix("$phrase ").trim()
            }
        }

        if (domain == JoiMediaDomainLock.STRICT_POLISH_RADIO) {
            q = q.removePrefix("stacje ")
                .removePrefix("stacja ")
                .removePrefix("radiowa ")
                .removePrefix("muzyczna ")
                .removePrefix("rozglosnie ")
                .trim()
            // Naprawa częstego błędu STT: „radio z na święta” -> „radio zet na święta”
            if (q.startsWith("radio z ")) {
                q = "radio zet " + q.removePrefix("radio z ").trim()
            } else if (q == "radio z") {
                q = "radio zet"
            }
        } else if (domain == JoiMediaDomainLock.STRICT_POLISH_PODCAST) {
            if (!q.startsWith("radio naukowe")) {
                q = q.removePrefix("podcast ")
                    .removePrefix("podkast ")
                    .removePrefix("kanal ")
                    .trim()
            }
        }

        return q.trim()
    }

    /**
     * Dodatkowy filtr bezpieczeństwa JOI 4.0 odrzucający obcojęzyczne podcasty (hiszpańskie, angielskie, niemieckie),
     * które czasem prześlizgują się przez polski sklep iTunes (np. „10 minutos con Jesús”, „618MetroSports Show”).
     */
    fun isStrictlyPolishPodcastCandidate(preset: PodcastPreset): Boolean {
        val rawSample = " ${preset.name.lowercase(Locale("pl", "PL"))} ${preset.subtitle.lowercase(Locale("pl", "PL"))} "
        val hasPolishChars = rawSample.any { it in "ąćęłńóśźż" }
        if (hasPolishChars) return true

        val foreignRedFlags = listOf(
            " minutos ", " con ", " jesus", " la ", " el ", " los ", " del ", " para ",
            "metrosports", " sports show", " show ", " episode ", " season ", " with ",
            " the ", " daily ", " news ", " podcast about ", " hosted by ", " morning "
        )
        val normSample = " ${JoiPolishGrammarCatalog.foldPl("${preset.name} ${preset.subtitle}")} "
        if (foreignRedFlags.any { normSample.contains(it) }) return false

        return OnlineCatalogRepository.isPolishPodcast(preset.name, preset.subtitle, preset.feedUrl)
    }
}
