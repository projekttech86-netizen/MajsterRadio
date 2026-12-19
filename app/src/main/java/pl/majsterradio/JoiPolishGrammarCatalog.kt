package pl.majsterradio

import java.text.Normalizer
import java.util.Locale

/**
 * Kompletny katalog polskich komend, mowy potocznej, skrótów, gatunków
 * i typowych przekręceń Google STT dla Joi 3.0.
 *
 * Moduł celowo nie ma zależności od reszty projektu — służy jako czyste
 * źródło prawdy dla JoiNluRouter, JoiContextSearchEngine i JoiTimeAndDateParser.
 */
enum class JoiIntentKey {
    // Podstawowe sterowanie
    PLAY_RESUME,
    PAUSE_STOP,
    VOLUME_UP,
    VOLUME_DOWN,
    VOLUME_MAX,
    VOLUME_MUTE,
    VOLUME_UNMUTE,
    VOLUME_SET_PERCENT,
    VOLUME_DELTA_PERCENT,
    VOLUME_HALF_DOWN,
    VOLUME_QUARTER_DOWN,

    // Radio na żywo i RDS
    RADIO_PLAY_STATION,
    RADIO_NEXT,
    RADIO_PREV,
    RADIO_PLAY_FAVORITE,
    RADIO_FAVORITE_ADD,
    RADIO_FAVORITE_REMOVE,
    RADIO_PLAY_BY_GENRE,
    RADIO_PLAY_BY_REGION,
    RADIO_FIND_NOW_PLAYING_TRACK,
    RADIO_WHAT_IS_PLAYING,
    RADIO_RDS_HISTORY,
    RADIO_EPG_SCHEDULE,

    // Podcasty i Offline
    PODCAST_PLAY,
    PODCAST_RESUME_LAST,
    PODCAST_PLAY_LATEST,
    PODCAST_NEXT_EPISODE,
    PODCAST_PREV_EPISODE,
    PODCAST_PLAY_BY_NUMBER,
    PODCAST_PLAY_BY_DATE,
    PODCAST_MARK_COMPLETED,
    PODCAST_DOWNLOAD_OFFLINE,
    PODCAST_PLAY_OFFLINE,
    PODCAST_LIST_OFFLINE,

    // Wyszukiwarka kontekstowa i paginacja
    SEARCH_SIMILAR_TOPIC,
    SEARCH_TOPIC_PODCASTS,
    DIALOG_SELECT_INDEX,
    DIALOG_MORE_RESULTS,
    DIALOG_CANCEL,

    // Przewijanie, prędkość i wyłącznik czasowy
    SEEK_ABSOLUTE,
    SEEK_RELATIVE_FORWARD,
    SEEK_RELATIVE_BACKWARD,
    SEEK_RESTART,
    SPEED_FASTER,
    SPEED_SLOWER,
    SPEED_SET,
    SPEED_NORMAL,
    SLEEP_TIMER_SET,
    SLEEP_TIMER_END_OF_EPISODE,
    SLEEP_TIMER_CANCEL,

    // System i uczenie
    LEARN_ALIAS,
    SET_GUARD_SENSITIVITY,
    UNKNOWN
}

object JoiPolishGrammarCatalog {

