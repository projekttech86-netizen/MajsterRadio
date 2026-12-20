package pl.majsterradio

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Pojedynczy wynik wyszukiwania kontekstowego Joi 3.0 (odcinek podcastu lub stacja radiowa).
 */
sealed class JoiSearchCandidate {
    abstract val spokenLabel: String
    abstract val shortLogLabel: String

    data class PodcastEpisodeHit(
        val podcast: PodcastPreset,
        val episode: EpisodeItem,
        val score: Int = 0
    ) : JoiSearchCandidate() {
        override val spokenLabel: String
            get() {
                val dateBadge = JoiContextSearchEngine.formatShortPolishDayMonth(episode.pubDate)
                val prefix = if (dateBadge.isNotBlank()) "${podcast.name} ($dateBadge)" else podcast.name
                return "$prefix: ${episode.title.take(66)}"
            }

        override val shortLogLabel: String
            get() = "${podcast.name} - ${episode.title.take(42)}"
    }

    data class RadioStationHit(
        val name: String,
        val subtitle: String,
        val streamUrl: String,
        val artworkUrl: String = "",
        val trackInfo: String = ""
    ) : JoiSearchCandidate() {
        override val spokenLabel: String
            get() = if (trackInfo.isNotBlank()) "$name, gdzie gra $trackInfo" else name
        override val shortLogLabel: String
            get() = if (trackInfo.isNotBlank()) "$name ($trackInfo)" else name
    }
}

/**
 * Rezultat wyszukiwania lub kolejnej strony paginacji („podaj inne”).
 */
data class JoiSearchPageResult(
    val queryDescription: String,
    val pageItems: List<JoiSearchCandidate>,
    val totalMatches: Int,
    val remainingAfterPage: Int,
    val singleImmediateHit: JoiSearchCandidate? = null
)

/**
 * Rezultat przełączenia na następny / poprzedni odcinek aktualnie słuchanego podcastu.
 */
data class JoiEpisodeStepResult(
    val success: Boolean,
    val podcast: PodcastPreset? = null,
    val episode: EpisodeItem? = null,
    val spokenMessage: String
)

/**
 * Inteligentna wyszukiwarka kontekstowa i tematyczna Joi 3.0 + pamięć paginacji dialogu
 * + generator ustrukturyzowanego kontekstu treningowego pod przyszłą hybrydę AI (Joi 4.0).
 */
object JoiContextSearchEngine {

    private const val PAGE_SIZE = 3
    private const val DIALOG_TTL_MS = 95_000L

    private data class ActiveDialogSession(
        val queryDescription: String,
        val allCandidates: List<JoiSearchCandidate>,
        var nextOffset: Int,
        var currentBatch: List<JoiSearchCandidate>,
        var updatedAtElapsedMs: Long = SystemClock.elapsedRealtime()
    )

    @Volatile private var activeDialog: ActiveDialogSession? = null

    private val polishMonthsGenitive = arrayOf(
        "stycznia", "lutego", "marca", "kwietnia", "maja", "czerwca",
        "lipca", "sierpnia", "września", "października", "listopada", "grudnia"
    )

    private val polishMonthFoldedStems = listOf(
        "stycz", "lut", "marz", "marc", "kwiet", "kwiec", "maj", "czerw",
        "lip", "sierp", "wrzes", "pazdzier", "listop", "grudz"
    )

    private val polishStopWords = setOf(
        "odcinek", "odcinka", "odcinki", "odcinkow", "podcast", "podcasty", "podcastu",
        "rozmowa", "rozmowy", "wywiad", "audycja", "czesc", "historia", "historie",
        "temat", "temacie", "ktory", "ktora", "ktore", "jest", "bylo", "bedzie",
        "bardzo", "tylko", "przez", "oraz", "albo", "jakies", "jakis", "ciekawego",
        "cos", "o", "w", "z", "na", "do", "od", "po", "za", "dla", "bez", "pod", "nad",
        "polski", "polskie", "polskich", "znajdz", "podaj", "pusc", "wlacz",
        "wylicz", "wymien", "pokaz", "jakie", "byly", "okresu", "okres"
    )

    fun hasActiveDialog(): Boolean {
        val d = activeDialog ?: return false
        if (SystemClock.elapsedRealtime() - d.updatedAtElapsedMs > DIALOG_TTL_MS) {
            activeDialog = null
            return false
        }
        return d.currentBatch.isNotEmpty()
    }

    fun clearDialog() {
        activeDialog = null
    }

    /**
     * Buduje zwięzły, maszynowo czytelny JSON stanu odtwarzacza i pamięci dialogu Joi.
     * Zapisywany w JoiLearningLogger jako `playerContext` stanowi gotowe wejście systemowe
     * do późniejszego treningu LoRA modelu Joi 4.0 (Function Calling).
     */
    fun buildJoi4StateSnapshotJson(context: Context): String {
        return try {
            val isPod = RadioCommander.isPodcastMode
            val posSec = (RadioCommander.getPositionMs() / 1000L).coerceAtLeast(0L)
            val durSec = (RadioCommander.getDurationMs() / 1000L).coerceAtLeast(0L)
            val dialog = activeDialog?.takeIf { hasActiveDialog() }

            JSONObject().apply {
                put("mode", if (isPod) "PODCAST" else "RADIO")
                put("playing", RadioCommander.isPlaying)
                if (isPod) {
                    val podName = RadioCommander.currentPodcastPreset?.name ?: RadioCommander.channelTitle
                    val epTitle = RadioCommander.currentEpisodeItem?.title.orEmpty()
                    put("podcast", podName)
                    put("episode", epTitle.take(80))
                    put("posSec", posSec)
                    put("durSec", durSec)
                    put("speed", RadioCommander.playbackSpeed.toDouble())
                    put("offlineEp", RadioCommander.isCurrentEpisodeOffline(context))
                } else {
                    put("station", RadioCommander.currentStationTitle)
                    if (RadioCommander.liveRdsTrack.isNotBlank()) {
                        put("rdsTrack", RadioCommander.liveRdsTrack.take(80))
                    }
                }
                put("volPct", RadioCommander.getCurrentVolumePercent())
                put("online", RadioCommander.hasActiveInternet(context))
                if (dialog != null) {
                    val opts = JSONArray()
                    dialog.currentBatch.forEachIndexed { i, c ->
                        opts.put("${i + 1}:${c.shortLogLabel}")
                    }
                    put("dialogQuery", dialog.queryDescription)
                    put("dialogOptions", opts)
                    put("dialogRemaining", (dialog.allCandidates.size - dialog.nextOffset).coerceAtLeast(0))
                }
            }.toString()
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Formatuje kanoniczny JSON wykonanej intencji i slotów NLU pod trening Joi 4.0.
     */
    fun buildJoi4ToolDiagnosticJson(
        intent: JoiIntentKey,
        slots: Map<String, Any?> = emptyMap(),
        confidence: Float = 1.0f,
        latencyMs: Long = 0L,
        note: String = ""
    ): String {
        return try {
            val slotsObj = JSONObject()
            for ((k, v) in slots) {
                if (v != null && v.toString().isNotBlank()) {
                    slotsObj.put(k, v)
                }
            }
            JSONObject().apply {
                put("intent", intent.name)
                if (slotsObj.length() > 0) put("slots", slotsObj)
                put("conf", (confidence * 100).toInt() / 100.0)
                put("ms", latencyMs)
                if (note.isNotBlank()) put("note", note)
            }.toString()
        } catch (_: Throwable) {
            note
        }
    }

    /**
     * Zwraca kolejną paczkę 3 propozycji bez powtarzania poprzednich („podaj inne / kolejne”).
     */
    fun nextDialogPage(): JoiSearchPageResult? {
        val d = activeDialog ?: return null
        if (!hasActiveDialog()) return null

        if (d.nextOffset >= d.allCandidates.size) {
            return JoiSearchPageResult(
                queryDescription = d.queryDescription,
                pageItems = emptyList(),
                totalMatches = d.allCandidates.size,
                remainingAfterPage = 0
            )
        }

        val end = (d.nextOffset + PAGE_SIZE).coerceAtMost(d.allCandidates.size)
        val batch = d.allCandidates.subList(d.nextOffset, end)
        d.nextOffset = end
        d.currentBatch = batch
        d.updatedAtElapsedMs = SystemClock.elapsedRealtime()

        return JoiSearchPageResult(
            queryDescription = d.queryDescription,
            pageItems = batch,
            totalMatches = d.allCandidates.size,
            remainingAfterPage = (d.allCandidates.size - end).coerceAtLeast(0)
        )
    }

    /**
     * Dopasowuje wybór użytkownika z aktualnie otwartej listy (po numerze 1..3, „ostatni” lub fragmencie tytułu).
     */
    fun selectFromActiveDialog(rawOrFoldedText: String): JoiSearchCandidate? {
        val d = activeDialog ?: return null
        if (!hasActiveDialog()) return null
        val folded = JoiPolishGrammarCatalog.foldPl(rawOrFoldedText)
        if (folded.isBlank()) return null

        val idxChoice = JoiPolishGrammarCatalog.matchDialogSelection(folded)
        if (idxChoice != null) {
            val picked = when {
                idxChoice == -1 -> d.currentBatch.lastOrNull()
                idxChoice in 1..d.currentBatch.size -> d.currentBatch[idxChoice - 1]
                else -> null
            }
            if (picked != null) {
                activeDialog = null
                return picked
            }
        }

        val tokens = extractMeaningfulStems(folded)
        if (tokens.isNotEmpty()) {
            val best = d.currentBatch.map { cand ->
                val textFolded = JoiPolishGrammarCatalog.foldPl(cand.spokenLabel)
                val hits = tokens.count { st -> matchesPolishStem(textFolded, st) }
                cand to hits
            }.filter { it.second > 0 }.maxByOrNull { it.second }?.first

            if (best != null) {
                activeDialog = null
                return best
            }
        }
        return null
    }

    /**
     * Otwiera nową sesję stronicowanych wyników (lub zwraca pojedyncze trafienie od razu).
     */
    fun startPaginatedSession(
        queryDescription: String,
        candidates: List<JoiSearchCandidate>,
        autoPlayIfSingle: Boolean = true
    ): JoiSearchPageResult {
        if (candidates.isEmpty()) {
            activeDialog = null
            return JoiSearchPageResult(queryDescription, emptyList(), 0, 0, null)
        }
        if (autoPlayIfSingle && candidates.size == 1) {
            activeDialog = null
            return JoiSearchPageResult(queryDescription, candidates, 1, 0, candidates.first())
        }
        val firstBatch = candidates.take(PAGE_SIZE)
        activeDialog = ActiveDialogSession(
            queryDescription = queryDescription,
            allCandidates = candidates,
            nextOffset = firstBatch.size,
            currentBatch = firstBatch
        )
        return JoiSearchPageResult(
            queryDescription = queryDescription,
            pageItems = firstBatch,
            totalMatches = candidates.size,
            remainingAfterPage = (candidates.size - firstBatch.size).coerceAtLeast(0)
        )
    }

    /**
     * Przełącza na następny (chronologicznie nowszy) lub poprzedni (wcześniejszy) odcinek
     * aktualnie odtwarzanego albo ostatnio słuchanego podcastu.
     */
    suspend fun stepEpisodeInCurrentPodcast(
        context: Context,
        nextChronological: Boolean
    ): JoiEpisodeStepResult {
        var preset = RadioCommander.currentPodcastPreset
        var curEp = RadioCommander.currentEpisodeItem

        if (preset == null || curEp == null) {
            val lastSaved = PodcastHistoryStore.getAll(context).firstOrNull()
            if (lastSaved != null) {
                preset = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
                    context,
                    lastSaved.podcastName,
                    lastSaved.artworkUrl
                )
                curEp = EpisodeItem(
                    title = lastSaved.episodeTitle,
                    audioUrl = lastSaved.audioUrl,
                    durationMs = lastSaved.durationMs,
                    artworkUrl = lastSaved.artworkUrl
                )
            }
        }

        val activePreset = preset ?: return JoiEpisodeStepResult(
            success = false,
            spokenMessage = "Nie mam teraz aktywnego podcastu. Powiedz najpierw nazwę podcastu."
        )
        val activeEp = curEp ?: return JoiEpisodeStepResult(
            success = false,
            spokenMessage = "Nie widzę wybranego odcinka w ${activePreset.name}."
        )

        val online = RadioCommander.hasActiveInternet(context)
        val episodes = if (online) {
            RadioCommander.fetchPodcastEpisodesList(activePreset, maxCount = 150)
        } else {
            MajsterOfflineStore.getEntriesForPodcast(context, activePreset.name).map { it.toEpisodeItem() }
        }

        if (episodes.isEmpty()) {
            return JoiEpisodeStepResult(
                success = false,
                spokenMessage = "Nie udało się pobrać listy odcinków ${activePreset.name}."
            )
        }

        val curIdx = episodes.indexOfFirst {
            it.audioUrl == activeEp.audioUrl ||
                JoiPolishGrammarCatalog.foldPl(it.title) == JoiPolishGrammarCatalog.foldPl(activeEp.title)
        }

        if (curIdx < 0) {
            val firstEp = episodes.first()
            return JoiEpisodeStepResult(true, activePreset, firstEp, "Włączam ${activePreset.name}: ${firstEp.title}.")
        }

        val targetEp: EpisodeItem? = if (nextChronological) {
            if (curIdx > 0) {
                episodes[curIdx - 1]
            } else {
                episodes.drop(1).firstOrNull { ep ->
                    !PodcastHistoryStore.isEpisodeCompleted(context, ep.audioUrl, ep.title)
                }
            }
        } else {
            episodes.getOrNull(curIdx + 1)
        }

        return if (targetEp != null) {
            val dirWord = if (nextChronological) "Kolejny odcinek" else "Poprzedni odcinek"
            JoiEpisodeStepResult(
                success = true,
                podcast = activePreset,
                episode = targetEp,
                spokenMessage = "$dirWord ${activePreset.name}: ${targetEp.title}."
            )
        } else {
            val msg = if (nextChronological) {
                "To już najnowszy dostępny odcinek podcastu ${activePreset.name}."
            } else {
                "To już najstarszy dostępny odcinek na liście ${activePreset.name}."
            }
            JoiEpisodeStepResult(false, activePreset, null, msg)
        }
    }

    /**
     * Rozpoznaje kanał podcastu z obsługą polskiej fleksji, „e ruchomego” (np. „Przemka Górczyka” -> „Przemek Górczyk”)
     * oraz automatycznym czyszczeniem dopisków dat i okresów („z okresu 1 maja do 20 maja”).
     */
    fun resolvePodcastChannel(
        context: Context,
        rawCandidate: String,
        foreignCode: String? = null
    ): PodcastPreset? {
        val cleaned = stripDateAndActionNoiseFromChannel(rawCandidate)
        if (cleaned.length < 2) return null

        val exactRadio = Catalog.radios.any {
            JoiPolishGrammarCatalog.foldPl(it.name) == cleaned || it.keywords.any { k -> k == cleaned }
        }
        if (exactRadio && !rawCandidate.lowercase(Locale.ROOT).contains("podcast")) return null

        val allKnown = OnlineCatalogRepository.getAllKnownPodcastsMerged(context)
        allKnown.firstOrNull { p ->
            val pn = JoiPolishGrammarCatalog.foldPl(p.name)
            pn == cleaned || pn.contains(cleaned) || cleaned.contains(pn) ||
                p.keywords.any { k -> cleaned.contains(k) && k.length >= 4 }
        }?.let { return it }

        val stems = extractMeaningfulStems(cleaned)
        if (stems.isNotEmpty()) {
            allKnown.firstOrNull { p ->
                val pFolded = JoiPolishGrammarCatalog.foldPl(p.name)
                stems.all { st -> matchesPolishStem(pFolded, st) }
            }?.let { return it }
        }

        if (!RadioCommander.hasActiveInternet(context)) return null
        val strictPl = (foreignCode == null)
        val searchQuery = stems.joinToString(" ").ifBlank { cleaned }

        val onlineHits = OnlineCatalogRepository.searchItunesPodcastsOnline(
            searchQuery,
            limit = 8,
            strictPolishOnly = strictPl
        ).ifEmpty {
            if (searchQuery != cleaned) {
                OnlineCatalogRepository.searchItunesPodcastsOnline(cleaned, limit = 8, strictPolishOnly = strictPl)
            } else emptyList()
        }

        return onlineHits.firstOrNull { p ->
            val pFolded = JoiPolishGrammarCatalog.foldPl(p.name)
            stems.isEmpty() || stems.any { st -> matchesPolishStem(pFolded, st) }
        }?.also { OnlineCatalogRepository.registerPodcast(it) }
    }

    /**
     * Usuwa z kandydata nazwy podcastu czasowniki („wylicz”, „wymień”, „pokaż odcinki”) oraz ogony dat/okresów,
     * aby zapytanie „podcast Przemek Górczyk z okresu 1 maja do 20 maja” czysto wydobyło „przemek gorczyk”.
     */
    private fun stripDateAndActionNoiseFromChannel(rawCandidate: String): String {
        var s = JoiPolishGrammarCatalog.foldPl(rawCandidate)
        val leadingPrefixes = listOf(
            "wylicz odcinki ", "wymien odcinki ", "pokaz odcinki ", "podaj odcinki ",
            "jakie byly odcinki ", "jakie sa odcinki ", "znajdz odcinki ", "znajdz odcinek ",
            "wyszukaj odcinki ", "wyszukaj odcinek ", "odcinki podcastu ", "odcinek podcastu ",
            "odcinki u ", "odcinek u ", "odcinki ", "odcinek ",
            "podcast u ", "podcast od ", "podcast ", "kanal ", "audycje ", "audycja ", "u "
        )
        var changed = true
        while (changed) {
            changed = false
            for (pref in leadingPrefixes) {
                if (s.startsWith(pref)) {
                    s = s.removePrefix(pref).trim()
                    changed = true
                }
            }
        }

        val cutMarkers = listOf(
            " z okresu ", " w okresie ", " na przelomie ", " w przedziale ",
            " miedzy ", " pomiedzy ", " z dnia ", " od dnia ",
            " z poczatku ", " z polowy ", " z konca ",
            " sprzed ", " z zeszlego ", " z ostatniego ", " z poprzedniego ", " z tego ",
            " z wczoraj", " z dzisiaj", " przedwczoraj",
            " odcinek ", " odcinki ", " odc ", " numer "
        )
        for (marker in cutMarkers) {
            val idx = s.indexOf(marker)
            if (idx >= 2) {
                s = s.substring(0, idx).trim()
            }
        }

        // Obcięcie konstrukcji „od 1 maja...”, „z 14 maja...”, „w maju...”, „z maja...”, „1.05...”
        s = s.replace(
            Regex("\\s+(?:od|do|z|ze|w|we)\\s+\\d{1,2}(?:[./-]\\d{1,2})?.*$"),
            ""
        ).trim()

        for (mStem in polishMonthFoldedStems) {
            s = s.replace(
                Regex("\\s+(?:od|do|z|ze|w|we)?\\s*(?:\\d{1,2}\\s+)?$mStem[a-z]*.*$"),
                ""
            ).trim()
        }

        return s.trim()
    }

    /**
     * Dopasowanie polskiego rdzenia z obsługą „e ruchomego” (np. Przemka -> Przemek, Marka -> Marek, Pawła -> Paweł).
     */
    private fun matchesPolishStem(targetFolded: String, stem: String): Boolean {
        if (targetFolded.contains(stem)) return true
        if (stem.length >= 4) {
            // Jeśli w dopełniaczu wypadło „e” przed ostatnią spółgłoską (np. przemk -> przemek, dudk -> dudek, pawl -> pawel)
            val withFleetingE = stem.dropLast(1) + "e" + stem.last()
            if (targetFolded.contains(withFleetingE)) return true
        }
        val targetWords = targetFolded.split(" ")
        for (tw in targetWords) {
            if (tw.length >= 4) {
                val twDroppedE = if (tw.length >= 5 && tw[tw.length - 2] == 'e') {
                    tw.substring(0, tw.length - 2) + tw.last()
                } else tw
                if (twDroppedE.startsWith(stem) || stem.startsWith(twDroppedE)) return true
            }
        }
        return false
    }

    /**
     * Szuka odcinka po numerze (w tytule #120 / odc. 120 lub chronologicznie od pierwszego odcinka).
     */
    fun findEpisodeByNumber(episodes: List<EpisodeItem>, number: Int): EpisodeItem? {
        if (episodes.isEmpty() || number <= 0) return null
        val rx = Regex("(?:#|odc\\.?\\s*|odcinek\\s*|ep\\.?\\s*|nr\\.?\\s*|\\b)0*$number\\b", RegexOption.IGNORE_CASE)
        episodes.firstOrNull { ep -> rx.containsMatchIn(ep.title) }?.let { return it }
        val chronological = episodes.asReversed()
        return chronological.getOrNull(number - 1)
    }

    /**
     * Filtruje odcinki podcastu z dowolnego zakresu dat (wczoraj, zeszły tydzień, konkretny dzień/miesiąc/okres).
     * Jeśli wyznaczony zakres wypada w przyszłości (np. pytanie w kwietniu o „1 maja do 20 maja” bez podania roku),
     * automatycznie cofa okno wyszukiwania o rok wstecz (oraz sprawdza wcześniejszy rok awaryjnie).
     */
    fun searchEpisodesByDateRange(
        preset: PodcastPreset,
        episodes: List<EpisodeItem>,
        startMs: Long,
        endMs: Long,
        rangeLabel: String
    ): JoiSearchPageResult {
        var effStart = minOf(startMs, endMs)
        var effEnd = maxOf(startMs, endMs)
        val nowPlusBuffer = System.currentTimeMillis() + 12L * 3600_000L

        // Jeśli początek zakresu leży w przyszłości, użytkownik pyta o miniony miesiąc z poprzedniego roku
        while (effStart > nowPlusBuffer) {
            effStart = shiftMillisByYears(effStart, -1)
            effEnd = shiftMillisByYears(effEnd, -1)
        }

        // Domknięcie końca ostatniego dnia do 23:59:59, jeśli podano samą północ
        val endCal = Calendar.getInstance().apply { timeInMillis = effEnd }
        if (endCal.get(Calendar.HOUR_OF_DAY) == 0 && endCal.get(Calendar.MINUTE) == 0) {
            endCal.set(Calendar.HOUR_OF_DAY, 23)
            endCal.set(Calendar.MINUTE, 59)
            endCal.set(Calendar.SECOND, 59)
            effEnd = endCal.timeInMillis
        }

        val episodesWithDates = episodes.mapNotNull { ep ->
            val ts = parseRssPubDateMs(ep.pubDate) ?: return@mapNotNull null
            ep to ts
        }

        var matching = episodesWithDates
            .filter { (_, ts) -> ts in effStart..effEnd }
            .sortedByDescending { (_, ts) -> ts }
            .map { (ep, _) -> JoiSearchCandidate.PodcastEpisodeHit(preset, ep, score = 10) }

        // Jeśli użytkownik nie podał wprost roku w opisie, a w ostatnim roku nie było odcinków w tym oknie,
        // sprawdzamy jeszcze rok wcześniej (np. starszy sezon podcastu).
        val hasExplicitYearInLabel = Regex("\\b20\\d{2}\\b").containsMatchIn(rangeLabel)
        if (matching.isEmpty() && !hasExplicitYearInLabel && episodesWithDates.isNotEmpty()) {
            val prevYearStart = shiftMillisByYears(effStart, -1)
            val prevYearEnd = shiftMillisByYears(effEnd, -1)
            matching = episodesWithDates
                .filter { (_, ts) -> ts in prevYearStart..prevYearEnd }
                .sortedByDescending { (_, ts) -> ts }
                .map { (ep, _) -> JoiSearchCandidate.PodcastEpisodeHit(preset, ep, score = 9) }
        }

        return startPaginatedSession(
            queryDescription = "${preset.name} ($rangeLabel)",
            candidates = matching,
            autoPlayIfSingle = false
        )
    }

    private fun shiftMillisByYears(ms: Long, deltaYears: Int): Long {
        return Calendar.getInstance().apply {
            timeInMillis = ms
            add(Calendar.YEAR, deltaYears)
        }.timeInMillis
    }

    /**
     * Zwraca zwięzłą polską datę odcinka (np. „14 maja” lub „14 maja 2024”), używaną przy wyliczaniu odcinków.
     */
    fun formatShortPolishDayMonth(rawPubDate: String): String {
        val ts = parseRssPubDateMs(rawPubDate) ?: return ""
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        val nowYear = Calendar.getInstance().get(Calendar.YEAR)
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val monthName = polishMonthsGenitive.getOrElse(cal.get(Calendar.MONTH)) { "" }
        val year = cal.get(Calendar.YEAR)
        return if (year != nowYear && year < nowYear - 1) {
            "$day $monthName $year"
        } else {
            "$day $monthName"
        }
    }

    /**
     * Wyszukuje odcinki o temacie podobnym do aktualnie słuchanego odcinka podcastu (wyłącznie PL).
     */
    suspend fun searchSimilarToCurrentEpisode(context: Context): JoiSearchPageResult {
        val curPod = RadioCommander.currentPodcastPreset
        val curEp = RadioCommander.currentEpisodeItem
        if (curPod == null || curEp == null) {
            return JoiSearchPageResult("podobny temat", emptyList(), 0, 0)
        }

        val sourceText = "${curEp.title} ${curEp.description.take(260)}"
        val keywords = extractMeaningfulStems(JoiPolishGrammarCatalog.foldPl(sourceText))
            .distinct()
            .take(5)

        if (keywords.isEmpty()) {
            return JoiSearchPageResult("podobny temat", emptyList(), 0, 0)
        }

        val queryForSearch = keywords.take(3).joinToString(" ")
        return searchPodcastEpisodesByTopic(
            context = context,
            topicQuery = queryForSearch,
            foreignCode = null,
            excludeEpisodeUrl = curEp.audioUrl,
            customDescription = "podobne do „${curEp.title.take(36)}”"
        )
    }

    /**
     * Tematyczna wyszukiwarka odcinków podcastów (domyślnie wyłącznie polskojęzycznych) z rankingiem trafności i paginacją.
     */
    suspend fun searchPodcastEpisodesByTopic(
        context: Context,
        topicQuery: String,
        foreignCode: String? = null,
        excludeEpisodeUrl: String = "",
        customDescription: String = ""
    ): JoiSearchPageResult = coroutineScope {
        val foldedTopic = JoiPolishGrammarCatalog.foldPl(topicQuery)
        val stems = extractMeaningfulStems(foldedTopic)
        val desc = customDescription.ifBlank { "temat: $topicQuery" }
        if (stems.isEmpty()) {
            return@coroutineScope JoiSearchPageResult(desc, emptyList(), 0, 0)
        }

        val strictPl = (foreignCode == null)
        val online = RadioCommander.hasActiveInternet(context)

        val candidateChannels = LinkedHashMap<String, PodcastPreset>()
        OnlineCatalogRepository.getAllKnownPodcastsMerged(context).forEach { p ->
            candidateChannels[normalizePl(p.name)] = p
        }

        if (online) {
            val searchPhrase = stems.take(3).joinToString(" ")
            OnlineCatalogRepository.searchItunesPodcastsOnline(searchPhrase, limit = 10, strictPolishOnly = strictPl)
                .forEach { p ->
                    OnlineCatalogRepository.registerPodcast(p)
                    candidateChannels[normalizePl(p.name)] = p
                }
        }

        val channelsList = candidateChannels.values.toList()
        val channelsToFetch = channelsList.sortedByDescending { p ->
            val meta = JoiPolishGrammarCatalog.foldPl("${p.name} ${p.subtitle} ${p.keywords.joinToString(" ")}")
            stems.count { st -> matchesPolishStem(meta, st) } * 5 +
                if (RadioCommander.getCachedEpisodesInstant(p.name) != null) 2 else 0
        }.take(if (online) 12 else 25)

        val fetchedLists = channelsToFetch.map { preset ->
            async(Dispatchers.IO) {
                val eps = RadioCommander.getCachedEpisodesInstant(preset.name)
                    ?: if (online) RadioCommander.fetchPodcastEpisodesList(preset, maxCount = 35)
                    else MajsterOfflineStore.getEntriesForPodcast(context, preset.name).map { it.toEpisodeItem() }
                preset to eps
            }
        }.awaitAll()

        val scoredHits = ArrayList<JoiSearchCandidate.PodcastEpisodeHit>()
        val seenUrls = HashSet<String>()

        for ((preset, eps) in fetchedLists) {
            val chanFolded = JoiPolishGrammarCatalog.foldPl("${preset.name} ${preset.subtitle}")
            val chanBonus = stems.count { matchesPolishStem(chanFolded, it) } * 2

            for (ep in eps) {
                if (ep.audioUrl == excludeEpisodeUrl || !seenUrls.add(ep.audioUrl)) continue
                if (strictPl && looksLikelyForeignText(ep.title, preset.name)) continue

                val titleFolded = JoiPolishGrammarCatalog.foldPl(ep.title)
                val descFolded = JoiPolishGrammarCatalog.foldPl(ep.description.take(380))

                var score = chanBonus
                var matchedStems = 0
                for (st in stems) {
                    val inTitle = matchesPolishStem(titleFolded, st)
                    val inDesc = matchesPolishStem(descFolded, st)
                    if (inTitle) score += 6
                    if (inDesc) score += 2
                    if (inTitle || inDesc) matchedStems++
                }

                if (matchedStems > 0) {
                    if (matchedStems == stems.size && stems.size >= 2) score += 5
                    if (!PodcastHistoryStore.isEpisodeCompleted(context, ep.audioUrl, ep.title)) score += 1
                    scoredHits.add(JoiSearchCandidate.PodcastEpisodeHit(preset, ep, score))
                }
            }
        }

        val sorted = scoredHits.sortedByDescending { it.score }
        startPaginatedSession(
            queryDescription = desc,
            candidates = sorted.take(24),
            autoPlayIfSingle = false
        )
    }

    /**
     * Wyszukuje stację radiową po gatunku / nastroju lub regionie Polski (domyślnie PL, zagraniczne tylko z foreignCode).
     */
    fun findBestRadioByGenreOrRegion(
        context: Context,
        genreKey: String?,
        regionName: String?,
        foreignCode: String?
    ): OnlineRadioHit? {
        val country = when {
            foreignCode == null -> "PL"
            foreignCode == "ANY" -> ""
            foreignCode == "en" -> "GB"
            else -> foreignCode.uppercase(Locale.ROOT)
        }

        if (country == "PL") {
            val searchToken = JoiPolishGrammarCatalog.foldPl(regionName ?: genreKey.orEmpty())
            val genreSynonyms = if (genreKey != null) JoiPolishGrammarCatalog.radioGenres[genreKey].orEmpty() else emptyList()
            val presetHit = Catalog.radios.firstOrNull { r ->
                val hay = JoiPolishGrammarCatalog.foldPl("${r.name} ${r.subtitle} ${r.keywords.joinToString(" ")}")
                (regionName != null && hay.contains(searchToken)) ||
                    genreSynonyms.any { syn -> hay.contains(syn) }
            }
            if (presetHit != null) {
                val vars = presetHit.resolvedVariants()
                return OnlineRadioHit(
                    name = presetHit.name,
                    streamUrl = vars.firstOrNull()?.url ?: presetHit.streamUrl,
                    subtitle = presetHit.subtitle,
                    artworkUrl = presetHit.artworkUrl,
                    variants = vars
                )
            }
        }

        if (!RadioCommander.hasActiveInternet(context)) return null
        val query = regionName ?: genreKey ?: "polska"
        return RadioCommander.searchRadioBrowserStations(query, limit = 10, countryCode = country).firstOrNull()
    }

    fun extractMeaningfulStems(foldedText: String): List<String> {
        return foldedText.split(" ")
            .map { it.trim() }
            .filter { it.length >= 3 && it !in polishStopWords && it.any { ch -> ch.isLetter() } }
            .map { stemPolishWord(it) }
            .filter { it.length >= 3 }
    }

    fun stemPolishWord(word: String): String {
        if (word.length <= 4) return word
        val suffixes = listOf(
            "skiego", "skiemu", "owych", "owymi", "ami", "ach", "ego", "emu",
            "iem", "owi", "om", "ow", "ie", "ze", "em", "a", "u", "y", "i", "e"
        )
        for (suf in suffixes) {
            if (word.length - suf.length >= 4 && word.endsWith(suf)) {
                return word.dropLast(suf.length)
            }
        }
        return word
    }

    private fun looksLikelyForeignText(title: String, channelName: String): Boolean {
        val sample = " ${title.lowercase(Locale.ROOT)} ${channelName.lowercase(Locale.ROOT)} "
        val hasPolishDiacritics = sample.any { it in "ąćęłńóśźż" }
        if (hasPolishDiacritics) return false
        val englishMarkers = listOf(" the ", " with ", " episode ", " podcast ", " how to ", " your ", " from ")
        return englishMarkers.count { sample.contains(it) } >= 2
    }

    /**
     * Deleguje parsowanie dat publikacji do odpornego parsera w MajsterStreamAndRssFetcher
     * (obsługuje strefy GMT ze Spotify/Anchor, +0200, ISO-8601 i 22 warianty zapisu RSS).
     */
    fun parseRssPubDateMs(pubDate: String): Long? {
        return MajsterStreamAndRssFetcher.parseAnyRssDateMs(pubDate)
    }
}