    /**
     * Szybka normalizacja tekstu do dopasowań: małe litery, bez polskich znaków,
     * ujednolicone spacje i usunięte znaki interpunkcyjne poza cyframi, kropką i procentem.
     */
    fun foldPl(raw: String): String {
        val lower = raw.lowercase(Locale("pl", "PL"))
            .replace('ł', 'l')
            .replace('ą', 'a')
            .replace('ć', 'c')
            .replace('ę', 'e')
            .replace('ń', 'n')
            .replace('ó', 'o')
            .replace('ś', 's')
            .replace('ź', 'z')
            .replace('ż', 'z')
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
            .replace("\\p{InCombiningDiacriticalMarks}+".toRegex(), "")
        return decomposed
            .replace("[^a-z0-9%.,:/\\s-]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()
    }

    /**
     * Słowa-wypełniacze na początku wypowiedzi, które NLU może bezpiecznie odrzucić.
     */
    val leadingFillers: List<String> = listOf(
        "hej joi", "ej joi", "joi", "dzoj", "joy", "dzoju",
        "prosze", "prosilbym", "mozesz", "moglabys", "wez", "wez mi",
        "szybko", "sluchaj", "ej", "hej", "halo", "ok", "dobra"
    )

    /**
     * Czasowniki uruchamiające odtwarzanie (mowa potoczna + przekręcenia STT).
     */
    val playVerbs: List<String> = listOf(
        "wlacz", "wlaczaj", "pusc", "puszczaj", "odpal", "odpalaj",
        "wrzuc", "daj", "zapodaj", "przelacz na", "zmien na",
        "przerzuc na", "ustaw na", "chce posluchac", "posluchajmy",
        "zagraj", "otworz", "uruchom", "odtworz", "wskocz na"
    )

    /**
     * Aliasy najpopularniejszych polskich stacji radiowych + typowe błędy Google STT.
     * Klucz: znormalizowany alias/przekręcenie -> Wartość: kanoniczna fraza wyszukiwania stacji.
     */
    val stationAliases: Map<String, String> = mapOf(
        // RMF
        "rmf" to "RMF FM",
        "rmfka" to "RMF FM",
        "rmf ka" to "RMF FM",
        "er em ef" to "RMF FM",
        "rmf fm" to "RMF FM",
        "rmf max" to "RMF MAXX",
        "rmf maxx" to "RMF MAXX",
        "rmf maks" to "RMF MAXX",
        "rmf classic" to "RMF Classic",
        "rmf klasyk" to "RMF Classic",
        "rmf 24" to "RMF24",
        // Radio ZET
        "zet" to "Radio ZET",
        "zetka" to "Radio ZET",
        "zetke" to "Radio ZET",
        "z ka" to "Radio ZET",
        "radio z" to "Radio ZET",
        "radio zet" to "Radio ZET",
        // Eska
        "eska" to "Radio Eska",
        "eske" to "Radio Eska",
        "eski" to "Radio Eska",
        "eska rock" to "Eska Rock",
        "eske rock" to "Eska Rock",
        "eska 2" to "Eska2",
        // 357 i Nowy Świat
        "357" to "Radio 357",
        "3 5 7" to "Radio 357",
        "trzysta piecdziesiat siedem" to "Radio 357",
        "radio 357" to "Radio 357",
        "nowy swiat" to "Radio Nowy Świat",
        "rnś" to "Radio Nowy Świat",
        "rns" to "Radio Nowy Świat",
        // TOK FM
        "tok fm" to "TOK FM",
        "tokfm" to "TOK FM",
        "tok efem" to "TOK FM",
        "talk fm" to "TOK FM",
        "tok" to "TOK FM",
        // Złote Przeboje / Pogoda / Antyradio / Vox / Muzo
        "zlote" to "Radio Złote Przeboje",
        "zlotych" to "Radio Złote Przeboje",
        "zlote przeboje" to "Radio Złote Przeboje",
        "pogoda" to "Radio Pogoda",
        "antyradio" to "Antyradio",
        "anty radio" to "Antyradio",
        "vox" to "VOX FM",
        "voks" to "VOX FM",
        "vox fm" to "VOX FM",
        "muzo" to "Muzo.fm",
        "muzo fm" to "Muzo.fm",
        "chillizet" to "ChilliZET",
        "chilli zet" to "ChilliZET",
        "cili zet" to "ChilliZET",
        "meloradio" to "Meloradio",
        "melo radio" to "Meloradio",
        "plus" to "Radio Plus",
        "radio plus" to "Radio Plus",
        "wawa" to "Radio SuperNova",
        "supernova" to "Radio SuperNova",
        // Polskie Radio
        "jedynka" to "Polskie Radio Jedynka",
        "jedynke" to "Polskie Radio Jedynka",
        "dwojka" to "Polskie Radio Dwójka",
        "dwojke" to "Polskie Radio Dwójka",
        "trojka" to "Polskie Radio Trójka",
        "trojke" to "Polskie Radio Trójka",
        "czworka" to "Polskie Radio Czwórka",
        "czworke" to "Polskie Radio Czwórka",
        "pr24" to "Polskie Radio 24",
        "polskie radio 24" to "Polskie Radio 24",
        "kierowcow" to "Polskie Radio Kierowców",
        "radio kierowcow" to "Polskie Radio Kierowców"
    )

    /**
     * Bezpośrednie frazy sterowania i zapytań (dopasowanie po foldPl).
     */
    val directPhrases: Map<JoiIntentKey, List<String>> = mapOf(
        // Odtwarzanie
        JoiIntentKey.PAUSE_STOP to listOf(
            "pauza", "pauze", "pauzuj", "stop", "stopuj", "zatrzymaj",
            "cisza", "stoj", "wstrzymaj", "wylacz dzwiek", "ucisz", "dosyc", "wystarczy"
        ),
        JoiIntentKey.PLAY_RESUME to listOf(
            "graj", "graj dalej", "wznow", "wznowic", "lec dalej", "lec",
            "kontynuuj", "odtwarzaj", "pusc dalej", "jedz dalej", "odpal dalej"
        ),

        // Głośność
        JoiIntentKey.VOLUME_UP to listOf(
            "glosniej", "podglosnij", "podglos", "daj glosniej", "zglosnij",
            "zrob glosniej", "podkrec", "podkrec glosnosc", "troche glosniej"
        ),
        JoiIntentKey.VOLUME_DOWN to listOf(
            "ciszej", "scisz", "sciszaj", "przyscisz", "przykrec",
            "przykrec troche", "daj ciszej", "zrob ciszej", "troche ciszej"
        ),
        JoiIntentKey.VOLUME_MAX to listOf(
            "na maksa", "na maxa", "na full", "na ful", "maksymalna glosnosc",
            "glosnosc na maksa", "daj na maksa", "do oporu", "glosnosc 100"
        ),
        JoiIntentKey.VOLUME_MUTE to listOf(
            "wycisz", "wyciszenie", "zero dzwieku", "glosnosc zero", "mutuj", "mute"
        ),
        JoiIntentKey.VOLUME_UNMUTE to listOf(
            "odcisz", "przywroc dzwiek", "wlacz dzwiek", "unmute"
        ),
        JoiIntentKey.VOLUME_HALF_DOWN to listOf(
            "scisz o polowe", "o polowe ciszej", "zmniejsz o polowe", "przykrec o polowe", "na pol"
        ),
        JoiIntentKey.VOLUME_QUARTER_DOWN to listOf(
            "scisz o cwierc", "o cwierc ciszej", "zmniejsz o cwierc", "scisz o jedna czwarta"
        ),

        // Radio: nawigacja, ulubione, RDS
        JoiIntentKey.RADIO_NEXT to listOf(
            "nastepna stacja", "nastepne radio", "przerzuc dalej", "zmien stacje",
            "przelacz dalej", "inna stacja", "kolejna stacja", "stacja dalej"
        ),
        JoiIntentKey.RADIO_PREV to listOf(
            "poprzednia stacja", "poprzednie radio", "wroc do poprzedniej",
            "cofnij stacje", "poprzednia", "wroc do poprzedniego radia"
        ),
        JoiIntentKey.RADIO_PLAY_FAVORITE to listOf(
            "wlacz moje ulubione radio", "moje ulubione radio", "pusc ulubione radio",
            "wlacz ulubiona stacje", "moje ulubione"
        ),
        JoiIntentKey.RADIO_FAVORITE_ADD to listOf(
            "dodaj te stacje do ulubionych", "dodaj do ulubionych", "zapisz do ulubionych",
            "polub te stacje", "dodaj radio do ulubionych", "lubie te stacje"
        ),
        JoiIntentKey.RADIO_FAVORITE_REMOVE to listOf(
            "usun z ulubionych", "wyrzuc z ulubionych", "usun te stacje z ulubionych",
            "odlub te stacje", "skasuj z ulubionych"
        ),
        JoiIntentKey.RADIO_WHAT_IS_PLAYING to listOf(
            "co teraz gra", "co leci", "co teraz leci", "kto to spiewa",
            "kto spiewa", "jaki to utwor", "co to za piosenka", "jaka to piosenka",
            "jaki tytul", "jaki to kawalek", "co to za kawalek", "kto to gra"
        ),
        JoiIntentKey.RADIO_RDS_HISTORY to listOf(
            "co lecialo przed chwila", "co bylo przed chwila", "poprzedni utwor",
            "poprzednia piosenka", "historia utworow", "historia rds", "co gralo wczesniej"
        ),
        JoiIntentKey.RADIO_EPG_SCHEDULE to listOf(
            "jaka jest ramowka", "ramowka", "co teraz w programie",
            "jaka audycja", "co to za audycja", "kto prowadzi audycje"
        ),

        // Podcasty: nawigacja i Offline
        JoiIntentKey.PODCAST_RESUME_LAST to listOf(
            "dokoncz ostatni podcast", "wznow ostatni podcast", "ostatni podcast",
            "wroc do podcastu", "kontynuuj podcast", "pusc ostatni podcast"
        ),
        JoiIntentKey.PODCAST_NEXT_EPISODE to listOf(
            "nastepny odcinek", "kolejny odcinek", "pusc kolejny", "kolejny",
            "nastepny", "przelacz na nastepny odcinek", "odcinek dalej"
        ),
        JoiIntentKey.PODCAST_PREV_EPISODE to listOf(
            "poprzedni odcinek", "cofnij do poprzedniego odcinka", "wroc do poprzedniego odcinka",
            "poprzedni", "wczesniejszy odcinek"
        ),
        JoiIntentKey.PODCAST_MARK_COMPLETED to listOf(
            "oznacz jako odsluchane", "oznacz jako ukonczone", "zalicz odcinek",
            "odsluchane", "juz to sluchalem", "oznacz odcinek jako odsluchany"
        ),
        JoiIntentKey.PODCAST_PLAY_OFFLINE to listOf(
            "wlacz cos z offline", "pusc cos z offline", "odpal offline",
            "sluchaj offline", "pusc pobrane", "wlacz pobrany odcinek"
        ),
        JoiIntentKey.PODCAST_LIST_OFFLINE to listOf(
            "co mam pobrane offline", "co mam offline", "jakie mam pobrane odcinki",
            "lista offline", "pokaz pobrane", "co jest na dysku"
        ),

        // Wyszukiwarka kontekstowa i dialog
        JoiIntentKey.SEARCH_SIMILAR_TOPIC to listOf(
            "podaj odcinek o podobnym temacie", "odcinek o podobnym temacie",
            "cos podobnego", "podobny temat", "w podobnym klimacie",
            "znajdz podobny odcinek", "cos w tym stylu", "podobny podcast"
        ),
        JoiIntentKey.DIALOG_MORE_RESULTS to listOf(
            "podaj inne", "inne", "kolejne", "nastepne propozycje", "cos innego",
            "jeszcze inne", "pokaz inne", "nastepne", "kolejna paczka", "dalej", "wiecej"
        ),
        JoiIntentKey.DIALOG_CANCEL to listOf(
            "anuluj", "niewazne", "zostaw", "nic", "wyjdz", "zamknij",
            "dziekuje wystarczy", "zapomnij", "nie chce", "odwolaj"
        ),

        // Przewijanie, prędkość, timer
        JoiIntentKey.SEEK_RESTART to listOf(
            "wroc na poczatek", "na poczatek", "od zera", "od nowa",
            "od poczatku", "zacznij od poczatku", "przewin na poczatek"
        ),
        JoiIntentKey.SPEED_FASTER to listOf(
            "przyspiesz", "szybciej", "troche szybciej", "zwieksz predkosc"
        ),
        JoiIntentKey.SPEED_SLOWER to listOf(
            "zwolnij", "wolniej", "troche wolniej", "zmniejsz predkosc"
        ),
        JoiIntentKey.SPEED_NORMAL to listOf(
            "normalna predkosc", "predkosc normalna", "predkosc jeden", "zwykla predkosc"
        ),
        JoiIntentKey.SLEEP_TIMER_END_OF_EPISODE to listOf(
            "wylacz po tym odcinku", "zatrzymaj po tym odcinku",
            "uspij po odcinku", "wylacz na koncu odcinka", "koniec po odcinku"
        ),
        JoiIntentKey.SLEEP_TIMER_CANCEL to listOf(
            "anuluj wylacznik", "wylacz timer", "anuluj timer",
            "usun wylacznik czasowy", "nie wylaczaj", "skasuj timer"
        )
    )

    /**
     * Wzorce fraz otwierających wyszukiwanie utworu/wykonawcy na żywo w stacjach radiowych.
     */
    val nowPlayingSearchTriggers: List<String> = listOf(
        "znajdz radio gdzie gra", "znajdz stacje gdzie gra", "gdzie gra teraz",
        "gdzie teraz gra", "gdzie leci teraz", "gdzie teraz leci",
        "gdzie gra", "gdzie leci", "czy na jakies stacji leci",
        "czy na jakiejs stacji leci", "czy gdzies leci", "czy gdzies gra",
        "na jakim radiu gra", "na jakim radiu leci", "znajdz stacje z",
        "znajdz radio z piosenka", "ktore radio gra"
    )

    /**
     * Wzorce uruchamiające pobieranie odcinka offline.
     */
    val offlineDownloadTriggers: List<String> = listOf(
        "pobierz ten odcinek", "pobierz odcinek", "pobierz offline",
        "sciagnij ten odcinek", "sciagnij odcinek", "sciagnij najnowszy odcinek",
        "pobierz najnowszy odcinek", "zapisz offline", "zapisz na telefon"
    )

    /**
     * Słownik gatunków i nastrojów radiowych (klucz: kanoniczny tag -> synonimy/odmiany).
     */
    val radioGenres: Map<String, List<String>> = mapOf(
        "rock" to listOf("rock", "rockowego", "rockowe", "rockowa", "rocka", "klasyczny rock", "hard rock", "gitarowe"),
        "metal" to listOf("metal", "metalowego", "metalowe", "ciezkie brzmienia", "heavy metal"),
        "80s" to listOf("lata 80", "lat 80", "osiemdziesiate", "osiemdziesiatych", "80s", "ejtisy"),
        "90s" to listOf("lata 90", "lat 90", "dziewiecdziesiate", "dziewiecdziesiatych", "90s", "najntisy"),
        "oldies" to listOf("stare przeboje", "zlote przeboje", "retro", "stare hity", "klasyki", "lata 70", "lata 60"),
        "pop" to listOf("pop", "popowe", "popowego", "hity", "przeboje", "na czasie", "radiowe hity"),
        "news" to listOf("wiadomosci", "informacje", "informacyjne", "newsy", "publicystyka", "gadane", "fakty"),
        "jazz" to listOf("jazz", "jazzowe", "jazzowego", "dzaz", "smooth jazz"),
        "chillout" to listOf("chillout", "chill", "czilaut", "spokojnego", "spokojna", "relaks", "do spania", "ambient", "lounge"),
        "classical" to listOf("klasyczna", "klasyka", "muzyka powazna", "filharmonia", "klasycznego"),
        "electronic" to listOf("elektroniczna", "elektro", "klubowe", "klubowa", "house", "techno", "dance", "imprezowe"),
        "hiphop" to listOf("hip hop", "hip-hop", "rap", "rapowe", "polski rap"),
        "disco" to listOf("disco polo", "disco", "dyskotekowe", "biesiadne", "weselne"),
        "polish" to listOf("polska muzyka", "polskie hity", "polskie przeboje", "po polsku")
    )

    /**
     * Miasta i regiony Polski dla komend „radio regionalne z ...”.
     */
    val polishRegions: Map<String, List<String>> = mapOf(
        "Kraków" to listOf("krakow", "krakowa", "krakowskie", "malopolska", "malopolski"),
        "Warszawa" to listOf("warszawa", "warszawy", "warszawskie", "mazowsze", "mazowieckie"),
        "Gdańsk" to listOf("gdansk", "gdanska", "trojmiasto", "trojmiasta", "pomorze", "pomorskie"),
        "Wrocław" to listOf("wroclaw", "wroclawia", "dolny slask", "dolnoslaskie"),
        "Poznań" to listOf("poznan", "poznania", "wielkopolska", "wielkopolski"),
        "Katowice" to listOf("katowice", "katowic", "slask", "slaskie", "slaska"),
        "Łódź" to listOf("lodz", "lodzi", "lodzkie"),
        "Szczecin" to listOf("szczecin", "szczecina", "zachodniopomorskie"),
        "Lublin" to listOf("lublin", "lublina", "lubelskie"),
        "Białystok" to listOf("bialystok", "bialegostoku", "podlasie", "podlaskie"),
        "Rzeszów" to listOf("rzeszow", "rzeszowa", "podkarpacie", "podkarpackie"),
        "Bydgoszcz" to listOf("bydgoszcz", "bydgoszczy", "torun", "torunia", "kujawy", "pik"),
        "Olsztyn" to listOf("olsztyn", "olsztyna", "warmia", "mazury"),
        "Kielce" to listOf("kielce", "kielc", "swietokrzyskie"),
        "Opole" to listOf("opole", "opola", "opolskie"),
        "Zielona Góra" to listOf("zielona gora", "zielonej gory", "lubuskie", "zachod")
    )

    /**
     * Markery trybu zagranicznego — bez ich wystąpienia wyszukiwarka
     * ściśle ogranicza wyniki do języka polskiego / Polski.
     */
    val foreignLanguageMarkers: Map<String, String> = mapOf(
        "zagraniczne" to "ANY",
        "zagraniczny" to "ANY",
        "zagranicznych" to "ANY",
        "z zagranicy" to "ANY",
        "obcojezyczne" to "ANY",
        "angielskie" to "en",
        "po angielsku" to "en",
        "brytyjskie" to "en",
        "amerykanskie" to "en",
        "usa" to "en",
        "niemieckie" to "de",
        "po niemiecku" to "de",
        "francuskie" to "fr",
        "po francusku" to "fr",
        "wloskie" to "it",
        "hiszpanskie" to "es",
        "czeskie" to "cs",
        "ukrainskie" to "uk"
    )

    /**
     * Wybór pozycji z listy dialogowej Joi (1..5 + ostatni).
     */
    val dialogSelectionWords: Map<Int, List<String>> = mapOf(
        1 to listOf("pierwszy", "pierwsza", "pierwsze", "pierwszego", "jedynka", "jedynke", "numer jeden", "1", "ten pierwszy"),
        2 to listOf("drugi", "druga", "drugie", "drugiego", "dwojka", "dwojke", "numer dwa", "2", "ten drugi"),
        3 to listOf("trzeci", "trzecia", "trzecie", "trzeciego", "trojka", "trojke", "numer trzy", "3", "ten trzeci"),
        4 to listOf("czwarty", "czwarta", "czwarte", "czwartego", "czworka", "czworke", "numer cztery", "4", "ten czwarty"),
        5 to listOf("piaty", "piata", "piate", "piatego", "piatka", "piatke", "numer piec", "5", "ten piaty"),
        -1 to listOf("ostatni", "ostatnia", "ostatnie", "ten ostatni")
    )

    /**
     * Słowa wskazujące na intencję „podcasty” vs „radio” w niejednoznacznych poleceniach.
     */
    val podcastKeywords: Set<String> = setOf(
        "podcast", "podcasty", "podcastu", "podcastow", "odcinek", "odcinka",
        "odcinki", "odcinkow", "audycja", "rozmowa", "wywiad", "seria"
    )

    val radioKeywords: Set<String> = setOf(
        "radio", "radia", "radiu", "stacja", "stacje", "stacji", "rozglosnia", "fm"
    )

    /**
     * Zwraca kod języka zagranicznego ("ANY", "en", "de", ...),
     * albo null jeśli użytkownik nie prosił o treści zagraniczne (czyli domyślnie PL).
     */
    fun detectForeignMode(foldedText: String): String? {
        for ((marker, code) in foreignLanguageMarkers) {
            if (foldedText.contains(marker)) return code
        }
        return null
    }

    /**
     * Usuwa zwroty grzecznościowe i wywołania „Hej Joi” z początku wypowiedzi.
     */
    fun stripLeadingFillers(foldedText: String): String {
        var current = foldedText.trim()
        var changed = true
        while (changed) {
            changed = false
            for (filler in leadingFillers) {
                if (current == filler) {
                    return ""
                }
                if (current.startsWith("$filler ")) {
                    current = current.removePrefix("$filler ").trim()
                    changed = true
                }
            }
        }
        return current
    }

    /**
     * Dopasowuje 1-based indeks wyboru z dialogu (-1 dla „ostatni”, null gdy brak).
     */
    fun matchDialogSelection(foldedText: String): Int? {
        val cleaned = stripLeadingFillers(foldedText)
        for ((index, variants) in dialogSelectionWords) {
            if (variants.any { cleaned == it || cleaned.startsWith("$it ") || cleaned.endsWith(" $it") }) {
                return index
            }
        }
        return null
    }
}
