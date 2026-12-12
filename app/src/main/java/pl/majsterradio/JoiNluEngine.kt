package pl.majsterradio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

object JoiNluEngine {

    data class NluOutcome(
        val spokenReply: String,
        val resumeBtPlayback: Boolean = true,
        val expectFollowUpAnswer: Boolean = false
    )

    private data class SavedAliasEntry(
        val aliasNorm: String,
        val aliasDisplay: String,
        val isPodcast: Boolean,
        val targetName: String,
        val subtitle: String,
        val url: String,
        val artworkUrl: String,
        val itunesId: String,
        val resumeStarted: Boolean,
        val updatedAt: Long
    )

    private data class PendingEpisodeSelection(
        val podcast: PodcastPreset,
        val episodes: List<EpisodeItem>,
        val createdAtRealtimeMs: Long
    )

    private const val PREF_BRAIN = "k2049_joi_brain_v1"
    private const val KEY_ALIASES_JSON = "aliases_v2"
    private const val KEY_HABITS_JSON = "habits_v2"
    private const val MAX_BRAIN_BYTES = 512 * 1024 // Twardy limit 512 KB
    private const val MAX_ALIASES_COUNT = 220
    private const val MAX_HABITS_COUNT = 450

    private val mainHandler = Handler(Looper.getMainLooper())
    private val aliasesCache = ConcurrentHashMap<String, SavedAliasEntry>()
    private val habitsCache = ConcurrentHashMap<String, Int>()
    @Volatile private var brainLoaded: Boolean = false

    @Volatile private var pendingSelection: PendingEpisodeSelection? = null
    @Volatile private var lastCategoryCandidatesPods: List<PodcastPreset> = emptyList()
    @Volatile private var lastCategoryCandidatesRadios: List<OnlineRadioHit> = emptyList()
    @Volatile private var lastCandidateCursor: Int = 0

    @Volatile private var sleepTimerEndWallMs: Long = 0L
    private var sleepTimerRunnable: Runnable? = null

    fun ensureLoaded(context: Context) {
        if (brainLoaded) return
        synchronized(this) {
            if (brainLoaded) return
            val prefs = context.applicationContext.getSharedPreferences(PREF_BRAIN, Context.MODE_PRIVATE)
            runCatching {
                val rawAliases = prefs.getString(KEY_ALIASES_JSON, null)
                if (!rawAliases.isNullOrBlank()) {
                    val arr = JSONArray(rawAliases)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val key = o.optString("k").trim()
                        val target = o.optString("tn").trim()
                        if (key.isNotBlank() && target.isNotBlank()) {
                            aliasesCache.put(
                                key,
                                SavedAliasEntry(
                                    aliasNorm = key,
                                    aliasDisplay = o.optString("ad", key),
                                    isPodcast = o.optBoolean("pod", false),
                                    targetName = target,
                                    subtitle = o.optString("sub", ""),
                                    url = o.optString("url", ""),
                                    artworkUrl = o.optString("art", ""),
                                    itunesId = o.optString("id", ""),
                                    resumeStarted = o.optBoolean("res", true),
                                    updatedAt = o.optLong("ts", 0L)
                                )
                            )
                        }
                    }
                }
            }
            runCatching {
                val rawHabits = prefs.getString(KEY_HABITS_JSON, null)
                if (!rawHabits.isNullOrBlank()) {
                    val obj = JSONObject(rawHabits)
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val count = obj.optInt(k, 0)
                        if (k.isNotBlank() && count > 0) habitsCache.put(k, count)
                    }
                }
            }
            brainLoaded = true
        }
    }

    fun hasPendingFollowUpQuestion(): Boolean {
        val p = pendingSelection ?: return false
        return (SystemClock.elapsedRealtime() - p.createdAtRealtimeMs) < 90_000L
    }

    fun clearPendingFollowUp() {
        pendingSelection = null
    }

    private fun persistBrainWithin512Kb(context: Context) {
        runCatching {
            var aliasList = aliasesCache.values.sortedByDescending { it.updatedAt }.take(MAX_ALIASES_COUNT)
            var habitEntries = habitsCache.entries.sortedByDescending { it.value }.take(MAX_HABITS_COUNT)

            fun buildPayloads(aList: List<SavedAliasEntry>, hList: List<Map.Entry<String, Int>>): Pair<String, String> {
                val aArr = JSONArray()
                for (a in aList) {
                    aArr.put(JSONObject().apply {
                        put("k", a.aliasNorm)
                        put("ad", a.aliasDisplay.take(60))
                        put("pod", a.isPodcast)
                        put("tn", a.targetName.take(90))
                        put("sub", a.subtitle.take(90))
                        put("url", a.url.take(300))
                        put("art", a.artworkUrl.take(300))
                        put("id", a.itunesId.take(30))
                        put("res", a.resumeStarted)
                        put("ts", a.updatedAt)
                    })
                }
                val hObj = JSONObject()
                for (e in hList) {
                    hObj.put(e.key.take(100), e.value)
                }
                return aArr.toString() to hObj.toString()
            }

            var payloads = buildPayloads(aliasList, habitEntries)
            while ((payloads.first.toByteArray(Charsets.UTF_8).size + payloads.second.toByteArray(Charsets.UTF_8).size) > MAX_BRAIN_BYTES &&
                (habitEntries.size > 20 || aliasList.size > 15)
            ) {
                if (habitEntries.size > 20) habitEntries = habitEntries.take((habitEntries.size * 3) / 4)
                if (aliasList.size > 15) aliasList = aliasList.take((aliasList.size * 3) / 4)
                payloads = buildPayloads(aliasList, habitEntries)
            }

            context.applicationContext.getSharedPreferences(PREF_BRAIN, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ALIASES_JSON, payloads.first)
                .putString(KEY_HABITS_JSON, payloads.second)
                .apply()
        }
    }

    private fun recordPlayHabit(context: Context, isPodcast: Boolean, name: String) {
        ensureLoaded(context)
        val clean = normalizePl(name)
        if (clean.isBlank()) return
        val bucket = currentDayBucket()
        val typeTag = if (isPodcast) "P" else "R"
        val key = "$bucket|$typeTag|$clean"
        val nextCount = (habitsCache.get(key) ?: 0) + 1
        habitsCache.put(key, nextCount)
        persistBrainWithin512Kb(context)
    }

    private fun currentDayBucket(): String {
        val hour = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).get(Calendar.HOUR_OF_DAY)
        return when {
            hour in 5..10 -> "MORNING"
            hour in 11..17 -> "DAY"
            else -> "EVENING"
        }
    }

    // =========================================================================
    // GŁÓWNE WEJŚCIE PARSERA NLU K-2049
    // =========================================================================

    suspend fun execute(app: Context, rawText: String): NluOutcome {
        ensureLoaded(app)
        val baseNorm = normalizePl(rawText)
        if (baseNorm.isBlank()) return NluOutcome("Nie zrozumiałam polecenia.")

        val normWithDigits = replaceSpokenNumbersWithDigits(baseNorm)

        // 0. Obsługa odpowiedzi na pytanie „Który wybierasz?” (po wyszukaniu zakresu dat)
        pendingSelection?.let { pending ->
            if (SystemClock.elapsedRealtime() - pending.createdAtRealtimeMs < 90_000L) {
                val followUpResult = tryResolvePendingEpisodeChoice(app, pending, baseNorm, normWithDigits)
                if (followUpResult != null) return followUpResult
            } else {
                pendingSelection = null
            }
        }

        // 1. Trening głosowy aliasów (z „że” ORAZ bez „że”, np. „zapamiętaj Majcher to podcast Cyprian Majcher”)
        tryHandleAliasTrainingCommand(app, rawText, baseNorm)?.let { return it }

        // 2. Zatrzymywanie / Pauza (z wykluczeniem komend wyłącznika snu „wyłącz za 15 minut” i wyciszenia „wycisz”)
        if (!normWithDigits.contains("za ") && !normWithDigits.contains("snu") && !normWithDigits.contains("sen")) {
            if (baseNorm in setOf("stop", "pauza", "zatrzymaj", "wylacz", "zatrzymaj odtwarzanie", "wstrzymaj", "wylacz radio", "wylacz muzyke")) {
                withContext(Dispatchers.Main) { RadioCommander.pause(app) }
                return NluOutcome("Zatrzymuję odtwarzanie.", resumeBtPlayback = false)
            }
        }

        // 3. Wznawianie odtwarzania
        if (baseNorm in setOf("graj", "wznow", "start", "kontynuuj", "graj dalej", "odtwarzaj", "wznow odtwarzanie")) {
            withContext(Dispatchers.Main) { RadioCommander.resume(app) }
            return NluOutcome("Wznawiam odtwarzanie.", resumeBtPlayback = true)
        }

        // 4. Wyłącznik snu („ustaw tryb snu na 15 minut”, „wyłącz za pół godziny”, „anuluj sen”)
        tryHandleSleepTimerCommand(app, baseNorm, normWithDigits)?.let { return it }

        // 5. Czułość Trybu Tło sterowana głosem („ustaw czułość w tle na wysoką / 4”)
        tryHandleSensitivityCommand(app, baseNorm, normWithDigits)?.let { return it }

        // 6. Głośność: wycisz / odcisz / „ścisz o 50%” / „ścisz o połowę” / „ustaw na X%” / trochę / dużo
        tryHandleVolumeCommand(app, rawText, baseNorm, normWithDigits)?.let { return it }

        // 7. Przewijanie względne („przewiń/cofnij o...”) oraz bezwzględne („przewiń do...”)
        tryHandleSeekCommand(baseNorm, normWithDigits)?.let { return it }

        // 8. Prędkość odtwarzania podcastu
        if (baseNorm.contains("przyspiesz") || baseNorm.contains("zwolnij") || baseNorm.contains("predkosc") || baseNorm.contains("tempo")) {
            val targetSpeed = when {
                normWithDigits.contains("2") && normWithDigits.contains("0") -> 2.0f
                baseNorm.contains("poltora") || normWithDigits.contains("1 5") -> 1.5f
                normWithDigits.contains("1 75") -> 1.75f
                normWithDigits.contains("1 25") || baseNorm.contains("przyspiesz") -> 1.25f
                baseNorm.contains("zwolnij") || normWithDigits.contains("0 8") -> 0.85f
                else -> 1.0f
            }
            withContext(Dispatchers.Main) { RadioCommander.setPlaybackSpeed(targetSpeed) }
            return NluOutcome("Ustawiam prędkość na $targetSpeed.")
        }

        // 9. Następny / poprzedni odcinek lub stacja + kontekstowe „daj inny”
        tryHandleNextPrevOrAnother(app, baseNorm)?.let { return it }

        // 10. Zmiana jakości strumienia
        if (baseNorm.contains("jakosc") || baseNorm.contains("bitrate") || baseNorm.contains("strumien hd")) {
            val badge = withContext(Dispatchers.Main) { RadioCommander.cycleStreamQuality() }
            return NluOutcome("Przełączam jakość strumienia na $badge.")
        }

        // 11. Ulubione
        if (baseNorm.contains("ulubion") && (baseNorm.contains("dodaj") || baseNorm.contains("usun") || baseNorm.contains("zapisz") || baseNorm.contains("zapamietaj"))) {
            val added = withContext(Dispatchers.Main) { RadioCommander.toggleCurrentItemFavorite(app) }
            return if (added) NluOutcome("Dodano do ulubionych.") else NluOutcome("Usunięto z ulubionych.")
        }

        // 12. Ramówka / Co jest grane / Kto prowadzi
        if (baseNorm.contains("co leci") || baseNorm.contains("co jest grane") || baseNorm.contains("co to za piosenka") ||
            baseNorm.contains("co to za kawalek") || baseNorm.contains("jaka audycja") || baseNorm.contains("kto prowadzi") || baseNorm.contains("ramowk")
        ) {
            return if (RadioCommander.isPodcastMode) {
                val pod = RadioCommander.currentPodcastPreset?.name.orEmpty()
                val ep = RadioCommander.currentEpisode?.title.orEmpty()
                NluOutcome("Słuchasz podcastu $pod, odcinek: ${ep.take(75)}.")
            } else {
                val st = RadioCommander.currentStationTitle
                val rds = RadioCommander.liveRdsTrack
                if (rds.isNotBlank()) NluOutcome("Na antenie $st teraz: $rds.")
                else {
                    val epgLine = RadioCommander.getCurrentRadioEpgCard()
                        .lineSequence()
                        .firstOrNull { it.contains("TERAZ") }
                        ?.replace("▶", "")
                        ?.trim()
                        .orEmpty()
                    if (epgLine.isNotBlank()) NluOutcome("Stacja $st. $epgLine.")
                    else NluOutcome("Słuchasz stacji $st na żywo.")
                }
            }
        }

        // 13. „Moje radio” / „Mój podcast” / „To co zwykle” / „Wznów ostatni podcast”
        tryHandleHabitOrLastPodcast(app, baseNorm)?.let { return it }

        // 14. Odkrywanie po nastroju / gatunku („puść coś spokojnego”, „mam ochotę na rocka”)
        tryHandleMoodDiscovery(app, baseNorm)?.let { return it }

        // 15. Samodzielny numer lub tytuł odcinka dla AKTUALNIE grającego podcastu („włącz odcinek 45”)
        tryHandleEpisodeOnCurrentPodcast(app, baseNorm, normWithDigits)?.let { return it }

        // 16. Główne rozwiązywanie: Własne Aliasy -> Podcasty (z zakresem dat, numerem, tytułem lub wznowieniem!) -> Stacje Radiowe
        return resolvePlayTargetCommand(app, baseNorm, normWithDigits)
    }

    // =========================================================================
    // 1. TRENING GŁOSOWY ALIASÓW (Z „ŻE” ORAZ BEZ „ŻE”)
    // =========================================================================

    private suspend fun tryHandleAliasTrainingCommand(app: Context, rawText: String, baseNorm: String): NluOutcome? {
        // Usuwanie skrótu
        val deleteMatch = Regex("^(?:usun|skasuj|zapomnij)\\s+(?:skrot|alias)\\s+(.+)$").find(baseNorm)
        if (deleteMatch != null) {
            val aliasKey = normalizeAliasKey(deleteMatch.groupValues.get(1))
            val removed = aliasesCache.remove(aliasKey) ?: findAliasByInflectedQuery(aliasKey)?.also { aliasesCache.remove(it.aliasNorm) }
            persistBrainWithin512Kb(app)
            return if (removed != null) NluOutcome("Usunęłam skrót ${removed.aliasDisplay}.")
            else NluOutcome("Nie miałam zapisanego skrótu $aliasKey.")
        }

        if (baseNorm in setOf("jakie mam skroty", "lista skrotow", "pokaz skroty", "moje skroty")) {
            if (aliasesCache.isEmpty()) return NluOutcome("Nie masz jeszcze zapisanych własnych skrótów. Powiedz na przykład: zapamiętaj Majcher to podcast Cyprian Majcher.")
            val names = aliasesCache.values.sortedByDescending { it.updatedAt }.take(5).joinToString(", ") { "${it.aliasDisplay} to ${it.targetName}" }
            return NluOutcome("Masz ${aliasesCache.size} skrótów: $names.")
        }

        // „zapamiętaj to jako [alias]” (dla aktualnie odtwarzanej stacji lub podcastu)
        val saveCurrentMatch = Regex("^(?:zapamietaj|zapisz)\\s+(?:to|ten podcast|te stacje|to radio)\\s+jako\\s+(.+)$").find(baseNorm)
        if (saveCurrentMatch != null) {
            val aliasRaw = saveCurrentMatch.groupValues.get(1).trim()
            val aliasKey = normalizeAliasKey(aliasRaw)
            if (aliasKey.isBlank()) return NluOutcome("Podaj nazwę skrótu.")
            val curPod = RadioCommander.currentPodcastPreset
            return if (curPod != null) {
                val entry = SavedAliasEntry(
                    aliasNorm = aliasKey,
                    aliasDisplay = aliasRaw,
                    isPodcast = true,
                    targetName = curPod.name,
                    subtitle = curPod.subtitle,
                    url = curPod.rssUrls.firstOrNull().orEmpty(),
                    artworkUrl = curPod.artworkUrl,
                    itunesId = curPod.itunesId,
                    resumeStarted = true,
                    updatedAt = System.currentTimeMillis()
                )
                aliasesCache.put(aliasKey, entry)
                persistBrainWithin512Kb(app)
                NluOutcome("Zapamiętałam: skrót $aliasRaw wznowi podcast ${curPod.name}.")
            } else {
                val stTitle = RadioCommander.currentStationTitle
                val entry = SavedAliasEntry(
                    aliasNorm = aliasKey,
                    aliasDisplay = aliasRaw,
                    isPodcast = false,
                    targetName = stTitle,
                    subtitle = RadioCommander.currentStationSubtitle,
                    url = RadioCommander.currentStreamUrl,
                    artworkUrl = RadioCommander.currentArtworkUrl,
                    itunesId = "",
                    resumeStarted = false,
                    updatedAt = System.currentTimeMillis()
                )
                aliasesCache.put(aliasKey, entry)
                persistBrainWithin512Kb(app)
                NluOutcome("Zapamiętałam: skrót $aliasRaw włączy stację $stTitle.")
            }
        }

        // Główny wzorzec: „zapamiętaj (że)? [alias] (to|jako|znaczy|oznacza|na) [cel]”
        val startsWithTrigger = baseNorm.startsWith("zapamietaj ") ||
            baseNorm.startsWith("naucz sie ") ||
            baseNorm.startsWith("ustaw skrot ") ||
            baseNorm.startsWith("dodaj skrot ") ||
            baseNorm.startsWith("zapisz skrot ")

        if (!startsWithTrigger) return null

        val body = baseNorm
            .replace(Regex("^(?:zapamietaj|naucz sie|ustaw skrot|dodaj skrot|zapisz skrot)\\s+"), "")
            .replace(Regex("^(?:ze|iz|skrot|alias)\\s+"), "")
            .trim()

        val splitRegex = Regex("^(.+?)\\s+(?:to jest|to bedzie|to|jako|znaczy|oznacza|na)\\s+(.+)$")
        val match = splitRegex.find(body) ?: return NluOutcome("Powiedz na przykład: zapamiętaj Majcher to podcast Cyprian Majcher.")

        val rawAliasPart = match.groupValues.get(1)
            .replace(Regex("^(?:skrot|alias|haslo|slowo)\\s+"), "")
            .trim()
        var rawTargetPart = match.groupValues.get(2).trim()

        val aliasKey = normalizeAliasKey(rawAliasPart)
        if (aliasKey.isBlank() || rawTargetPart.isBlank()) {
            return NluOutcome("Nie udało się odczytać nazwy skrótu lub stacji.")
        }

        val forceAlwaysLatest = rawTargetPart.contains("zawsze najnowszy") || rawTargetPart.contains("najnowszy odcinek")
        val resumeStartedFlag = !forceAlwaysLatest

        rawTargetPart = rawTargetPart
            .replace(Regex("\\s+(?:od zaczetego odcinka|od ostatniego odcinka|od miejsca przerwania|wznawiaj odcinek|wznawiaj|kontynuuj|zawsze najnowszy|najnowszy odcinek).*$"), "")
            .trim()

        val wantsPodcast = rawTargetPart.startsWith("podcast ") || rawTargetPart.contains(" podcast") || rawTargetPart.startsWith("kanal ") || rawTargetPart.startsWith("audycja ")
        val wantsRadio = rawTargetPart.startsWith("radio ") || rawTargetPart.startsWith("stacja ") || rawTargetPart.startsWith("stacje ")

        val cleanTarget = rawTargetPart
            .replace(Regex("^(?:podcast|kanal|audycja|stacja|stacje)\\s+"), "")
            .trim()
        val cleanTargetNoRadio = cleanTarget.removePrefix("radio ").trim().ifBlank { cleanTarget }

        // Szukamy podcastu jeśli wskazano podcast lub nie wskazano jawnie radia
        if (wantsPodcast || !wantsRadio) {
            val resolvedPod = findBestPodcastChannel(app, cleanTargetNoRadio, allowOnlineLookup = true)
            if (resolvedPod != null) {
                val entry = SavedAliasEntry(
                    aliasNorm = aliasKey,
                    aliasDisplay = rawAliasPart,
                    isPodcast = true,
                    targetName = resolvedPod.name,
                    subtitle = resolvedPod.subtitle,
                    url = resolvedPod.rssUrls.firstOrNull().orEmpty(),
                    artworkUrl = resolvedPod.artworkUrl,
                    itunesId = resolvedPod.itunesId,
                    resumeStarted = resumeStartedFlag,
                    updatedAt = System.currentTimeMillis()
                )
                aliasesCache.put(aliasKey, entry)
                persistBrainWithin512Kb(app)
                val modeInfo = if (resumeStartedFlag) "i wznawia ostatnio zaczęty odcinek" else "od najnowszego odcinka"
                return NluOutcome("Zapamiętałam: $rawAliasPart to podcast ${resolvedPod.name} $modeInfo.")
            }
        }

        // Szukamy stacji radiowej
        val presetRadio = findBestCatalogRadio(cleanTarget) ?: findBestCatalogRadio(cleanTargetNoRadio)
        if (presetRadio != null) {
            val entry = SavedAliasEntry(
                aliasNorm = aliasKey,
                aliasDisplay = rawAliasPart,
                isPodcast = false,
                targetName = presetRadio.name,
                subtitle = presetRadio.subtitle,
                url = presetRadio.streamUrl,
                artworkUrl = presetRadio.artworkUrl,
                itunesId = "",
                resumeStarted = false,
                updatedAt = System.currentTimeMillis()
            )
            aliasesCache.put(aliasKey, entry)
            persistBrainWithin512Kb(app)
            return NluOutcome("Zapamiętałam: $rawAliasPart to stacja ${presetRadio.name}.")
        }

        val onlineHits = RadioCommander.searchRadioBrowserStations(cleanTargetNoRadio, limit = 5)
        if (onlineHits.isNotEmpty() && !wantsPodcast) {
            val best = onlineHits.first()
            val entry = SavedAliasEntry(
                aliasNorm = aliasKey,
                aliasDisplay = rawAliasPart,
                isPodcast = false,
                targetName = best.name,
                subtitle = best.subtitle,
                url = best.streamUrl,
                artworkUrl = best.artworkUrl,
                itunesId = "",
                resumeStarted = false,
                updatedAt = System.currentTimeMillis()
            )
            aliasesCache.put(aliasKey, entry)
            persistBrainWithin512Kb(app)
            return NluOutcome("Zapamiętałam: $rawAliasPart to stacja ${best.name}.")
        }

        // Ostatni fallback online dla podcastu
        val fallbackPod = OnlineCatalogRepository.searchItunesPodcastsOnline(cleanTargetNoRadio, limit = 5, strictPolishOnly = false).firstOrNull()
        if (fallbackPod != null) {
            val entry = SavedAliasEntry(
                aliasNorm = aliasKey,
                aliasDisplay = rawAliasPart,
                isPodcast = true,
                targetName = fallbackPod.name,
                subtitle = fallbackPod.subtitle,
                url = fallbackPod.rssUrls.firstOrNull().orEmpty(),
                artworkUrl = fallbackPod.artworkUrl,
                itunesId = fallbackPod.itunesId,
                resumeStarted = resumeStartedFlag,
                updatedAt = System.currentTimeMillis()
            )
            aliasesCache.put(aliasKey, entry)
            persistBrainWithin512Kb(app)
            return NluOutcome("Zapamiętałam: $rawAliasPart to podcast ${fallbackPod.name}.")
        }

        return NluOutcome("Nie znalazłam w katalogu pozycji $cleanTargetNoRadio do przypisania skrótu.")
    }

    private fun normalizeAliasKey(raw: String): String =
        normalizePl(raw)
            .replace(Regex("^(?:wlacz|przelacz na|przelacz|zmien na|zmien|pusc|odtworz)\\s+"), "")
            .trim()

    private fun findAliasByInflectedQuery(queryNorm: String): SavedAliasEntry? {
        if (aliasesCache.isEmpty() || queryNorm.isBlank()) return null
        aliasesCache.get(queryNorm)?.let { return it }
        val qStem = stemPl(queryNorm)
        return aliasesCache.values.firstOrNull { entry ->
            val aStem = stemPl(entry.aliasNorm)
            entry.aliasNorm == queryNorm ||
                (aStem.length >= 4 && qStem == aStem) ||
                (entry.aliasNorm.length >= 5 && levenshteinSimilarity(entry.aliasNorm, queryNorm) >= 0.84f)
        }
    }

    private fun matchLeadingAliasWithRemainder(cleanQuery: String): Pair<SavedAliasEntry, String>? {
        if (aliasesCache.isEmpty() || cleanQuery.isBlank()) return null
        val words = cleanQuery.split(" ").filter { it.isNotBlank() }
        if (words.isEmpty()) return null

        // Sprawdzamy od najdłuższego prefiksu (3 słowa -> 2 słowa -> 1 słowo)
        val maxPrefix = min(3, words.size)
        for (len in maxPrefix downTo 1) {
            val prefix = words.subList(0, len).joinToString(" ")
            val matched = findAliasByInflectedQuery(prefix)
            if (matched != null) {
                val remainder = if (len < words.size) words.subList(len, words.size).joinToString(" ") else ""
                return matched to remainder.trim()
            }
        }
        return null
    }

    // =========================================================================
    // 2. GŁOŚNOŚĆ PROCENTOWA, UŁAMKOWA („O POŁOWĘ / O 50%”), WYCISZANIE
    // =========================================================================

    private suspend fun tryHandleVolumeCommand(
        app: Context,
        rawText: String,
        baseNorm: String,
        normWithDigits: String
    ): NluOutcome? {
        // Wycisz / Odcisz
        if (baseNorm in setOf("wycisz", "wycisz dzwiek", "wycisz radio", "wycisz muzyke", "calkiem cicho", "zero glosu", "mute")) {
            withContext(Dispatchers.Main) { RadioCommander.mutePlaybackAudio() }
            return NluOutcome("Wyciszam dźwięk.")
        }
        if (baseNorm in setOf("odcisz", "odcisz dzwiek", "przywroc glos", "przywroc dzwiek", "wlacz dzwiek", "wlacz glos")) {
            val restored = withContext(Dispatchers.Main) { RadioCommander.unmutePlaybackAudio() }
            return NluOutcome("Przywracam głośność na $restored procent.")
        }

        val mentionsDown = baseNorm.contains("scisz") || baseNorm.contains("ciszej") ||
            baseNorm.contains("przycisz") || baseNorm.contains("zmniejsz glosnosc") || baseNorm.contains("za glosno")
        val mentionsUp = baseNorm.contains("glosniej") || baseNorm.contains("podglos") ||
            baseNorm.contains("zwieksz glosnosc") || baseNorm.contains("za cicho") || baseNorm.contains("nie slysze")
        val mentionsVolWord = baseNorm.contains("glosnosc") || rawText.contains("%") || baseNorm.contains("procent")

        if (!mentionsDown && !mentionsUp && !mentionsVolWord &&
            !baseNorm.contains("na maksa") && !baseNorm.contains("pelna moc")
        ) {
            return null
        }

        if (baseNorm.contains("na maksa") || baseNorm.contains("maksymalna glosnosc") || baseNorm.contains("pelna glosnosc")) {
            withContext(Dispatchers.Main) { RadioCommander.adjustVolumePercent(100) }
            return NluOutcome("Daję pełną głośność: 100 procent.")
        }

        // Ułamki słowne: „o połowę” / „o pół” (50%), „o ćwierć” / „o jedną czwartą” (25%), „o jedną trzecią” (33%)
        val fractionPct: Int? = when {
            baseNorm.contains("o polowe") || baseNorm.contains("o pol") || baseNorm.contains("w polowie") || baseNorm.contains("na pol") -> 50
            baseNorm.contains("o cwierc") || baseNorm.contains("jedna czwarta") -> 25
            baseNorm.contains("jedna trzecia") -> 33
            baseNorm.contains("dwie trzecie") -> 66
            baseNorm.contains("trzy czwarte") -> 75
            else -> null
        }

        val explicitRelativeNumberPct = Regex("\\bo\\s+(\\d{1,3})\\s*(?:procent|proc)?\\b")
            .find(normWithDigits)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()

        // A. Zmiana względna („ścisz o 50%”, „ścisz o połowę”, „podgłośnij o 30%”)
        val relPct = explicitRelativeNumberPct ?: if (mentionsDown || mentionsUp) fractionPct else null
        if (relPct != null && (mentionsDown || mentionsUp)) {
            val isDecrease = mentionsDown && !mentionsUp
            val resultingPct = withContext(Dispatchers.Main) {
                RadioCommander.scaleVolumeByRelativePercent(relPct.coerceIn(1, 100), decrease = isDecrease)
            }
            return if (isDecrease) {
                NluOutcome("Ściszam o $relPct procent — głośność wynosi teraz $resultingPct procent.")
            } else {
                NluOutcome("Podgłaśniam o $relPct procent — głośność wynosi teraz $resultingPct procent.")
            }
        }

        // B. Bezwzględny poziom procentowy („ustaw głośność na 40%”, „głośność 50”, „daj głośność na połowę”)
        val absPct = Regex("(?:glosnosc|ustaw|daj|na)\\s*(?:na\\s*)?(\\d{1,3})\\s*(?:procent|proc)?")
            .find(normWithDigits)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: if (mentionsVolWord && fractionPct != null) fractionPct else null

        if (absPct != null && !baseNorm.contains(" o ")) {
            val clamped = absPct.coerceIn(0, 100)
            withContext(Dispatchers.Main) { RadioCommander.adjustVolumePercent(clamped) }
            return NluOutcome("Ustawiam głośność na $clamped procent.")
        }

        // C. Stopniowanie potoczne: trochę / standardowo / dużo
        val isSmallStep = baseNorm.contains("troche") || baseNorm.contains("lekko") || baseNorm.contains("odrobine") || baseNorm.contains("ciut")
        val isBigStep = baseNorm.contains("duzo") || baseNorm.contains("mocno") || baseNorm.contains("znacznie") || baseNorm.contains("bardzo")
        val deltaPoints = when {
            isSmallStep -> 8
            isBigStep -> 28
            else -> 16
        }

        if (mentionsDown) {
            val newVal = withContext(Dispatchers.Main) {
                val target = (RadioCommander.getCurrentVolumePercent() - deltaPoints).coerceAtLeast(4)
                RadioCommander.adjustVolumePercent(target)
                target
            }
            return NluOutcome(if (isSmallStep) "Ściszam lekko do $newVal procent." else "Ściszam do $newVal procent.")
        }

        if (mentionsUp) {
            val newVal = withContext(Dispatchers.Main) {
                val target = (RadioCommander.getCurrentVolumePercent() + deltaPoints).coerceAtMost(100)
                RadioCommander.adjustVolumePercent(target)
                target
            }
            return NluOutcome(if (isBigStep) "Podgłaśniam mocno do $newVal procent." else "Podgłaśniam do $newVal procent.")
        }

        return null
    }

    // =========================================================================
    // 3. PRZEWIJANIE WZGLĘDNE („O ...”) I BEZWZGLĘDNE („DO ...”)
    // =========================================================================

    private suspend fun tryHandleSeekCommand(baseNorm: String, normWithDigits: String): NluOutcome? {
        if (baseNorm.contains("od poczatku") || baseNorm.contains("na sam poczatek")) {
            withContext(Dispatchers.Main) { RadioCommander.seekToMs(0L) }
            return NluOutcome("Przewijam odcinek na sam początek.")
        }

        if (baseNorm.contains("przeskocz reklam") || baseNorm.contains("pomin reklam")) {
            withContext(Dispatchers.Main) { RadioCommander.seekRelativeMs(90_000L) }
            return NluOutcome("Przeskakuję o półtorej minuty do przodu.")
        }

        val hasSeekVerb = baseNorm.contains("przewin") || baseNorm.contains("cofnij") ||
            baseNorm.contains("skocz do") || baseNorm.contains("do przodu") || baseNorm.contains("do tylu") ||
            (baseNorm.contains("ustaw na") && (baseNorm.contains("minut") || baseNorm.contains("godzin") || baseNorm.contains("sekund")))

        if (!hasSeekVerb) return null

        // Sprawdzenie, czy to skok BEZWZGLĘDNY („przewiń do 15 minuty”, „skocz do 1 godziny 20 minuty”)
        val isAbsoluteSeek = (baseNorm.contains("przewin do ") || baseNorm.contains("skocz do ") ||
            baseNorm.contains("przejdz do ") || baseNorm.contains("ustaw na ")) && !baseNorm.contains("do przodu") && !baseNorm.contains("do tylu")

        val parsedMs = extractDurationMsFromNormalizedText(baseNorm, normWithDigits)

        if (isAbsoluteSeek && parsedMs != null) {
            withContext(Dispatchers.Main) { RadioCommander.seekToMs(parsedMs) }
            return NluOutcome("Przewijam do ${formatSpokenTime(parsedMs)}.")
        }

        val backward = baseNorm.contains("cofnij") || baseNorm.contains("do tylu") || baseNorm.contains("wstecz")
        val deltaMs = parsedMs ?: if (backward) 20_000L else 30_000L
        val signedMs = if (backward) -deltaMs else deltaMs
        withContext(Dispatchers.Main) { RadioCommander.seekRelativeMs(signedMs) }
        return if (backward) {
            NluOutcome("Cofam o ${formatSpokenTime(deltaMs)}.")
        } else {
            NluOutcome("Przewijam do przodu o ${formatSpokenTime(deltaMs)}.")
        }
    }

    private fun extractDurationMsFromNormalizedText(baseNorm: String, normWithDigits: String): Long? {
        var totalMs = 0L
        var matchedAny = false

        if (baseNorm.contains("poltorej godziny")) {
            totalMs += 90L * 60_000L
            matchedAny = true
        } else if (baseNorm.contains("pol godziny") || baseNorm.contains("polowe godziny")) {
            totalMs += 30L * 60_000L
            matchedAny = true
        }

        if (baseNorm.contains("poltorej minuty")) {
            totalMs += 90_000L
            matchedAny = true
        } else if (baseNorm.contains("pol minuty")) {
            totalMs += 30_000L
            matchedAny = true
        }

        Regex("(\\d{1,3})\\s*godz").find(normWithDigits)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { h ->
            totalMs += h * 3_600_000L
            matchedAny = true
        }
        Regex("(\\d{1,4})\\s*min").find(normWithDigits)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { m ->
            totalMs += m * 60_000L
            matchedAny = true
        }
        Regex("(\\d{1,4})\\s*sek").find(normWithDigits)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { s ->
            totalMs += s * 1_000L
            matchedAny = true
        }

        if (!matchedAny) {
            val bareNum = Regex("(\\d{1,4})").find(normWithDigits)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (bareNum != null) {
                totalMs = bareNum * 60_000L
                matchedAny = true
            }
        }
        return if (matchedAny && totalMs >= 0L) totalMs else null
    }

    private fun formatSpokenTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        val parts = mutableListOf<String>()
        if (h > 0L) parts.add("$h godz.")
        if (m > 0L) parts.add("$m min")
        if (s > 0L || parts.isEmpty()) parts.add("$s sek.")
        return parts.joinToString(" ")
    }

    // =========================================================================
    // 4. WYŁĄCZNIK SNU ORAZ CZUŁOŚĆ TŁA
    // =========================================================================

    private fun tryHandleSleepTimerCommand(app: Context, baseNorm: String, normWithDigits: String): NluOutcome? {
        val isSleepQuery = baseNorm.contains("tryb snu") || baseNorm.contains("wylacznik snu") ||
            baseNorm.contains("timer snu") ||
            ((baseNorm.contains("wylacz") || baseNorm.contains("zatrzymaj") || baseNorm.contains("uspij")) && baseNorm.contains(" za ") &&
                (baseNorm.contains("minut") || baseNorm.contains("godzin")))

        if (!isSleepQuery) return null

        if (baseNorm.contains("anuluj") || baseNorm.contains("wylacz tryb snu") || baseNorm.contains("wylacz wylacznik snu") || baseNorm.contains("skasuj")) {
            sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
            sleepTimerRunnable = null
            sleepTimerEndWallMs = 0L
            return NluOutcome("Wyłącznik snu został anulowany.")
        }

        if (baseNorm.contains("ile zostalo") || baseNorm.contains("sprawdz")) {
            val rem = sleepTimerEndWallMs - System.currentTimeMillis()
            return if (rem > 15_000L) {
                NluOutcome("Do automatycznego zatrzymania pozostało ${(rem / 60_000L).coerceAtLeast(1L)} minut.")
            } else {
                NluOutcome("Wyłącznik snu nie jest teraz aktywny.")
            }
        }

        val durationMs = extractDurationMsFromNormalizedText(baseNorm, normWithDigits) ?: (15L * 60_000L)
        val clampedMs = durationMs.coerceIn(60_000L, 6L * 3_600_000L)
        sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            sleepTimerEndWallMs = 0L
            RadioCommander.pause(app.applicationContext)
        }
        sleepTimerRunnable = task
        sleepTimerEndWallMs = System.currentTimeMillis() + clampedMs
        mainHandler.postDelayed(task, clampedMs)

        val mins = (clampedMs / 60_000L).coerceAtLeast(1L)
        return NluOutcome("Ustawiłam wyłącznik snu na $mins minut.")
    }

    private fun tryHandleSensitivityCommand(app: Context, baseNorm: String, normWithDigits: String): NluOutcome? {
        if (!baseNorm.contains("czulosc")) return null
        val cur = RadioCommander.getGuardSensitivity(app)
        val targetLevel = when {
            baseNorm.contains("maksymaln") || normWithDigits.contains("5") -> 5
            baseNorm.contains("bardzo nisk") || normWithDigits.contains("1") -> 1
            baseNorm.contains("wysok") || normWithDigits.contains("4") -> 4
            baseNorm.contains("nisk") || normWithDigits.contains("2") -> 2
            baseNorm.contains("standard") || baseNorm.contains("normaln") || baseNorm.contains("sredni") || normWithDigits.contains("3") -> 3
            baseNorm.contains("zwieksz") || baseNorm.contains("wieksz") || baseNorm.contains("wyzsz") -> (cur + 1).coerceAtMost(5)
            baseNorm.contains("zmniejsz") || baseNorm.contains("mniejsz") || baseNorm.contains("nizsz") -> (cur - 1).coerceAtLeast(1)
            else -> cur
        }
        val applied = RadioCommander.setGuardSensitivity(app, targetLevel)
        val label = VoiceGuardService.getSensitivityShortTitle(applied)
        return NluOutcome("Ustawiłam czułość nasłuchu w tle na poziom $applied z 5: $label.")
    }

    // =========================================================================
    // 5. KONTEKST, NAWYKI, NASTROJE ORAZ BIEŻĄCY PODCAST
    // =========================================================================

    private suspend fun tryHandleNextPrevOrAnother(app: Context, baseNorm: String): NluOutcome? {
        // Następny / poprzedni odcinek tego samego podcastu
        if (RadioCommander.isPodcastMode && baseNorm.contains("odcinek")) {
            val curPod = RadioCommander.currentPodcastPreset
            val curEp = RadioCommander.currentEpisode
            if (curPod != null && (baseNorm.contains("nastepn") || baseNorm.contains("kolejn") || baseNorm.contains("starsz") || baseNorm.contains("poprzedni") || baseNorm.contains("nowsz"))) {
                val eps = RadioCommander.fetchPodcastEpisodesList(curPod, maxCount = 150)
                if (eps.size >= 2) {
                    val curIdx = eps.indexOfFirst { it.audioUrl == curEp?.audioUrl }.let { if (it < 0) 0 else it }
                    val targetIdx = if (baseNorm.contains("nowsz") || baseNorm.contains("poprzedni")) {
                        (curIdx - 1).coerceAtLeast(0)
                    } else {
                        (curIdx + 1).coerceAtMost(eps.size - 1)
                    }
                    val chosen = eps.get(targetIdx)
                    withContext(Dispatchers.Main) {
                        RadioCommander.playPodcastEpisode(curPod, chosen, autoResume = true, speakConfirm = false)
                    }
                    return NluOutcome("Przełączam na odcinek: ${chosen.title.take(65)}.")
                }
            }
        }

        // „Daj inny” / „Zmień na coś innego”
        if (baseNorm in setOf("daj inny", "daj inna", "cos innego", "zmien na inny", "zmien na inna", "inny podcast", "inna stacja", "nastepny kanal")) {
            if (RadioCommander.isPodcastMode && lastCategoryCandidatesPods.size >= 2) {
                lastCandidateCursor = (lastCandidateCursor + 1) % lastCategoryCandidatesPods.size
                val nextPod = lastCategoryCandidatesPods.get(lastCandidateCursor)
                return launchPodcastSmart(app, nextPod, forceLatest = false, episodeSelector = "")
            }
            if (!RadioCommander.isPodcastMode && lastCategoryCandidatesRadios.size >= 2) {
                lastCandidateCursor = (lastCandidateCursor + 1) % lastCategoryCandidatesRadios.size
                val nextHit = lastCategoryCandidatesRadios.get(lastCandidateCursor)
                return playOnlineRadioHitAndRecord(app, nextHit)
            }
            withContext(Dispatchers.Main) { RadioCommander.nextRadioPreset(speakConfirm = false) }
            return NluOutcome("Przełączam na ${RadioCommander.currentStationTitle}.")
        }

        // Następna / poprzednia stacja
        if (baseNorm.contains("nastepn") && (baseNorm.contains("stacj") || baseNorm.contains("radi") || baseNorm == "nastepna" || baseNorm == "dalej")) {
            withContext(Dispatchers.Main) { RadioCommander.nextRadioPreset(speakConfirm = false) }
            return NluOutcome("Przełączam na ${RadioCommander.currentStationTitle}.")
        }
        if (baseNorm.contains("poprzedni") && (baseNorm.contains("stacj") || baseNorm.contains("radi") || baseNorm == "poprzednia")) {
            withContext(Dispatchers.Main) { RadioCommander.prevRadioPreset(speakConfirm = false) }
            return NluOutcome("Wracam do ${RadioCommander.currentStationTitle}.")
        }

        return null
    }

    private suspend fun tryHandleHabitOrLastPodcast(app: Context, baseNorm: String): NluOutcome? {
        if (baseNorm.contains("ostatni podcast") || (baseNorm.contains("wznow") && baseNorm.contains("podcast"))) {
            val ok = withContext(Dispatchers.Main) { RadioCommander.resumeLastPodcast(app, speakConfirm = false) }
            return if (ok) NluOutcome("Wznawiam ostatnio słuchany podcast.")
            else NluOutcome("Brak zapisanego podcastu w historii.")
        }

        val asksMyRoutine = baseNorm.contains("moje radio") || baseNorm.contains("moj podcast") ||
            baseNorm.contains("to co zwykle") || baseNorm.contains("jak zwykle") || baseNorm.contains("ulubione radio")
        if (!asksMyRoutine) return null

        val bucket = currentDayBucket()
        val wantsPod = baseNorm.contains("podcast")
        val prefix = "$bucket|${if (wantsPod) "P" else "R"}|"
        val bestHabitName = habitsCache.entries
            .filter { it.key.startsWith(prefix) }
            .maxByOrNull { it.value }
            ?.key
            ?.substringAfterLast("|")

        if (!bestHabitName.isNullOrBlank()) {
            return resolvePlayTargetCommand(app, bestHabitName, bestHabitName)
        }

        if (wantsPod) {
            val ok = withContext(Dispatchers.Main) { RadioCommander.resumeLastPodcast(app, speakConfirm = false) }
            if (ok) return NluOutcome("Wznawiam Twój ostatni podcast.")
        }
        val favs = FavoritesAndRecentsStore.getFavoriteRadios(app)
        if (favs.isNotEmpty()) {
            val firstFav = favs.first()
            return resolvePlayTargetCommand(app, normalizePl(firstFav.name), normalizePl(firstFav.name))
        }
        return null
    }

    private suspend fun tryHandleMoodDiscovery(app: Context, baseNorm: String): NluOutcome? {
        val isDiscoveryPhrase = baseNorm.contains("pusc cos ") || baseNorm.contains("wlacz cos ") ||
            baseNorm.contains("mam ochote na ") || baseNorm.contains("jakies wiadomosci") ||
            baseNorm.contains("jakis podcast ") || baseNorm.contains("jakies radio ")

        if (!isDiscoveryPhrase) return null

        when {
            baseNorm.contains("spokojn") || baseNorm.contains("relaks") || baseNorm.contains("chill") || baseNorm.contains("jazz") || baseNorm.contains("do snu") -> {
                val stations = OnlineCatalogRepository.getRadiosForCategory(app, "r_chill_jazz")
                if (stations.isNotEmpty()) {
                    lastCategoryCandidatesRadios = stations
                    lastCandidateCursor = 0
                    return playOnlineRadioHitAndRecord(app, stations.first())
                }
            }
            baseNorm.contains("rock") || baseNorm.contains("gitar") || baseNorm.contains("mocniejsz") -> {
                val stations = OnlineCatalogRepository.getRadiosForCategory(app, "r_rock")
                if (stations.isNotEmpty()) {
                    lastCategoryCandidatesRadios = stations
                    lastCandidateCursor = 0
                    return playOnlineRadioHitAndRecord(app, stations.first())
                }
            }
            baseNorm.contains("wiadomosc") || baseNorm.contains("informacj") || baseNorm.contains("polityk") -> {
                val tok = Catalog.radios.firstOrNull { it.name.contains("TOK", ignoreCase = true) }
                if (tok != null) {
                    withContext(Dispatchers.Main) { RadioCommander.playRadioPreset(tok, speakConfirm = false) }
                    recordPlayHabit(app, isPodcast = false, name = tok.name)
                    return NluOutcome("Włączam wiadomości w ${tok.name}.")
                }
            }
            baseNorm.contains("naukow") || baseNorm.contains("kosmos") || baseNorm.contains("technolog") -> {
                val pods = OnlineCatalogRepository.getPodcastsForCategory(app, "p_science_tech")
                if (pods.isNotEmpty()) {
                    lastCategoryCandidatesPods = pods
                    lastCandidateCursor = 0
                    return launchPodcastSmart(app, pods.first(), forceLatest = false, episodeSelector = "")
                }
            }
            baseNorm.contains("kryminal") || baseNorm.contains("zagadk") -> {
                val pods = OnlineCatalogRepository.getPodcastsForCategory(app, "p_crime")
                if (pods.isNotEmpty()) {
                    lastCategoryCandidatesPods = pods
                    lastCandidateCursor = 0
                    return launchPodcastSmart(app, pods.first(), forceLatest = false, episodeSelector = "")
                }
            }
            baseNorm.contains("histori") || baseNorm.contains("wojn") -> {
                val pods = OnlineCatalogRepository.getPodcastsForCategory(app, "p_history")
                if (pods.isNotEmpty()) {
                    lastCategoryCandidatesPods = pods
                    lastCandidateCursor = 0
                    return launchPodcastSmart(app, pods.first(), forceLatest = false, episodeSelector = "")
                }
            }
            baseNorm.contains("do jazdy") || baseNorm.contains("klasyk") || baseNorm.contains("lata 80") || baseNorm.contains("zlote") -> {
                val stations = OnlineCatalogRepository.getRadiosForCategory(app, "r_80s90s")
                if (stations.isNotEmpty()) {
                    lastCategoryCandidatesRadios = stations
                    lastCandidateCursor = 0
                    return playOnlineRadioHitAndRecord(app, stations.first())
                }
            }
        }
        return null
    }

    private suspend fun tryHandleEpisodeOnCurrentPodcast(app: Context, baseNorm: String, normWithDigits: String): NluOutcome? {
        val curPod = RadioCommander.currentPodcastPreset ?: return null
        val stripped = normWithDigits.replace(Regex("^(?:wlacz|przelacz na|przelacz|zmien na|zmien|pusc|odtworz|daj)\\s+"), "").trim()
        if (stripped.startsWith("odcinek ") || stripped.startsWith("numer ") || stripped.startsWith("nr ")) {
            return launchPodcastSmart(app, curPod, forceLatest = false, episodeSelector = stripped)
        }
        return null
    }

    // =========================================================================
    // 6. GŁÓWNE ROZWIĄZYWANIE CELU: ALIAS -> PODCAST (NUMER / TYTUŁ / DATA / RESUME) -> RADIO
    // =========================================================================

    private suspend fun resolvePlayTargetCommand(app: Context, baseNorm: String, normWithDigits: String): NluOutcome {
        val forceLatest = baseNorm.contains("najnowszy odcinek") || baseNorm.contains("zawsze najnowszy") || baseNorm.contains("swiezy odcinek")

        val strippedAction = normWithDigits
            .replace(Regex("^(?:wlacz|przelacz na|przelacz|zmien na|zmien|pusc|odtworz|posluchaj|zagraj|znajdz|szukaj|poprosze|chce|daj)\\s+"), "")
            .replace("najnowszy odcinek", "")
            .replace("swiezy odcinek", "")
            .trim()
            .ifBlank { normWithDigits }

        val wantsPodcastExplicitly = baseNorm.contains("podcast") || baseNorm.contains("odcinek") ||
            baseNorm.contains("audycj") || baseNorm.contains("z okresu")
        val wantsRadioExplicitly = (baseNorm.contains("stacj") || baseNorm.contains(" fm") || baseNorm.startsWith("radio ")) &&
            !baseNorm.contains("radio naukowe") && !wantsPodcastExplicitly

        val queryNoTypePrefix = strippedAction
            .replace(Regex("^(?:podcast|kanal|audycje|audycja|stacje|stacja)\\s+"), "")
            .trim()
            .ifBlank { strippedAction }

        // A. Sprawdzenie zapisanych przez użytkownika ALIASÓW (np. „Majcher”, „Majcher 45”, „Majcher z okresu...”)
        matchLeadingAliasWithRemainder(queryNoTypePrefix)?.let { (aliasEntry, remainderSelector) ->
            return if (aliasEntry.isPodcast) {
                val podPreset = OnlineCatalogRepository.findPodcastByName(app, aliasEntry.targetName)
                    ?: OnlineCatalogRepository.buildDynamicPodcastPreset(
                        name = aliasEntry.targetName,
                        subtitle = aliasEntry.subtitle.ifBlank { "Polski Podcast" },
                        rssUrl = aliasEntry.url,
                        artworkUrl = aliasEntry.artworkUrl,
                        itunesId = aliasEntry.itunesId
                    )
                OnlineCatalogRepository.registerPodcast(podPreset)
                launchPodcastSmart(
                    app = app,
                    pod = podPreset,
                    forceLatest = forceLatest || !aliasEntry.resumeStarted,
                    episodeSelector = remainderSelector
                )
            } else {
                val catRadio = Catalog.radios.firstOrNull { it.name.equals(aliasEntry.targetName, ignoreCase = true) }
                if (catRadio != null) {
                    withContext(Dispatchers.Main) { RadioCommander.playRadioPreset(catRadio, speakConfirm = false) }
                    recordPlayHabit(app, isPodcast = false, name = catRadio.name)
                    NluOutcome("Włączam ${catRadio.name}.")
                } else if (aliasEntry.url.startsWith("http")) {
                    playOnlineRadioHitAndRecord(
                        app,
                        OnlineRadioHit(aliasEntry.targetName, aliasEntry.url, aliasEntry.subtitle, aliasEntry.artworkUrl)
                    )
                } else {
                    withContext(Dispatchers.Main) { RadioCommander.playOnlineRadioByName(aliasEntry.targetName, speakConfirm = false) }
                    recordPlayHabit(app, isPodcast = false, name = aliasEntry.targetName)
                    NluOutcome("Włączam ${aliasEntry.targetName}.")
                }
            }
        }

        // B. Wyodrębnienie zakresu dat (np. „z okresu 1 maja do 15 maja 2026 roku” / „od 1 do 15 maja”)
        val dateRangeInfo = extractDateRangeAndCleanQuery(queryNoTypePrefix)
        val effectiveQueryForChannel = dateRangeInfo?.first ?: queryNoTypePrefix
        val requestedDateRange = dateRangeInfo?.second

        // C. Dopasowanie kanału PODCASTOWEGO wraz z oddzieleniem ewentualnego numeru lub tytułu odcinka!
        if (!wantsRadioExplicitly || wantsPodcastExplicitly) {
            val channelSplit = splitPodcastChannelAndEpisodeSelector(
                app = app,
                fullQuery = effectiveQueryForChannel.removePrefix("radio ").takeIf { !effectiveQueryForChannel.startsWith("radio naukowe") } ?: effectiveQueryForChannel,
                allowOnlinePrefixLookup = wantsPodcastExplicitly || requestedDateRange != null || effectiveQueryForChannel.contains("odcinek")
            )
            if (channelSplit != null) {
                val (matchedPod, episodeSelector) = channelSplit
                if (requestedDateRange != null) {
                    return handlePodcastDateRangeSelection(app, matchedPod, requestedDateRange.first, requestedDateRange.second)
                }
                return launchPodcastSmart(app, matchedPod, forceLatest = forceLatest, episodeSelector = episodeSelector)
            }
        }

        // D. Dopasowanie STACJI RADIOWEJ z katalogu głównego i znanego z pamięci (z Fuzzy Matchingiem)
        val cleanRadioTarget = queryNoTypePrefix.removePrefix("radio ").trim().ifBlank { queryNoTypePrefix }
        val matchedPresetRadio = findBestCatalogRadio(queryNoTypePrefix) ?: findBestCatalogRadio(cleanRadioTarget)
        if (matchedPresetRadio != null && !wantsPodcastExplicitly) {
            withContext(Dispatchers.Main) { RadioCommander.playRadioPreset(matchedPresetRadio, speakConfirm = false) }
            recordPlayHabit(app, isPodcast = false, name = matchedPresetRadio.name)
            return NluOutcome("Włączam ${matchedPresetRadio.name}.")
        }

        // E. Wyszukanie polskich stacji online (Radio-Browser)
        if (!wantsPodcastExplicitly) {
            val onlineRadioHits = RadioCommander.searchRadioBrowserStations(cleanRadioTarget, limit = 6)
            if (onlineRadioHits.isNotEmpty()) {
                return playOnlineRadioHitAndRecord(app, onlineRadioHits.first())
            }
        }

        // F. Pełny fallback iTunes Podcasty PL (wraz z podziałem na kanał + odcinek dla nieznanych jeszcze kanałów, np. „Cyprian Majcher 15”)
        val onlineChannelSplit = splitPodcastChannelAndEpisodeSelector(app, effectiveQueryForChannel, allowOnlinePrefixLookup = true)
        if (onlineChannelSplit != null) {
            val (pod, epSelector) = onlineChannelSplit
            if (requestedDateRange != null) {
                return handlePodcastDateRangeSelection(app, pod, requestedDateRange.first, requestedDateRange.second)
            }
            return launchPodcastSmart(app, pod, forceLatest = forceLatest, episodeSelector = epSelector)
        }

        return NluOutcome("Nie znalazłam stacji ani podcastu dla polecenia: $queryNoTypePrefix.")
    }

    private suspend fun playOnlineRadioHitAndRecord(app: Context, hit: OnlineRadioHit): NluOutcome {
        val prepared = RadioCommander.prepareOnlineRadioStateForAuto(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl)
        withContext(Dispatchers.Main) {
            val exo = RadioCommander.ensurePlayer(app)
            exo.setMediaItem(prepared)
            exo.prepare()
            exo.play()
            RadioCommander.notifyUiState(app)
        }
        recordPlayHabit(app, isPodcast = false, name = hit.name)
        return NluOutcome("Włączam stację ${hit.name}.")
    }

    // =========================================================================
    // 7. INTELIGENTNY START PODCASTU: WZNÓW ZACZĘTY / PO NUMERZE / PO TYTULE
    // =========================================================================

    private suspend fun launchPodcastSmart(
        app: Context,
        pod: PodcastPreset,
        forceLatest: Boolean,
        episodeSelector: String
    ): NluOutcome {
        val cleanSelector = episodeSelector
            .replace(Regex("^(?:odcinek|odc|nr|numer|epizod|na temat|o tym jak|rozmowa z|wywiad z)\\s+"), "")
            .trim()

        val explicitEpNumber = extractEpisodeNumberFromSelector(episodeSelector)

        // 1. Gdy użytkownik podał TYLKO nazwę podcastu lub alias (brak numeru i brak tytułu odcinka) -> WZNÓW ZACZĘTY ODCINEK!
        if (!forceLatest && explicitEpNumber == null && cleanSelector.isBlank()) {
            val unfinished = PodcastHistoryStore.getLatestForPodcast(app, pod.name)
            if (unfinished != null) {
                withContext(Dispatchers.Main) {
                    RadioCommander.resumeSavedPodcast(unfinished, speakConfirm = false)
                }
                recordPlayHabit(app, isPodcast = true, name = pod.name)
                val resumeMin = (unfinished.positionMs / 60_000L).coerceAtLeast(1L)
                return NluOutcome("Wznawiam ${pod.name} od $resumeMin minuty: ${unfinished.episodeTitle.take(60)}.")
            }
        }

        // 2. Pobieramy odcinki z RSS (dla szukania po numerze/tytule bierzemy do 450 odcinków!)
        val fetchLimit = if (explicitEpNumber != null || cleanSelector.isNotBlank()) 450 else 50
        val eps = RadioCommander.fetchPodcastEpisodesList(pod, maxCount = fetchLimit)
        if (eps.isEmpty()) {
            return NluOutcome("Nie udało się pobrać listy odcinków podcastu ${pod.name}.")
        }

        // 3. Wyszukiwanie po NUMERZE odcinka (obsługuje #45, Odc. 45, 045, 45. Tytuł oraz numerację chronologiczną)
        if (explicitEpNumber != null) {
            val matchedByNum = findEpisodeByNumber(eps, explicitEpNumber)
            if (matchedByNum != null) {
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastEpisode(pod, matchedByNum, autoResume = true, speakConfirm = false)
                }
                recordPlayHabit(app, isPodcast = true, name = pod.name)
                return NluOutcome("Włączam ${pod.name}, odcinek $explicitEpNumber: ${matchedByNum.title.take(65)}.")
            } else {
                return NluOutcome("W kanale ${pod.name} nie znalazłam odcinka numer $explicitEpNumber.")
            }
        }

        // 4. Wyszukiwanie po TYTULE / GOŚCIU / TEMACIE odcinka
        if (cleanSelector.length >= 2) {
            val matchedByTitle = findEpisodeByTitleOrTopic(eps, cleanSelector)
            if (matchedByTitle != null) {
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastEpisode(pod, matchedByTitle, autoResume = true, speakConfirm = false)
                }
                recordPlayHabit(app, isPodcast = true, name = pod.name)
                return NluOutcome("Włączam ${pod.name}: ${matchedByTitle.title.take(70)}.")
            } else {
                return NluOutcome("Nie znalazłam w kanale ${pod.name} odcinka pasującego do frazy $cleanSelector.")
            }
        }

        // 5. Domyślnie najnowszy odcinek
        val latest = eps.first()
        withContext(Dispatchers.Main) {
            RadioCommander.playPodcastEpisode(pod, latest, autoResume = !forceLatest, speakConfirm = false)
        }
        recordPlayHabit(app, isPodcast = true, name = pod.name)
        return NluOutcome("Włączam najnowszy odcinek ${pod.name}: ${latest.title.take(65)}.")
    }

    private fun extractEpisodeNumberFromSelector(selector: String): Int? {
        if (selector.isBlank()) return null
        Regex("(?:odcinek|odc|nr|numer|epizod|czesc)\\s*(\\d{1,4})\\b").find(selector)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        Regex("^(\\d{1,4})$").find(selector.trim())
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        Regex("^(\\d{1,4})\\s+odcinek$").find(selector.trim())
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return null
    }

    private fun findEpisodeByNumber(eps: List<EpisodeItem>, num: Int): EpisodeItem? {
        if (num <= 0 || eps.isEmpty()) return null

        // Priorytet 1: wyraźny znacznik numeru odcinka (#123, odc. 123, ep 123, początek tytułu "123.")
        val strictTagRegex = Regex("(?i)(?:#|odc\\.?\\s*|odcinek\\s*|ep\\.?\\s*|^\\s*)0*${num}(?!\\d)")
        eps.firstOrNull { strictTagRegex.containsMatchIn(it.title) }?.let { return it }

        // Priorytet 2: samodzielna liczba w tytule (niebędąca rokiem 1990..2035, chyba że num sam jest w tym zakresie)
        val boundaryRegex = Regex("(?<!\\d)0*${num}(?!\\d)")
        eps.firstOrNull { ep ->
            boundaryRegex.containsMatchIn(ep.title) &&
                !(num in 1990..2035 && ep.title.contains("$num r"))
        }?.let { return it }

        // Priorytet 3: jeśli kanał nie numeruje tytułów, liczymy chronologicznie od najstarszego (1 = pierwszy wydany odcinek)
        if (num <= eps.size) {
            return eps.getOrNull(eps.size - num)
        }
        return null
    }

    private fun findEpisodeByTitleOrTopic(eps: List<EpisodeItem>, rawSelector: String): EpisodeItem? {
        val stopWords = setOf("odcinek", "podcast", "rozmowa", "wywiad", "temat", "historia", "sprawa", "czesc", "oraz", "albo", "tego", "jaki", "jakis")
        val queryNorm = normalizePl(rawSelector)
        val queryTokens = queryNorm.split(" ").filter { it.length >= 3 && it !in stopWords }
        if (queryTokens.isEmpty()) return null
        val queryStems = queryTokens.map { stemPl(it) }

        var bestEp: EpisodeItem? = null
        var bestScore = 0f

        for (ep in eps) {
            val titleNorm = normalizePl(ep.title)
            val descNorm = normalizePl(ep.description.take(500))
            val titleWords = titleNorm.split(" ").filter { it.length >= 3 }
            val titleStems = titleWords.map { stemPl(it) }

            var score = 0f
            if (titleNorm.contains(queryNorm)) score += 12f

            var matchedTokensInTitle = 0
            for (i in queryTokens.indices) {
                val qt = queryTokens.get(i)
                val qs = queryStems.get(i)
                val exactWord = titleWords.any { it == qt || it.contains(qt) }
                val stemMatch = qs.length >= 4 && titleStems.any { ts -> ts == qs || (ts.length >= 4 && (ts.startsWith(qs) || qs.startsWith(ts))) }
                val fuzzyMatch = qt.length >= 5 && titleWords.any { tw -> levenshteinSimilarity(qt, tw) >= 0.80f }

                when {
                    exactWord -> { score += 5.0f; matchedTokensInTitle++ }
                    stemMatch -> { score += 4.2f; matchedTokensInTitle++ }
                    fuzzyMatch -> { score += 3.4f; matchedTokensInTitle++ }
                    qs.length >= 4 && descNorm.contains(qs) -> { score += 1.6f }
                }
            }

            if (matchedTokensInTitle == queryTokens.size && queryTokens.isNotEmpty()) {
                score += 4.0f
            }

            if (score > bestScore) {
                bestScore = score
                bestEp = ep
            }
        }

        return if (bestScore >= 3.4f) bestEp else null
    }

    // =========================================================================
    // 8. ROZDZIELACZ „KANAŁ PODCASTU” + „SELEKTOR ODCINKA” ORAZ ZAKRESY DAT
    // =========================================================================

    private fun splitPodcastChannelAndEpisodeSelector(
        app: Context,
        fullQuery: String,
        allowOnlinePrefixLookup: Boolean
    ): Pair<PodcastPreset, String>? {
        val clean = fullQuery.trim()
        if (clean.isBlank()) return null

        val knownPods = OnlineCatalogRepository.getAllKnownPodcastsMerged(app)
        val words = clean.split(" ").filter { it.isNotBlank() }

        // 1. Próbujemy dopasować znane podcasty od najdłuższego prefiksu (np. „przemek gorczyk” + „615” lub „rozmowa o...”)
        val maxPref = min(5, words.size)
        for (len in maxPref downTo 1) {
            val candidateChannel = words.subList(0, len).joinToString(" ")
            if (candidateChannel.length < 3) continue
            val matchedKnown = matchKnownPodcastExactOrFuzzy(knownPods, candidateChannel)
            if (matchedKnown != null) {
                val remainder = if (len < words.size) words.subList(len, words.size).joinToString(" ") else ""
                return matchedKnown to remainder.trim()
            }
        }

        if (!allowOnlinePrefixLookup) return null

        // 2. Jeśli kanału nie ma jeszcze w pamięci lokalnej (np. „Cyprian Majcher odcinek 12” lub „Cyprian Majcher o gospodarce”):
        // najpierw obcinamy oczywisty ogon selektora („odcinek ...”, „nr ...”, końcową liczbę)
        val explicitSplit = Regex("^(.+?)\\s+((?:odcinek|odc|nr|numer|epizod)\\s+.+|\\d{1,4})$").find(clean)
        if (explicitSplit != null) {
            val chPart = explicitSplit.groupValues.get(1).trim()
            val epPart = explicitSplit.groupValues.get(2).trim()
            findBestPodcastChannel(app, chPart, allowOnlineLookup = true)?.let { return it to epPart }
        }

        // Próbujemy pełnej frazy w iTunes, a jeśli ma >= 3 słowa i brak trafienia, próbujemy pierwszych 2 słów (np. Imię + Nazwisko autora!)
        findBestPodcastChannel(app, clean, allowOnlineLookup = true)?.let { pod ->
            val podWords = normalizePl(pod.name).split(" ").filter { it.isNotBlank() }
            val extraWords = words.filter { w ->
                val ws = stemPl(w)
                podWords.none { pw -> stemPl(pw) == ws || levenshteinSimilarity(pw, w) >= 0.80f }
            }
            return pod to extraWords.joinToString(" ").trim()
        }

        if (words.size >= 3) {
            val firstTwo = words.subList(0, 2).joinToString(" ")
            findBestPodcastChannel(app, firstTwo, allowOnlineLookup = true)?.let { pod ->
                val rem = words.subList(2, words.size).joinToString(" ")
                return pod to rem.trim()
            }
        }

        return null
    }

    private fun findBestPodcastChannel(app: Context, queryNorm: String, allowOnlineLookup: Boolean): PodcastPreset? {
        val q = normalizePl(queryNorm)
        if (q.length < 2) return null
        val known = OnlineCatalogRepository.getAllKnownPodcastsMerged(app)
        matchKnownPodcastExactOrFuzzy(known, q)?.let { return it }

        if (!allowOnlineLookup) return null
        val onlineStrict = OnlineCatalogRepository.searchItunesPodcastsOnline(q, limit = 8, strictPolishOnly = true)
        matchKnownPodcastExactOrFuzzy(onlineStrict, q)?.let { return it }
        if (onlineStrict.isNotEmpty()) return onlineStrict.first()

        val onlineBroad = OnlineCatalogRepository.searchItunesPodcastsOnline(q, limit = 6, strictPolishOnly = false)
        return matchKnownPodcastExactOrFuzzy(onlineBroad, q) ?: onlineBroad.firstOrNull()
    }

    private fun matchKnownPodcastExactOrFuzzy(list: List<PodcastPreset>, candidateNorm: String): PodcastPreset? {
        if (candidateNorm.length < 3) return null
        val candStem = candidateNorm.split(" ").filter { it.length >= 3 }.map { stemPl(it) }

        list.firstOrNull { normalizePl(it.name) == candidateNorm }?.let { return it }
        list.firstOrNull { p -> p.keywords.any { k -> k == candidateNorm } }?.let { return it }

        var best: PodcastPreset? = null
        var bestScore = 0f
        for (p in list) {
            val pn = normalizePl(p.name)
            val pWords = pn.split(" ").filter { it.length >= 3 }
            var score = 0f
            if (pn == candidateNorm) score = 10f
            else if (candidateNorm.length >= 5 && (pn.contains(candidateNorm) || candidateNorm.contains(pn))) score = 7.5f
            else {
                val sim = levenshteinSimilarity(pn, candidateNorm)
                if (sim >= 0.80f) score = sim * 8f
                else if (candStem.isNotEmpty() && pWords.isNotEmpty()) {
                    val matched = candStem.count { cs ->
                        cs.length >= 4 && pWords.any { pw -> stemPl(pw) == cs || levenshteinSimilarity(pw, cs) >= 0.82f }
                    }
                    if (matched == candStem.size && (candStem.size >= 2 || candStem.first().length >= 6)) {
                        score = 6.5f
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score
                best = p
            }
        }
        return if (bestScore >= 6.2f) best else null
    }

    private fun findBestCatalogRadio(queryNorm: String): RadioPreset? {
        val q = normalizePl(queryNorm)
        if (q.length < 2) return null
        Catalog.radios.firstOrNull { r ->
            val rn = normalizePl(r.name)
            rn == q || rn.removePrefix("radio ").trim() == q || r.keywords.any { it == q }
        }?.let { return it }

        return Catalog.radios.firstOrNull { r ->
            val rn = normalizePl(r.name)
            (q.length >= 4 && rn.contains(q)) ||
                (q.length >= 4 && levenshteinSimilarity(rn.removePrefix("radio ").trim(), q) >= 0.80f)
        }
    }

    // =========================================================================
    // 9. WYSZUKIWANIE ODCINKÓW Z ZAKRESU DAT + DIALOG „KTÓRY WYBIERASZ?”
    // =========================================================================

    private suspend fun handlePodcastDateRangeSelection(
        app: Context,
        pod: PodcastPreset,
        startMs: Long,
        endMs: Long
    ): NluOutcome {
        val eps = RadioCommander.fetchPodcastEpisodesList(pod, maxCount = 300)
        if (eps.isEmpty()) {
            return NluOutcome("Nie udało się pobrać listy odcinków kanału ${pod.name}.")
        }

        val matching = eps.filter { ep ->
            val ts = parseRssPubDateMs(ep.pubDate)
            ts in startMs..endMs
        }

        if (matching.isEmpty()) {
            return NluOutcome("W kanale ${pod.name} nie znalazłam żadnych odcinków z podanego okresu.")
        }

        val topChoices = matching.take(6)
        pendingSelection = PendingEpisodeSelection(
            podcast = pod,
            episodes = topChoices,
            createdAtRealtimeMs = SystemClock.elapsedRealtime()
        )

        val descriptions = topChoices.mapIndexed { idx, ep ->
            val cleanTitle = ep.title.take(52).trim()
            "numer ${idx + 1}: $cleanTitle"
        }.joinToString("; ")

        val countWord = when (matching.size) {
            1 -> "1 odcinek"
            2, 3, 4 -> "${matching.size} odcinki"
            else -> "${matching.size} odcinków"
        }

        return NluOutcome(
            spokenReply = "Znalazłam $countWord ${pod.name}: $descriptions. Który wybierasz?",
            resumeBtPlayback = true,
            expectFollowUpAnswer = true
        )
    }

    private suspend fun tryResolvePendingEpisodeChoice(
        app: Context,
        pending: PendingEpisodeSelection,
        baseNorm: String,
        normWithDigits: String
    ): NluOutcome? {
        if (baseNorm in setOf("anuluj", "zaden", "nic", "zamknij", "rezygnuje", "nie")) {
            pendingSelection = null
            return NluOutcome("Anulowałam wybór odcinka.")
        }

        val listSize = pending.episodes.size
        val numInSpeech = Regex("\\b(\\d{1,4})\\b").find(normWithDigits)?.groupValues?.getOrNull(1)?.toIntOrNull()

        var chosenEp: EpisodeItem? = null
        if (numInSpeech != null) {
            if (numInSpeech in 1..listSize) {
                chosenEp = pending.episodes.get(numInSpeech - 1)
            } else {
                // Użytkownik mógł podać właściwy numer odcinka z tytułu (np. „615”)
                chosenEp = findEpisodeByNumber(pending.episodes, numInSpeech)
            }
        }

        if (chosenEp == null) {
            chosenEp = when {
                baseNorm.contains("pierwsz") || baseNorm.contains("jedynk") -> pending.episodes.getOrNull(0)
                baseNorm.contains("drugi") || baseNorm.contains("dwojk") -> pending.episodes.getOrNull(1)
                baseNorm.contains("trzeci") || baseNorm.contains("trojk") -> pending.episodes.getOrNull(2)
                baseNorm.contains("czwart") || baseNorm.contains("czwork") -> pending.episodes.getOrNull(3)
                baseNorm.contains("piat") || baseNorm.contains("piatk") -> pending.episodes.getOrNull(4)
                baseNorm.contains("szost") || baseNorm.contains("ostatni") -> pending.episodes.lastOrNull()
                else -> findEpisodeByTitleOrTopic(pending.episodes, baseNorm)
            }
        }

        if (chosenEp != null) {
            pendingSelection = null
            withContext(Dispatchers.Main) {
                RadioCommander.playPodcastEpisode(pending.podcast, chosenEp, autoResume = true, speakConfirm = false)
            }
            recordPlayHabit(app, isPodcast = true, name = pending.podcast.name)
            return NluOutcome("Włączam wybrany odcinek: ${chosenEp.title.take(65)}.")
        }

        return null
    }

    private fun extractDateRangeAndCleanQuery(queryWithDigits: String): Pair<String, Pair<Long, Long>>? {
        val monthMap = listOf(
            "stycz" to 0, "lut" to 1, "marc" to 2, "marz" to 2, "kwiet" to 3, "kwiec" to 3,
            "maj" to 4, "czerw" to 5, "lip" to 6, "sierp" to 7, "wrzes" to 8,
            "pazdzier" to 9, "listopad" to 10, "grudz" to 11
        )
        fun resolveMonth(token: String): Int? = monthMap.firstOrNull { token.startsWith(it.first) }?.second

        val currentYear = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).get(Calendar.YEAR)

        // Wzorzec 1: „... (z okresu)? (od)? D1 (M1)? do D2 M2 (RRRR)? (roku)?”
        val rangeRegex = Regex("^(.*?)\\s+(?:z okresu\\s+)?(?:od\\s+)?(\\d{1,2})(?:\\s+([a-z]{3,12}))?\\s+do\\s+(\\d{1,2})\\s+([a-z]{3,12})(?:\\s+(\\d{4}))?(?:\\s+roku)?$")
        rangeRegex.find(queryWithDigits)?.let { m ->
            val channelPart = m.groupValues.get(1).trim()
            val d1 = m.groupValues.get(2).toIntOrNull() ?: 1
            val m1Str = m.groupValues.get(3)
            val d2 = m.groupValues.get(4).toIntOrNull() ?: 28
            val m2Str = m.groupValues.get(5)
            val year = m.groupValues.get(6).toIntOrNull() ?: currentYear

            val month2 = resolveMonth(m2Str) ?: return null
            val month1 = if (m1Str.isNotBlank()) resolveMonth(m1Str) ?: month2 else month2

            val startCal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).apply {
                set(year, month1, d1.coerceIn(1, 31), 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val endCal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).apply {
                set(year, month2, d2.coerceIn(1, 31), 23, 59, 59)
                set(Calendar.MILLISECOND, 999)
            }
            if (channelPart.isNotBlank()) {
                return channelPart to (startCal.timeInMillis to endCal.timeInMillis)
            }
        }

        // Wzorzec 2: cały miesiąc, np. „... z maja 2026 (roku)?”
        val singleMonthRegex = Regex("^(.*?)\\s+z\\s+([a-z]{3,12})(?:\\s+(\\d{4}))?(?:\\s+roku)?$")
        singleMonthRegex.find(queryWithDigits)?.let { m ->
            val channelPart = m.groupValues.get(1).trim()
            val monthIdx = resolveMonth(m.groupValues.get(2)) ?: return null
            val year = m.groupValues.get(3).toIntOrNull() ?: currentYear
            val startCal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).apply {
                set(year, monthIdx, 1, 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val maxDay = startCal.getActualMaximum(Calendar.DAY_OF_MONTH)
            val endCal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).apply {
                set(year, monthIdx, maxDay, 23, 59, 59)
                set(Calendar.MILLISECOND, 999)
            }
            if (channelPart.isNotBlank()) {
                return channelPart to (startCal.timeInMillis to endCal.timeInMillis)
            }
        }

        return null
    }

    private fun parseRssPubDateMs(raw: String): Long {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return 0L
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, d MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm Z",
            "dd MMM yyyy HH:mm:ss Z",
            "dd MMM yyyy HH:mm",
            "EEE, dd MMM yyyy",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd"
        )
        for (p in patterns) {
            runCatching {
                val sdf = SimpleDateFormat(p, Locale.US)
                sdf.parse(trimmed)?.time
            }.getOrNull()?.let { return it }
        }
        return 0L
    }

    // =========================================================================
    // 10. NARZĘDZIA JĘZYKA POLSKIEGO: LICZEBNIKI, RDZENIOWANIE, LEVENSHTEIN
    // =========================================================================

    private fun replaceSpokenNumbersWithDigits(normText: String): String {
        val units = mapOf(
            "zero" to 0, "jeden" to 1, "jedna" to 1, "jedno" to 1, "pierwszy" to 1, "pierwszego" to 1, "pierwszej" to 1,
            "dwa" to 2, "dwie" to 2, "drugi" to 2, "drugiego" to 2, "drugiej" to 2,
            "trzy" to 3, "trzeci" to 3, "trzeciego" to 3, "trzeciej" to 3,
            "cztery" to 4, "czwarty" to 4, "czwartego" to 4, "czwartej" to 4,
            "piec" to 5, "piaty" to 5, "piatego" to 5, "piatej" to 5,
            "szesc" to 6, "szosty" to 6, "szostego" to 6, "szostej" to 6,
            "siedem" to 7, "siodmy" to 7, "siodmego" to 7,
            "osiem" to 8, "osmy" to 8, "osmego" to 8,
            "dziewiec" to 9, "dziewiaty" to 9, "dziewiatego" to 9
        )
        val teens = mapOf(
            "dziesiec" to 10, "dziesiaty" to 10, "dziesiatego" to 10,
            "jedenascie" to 11, "jedenasty" to 11, "jedenastego" to 11,
            "dwanascie" to 12, "dwunasty" to 12, "dwunastego" to 12,
            "trzynascie" to 13, "trzynasty" to 13,
            "czternascie" to 14, "czternasty" to 14,
            "pietnascie" to 15, "pietnasty" to 15, "pietnastego" to 15, "pietnastej" to 15,
            "szesnascie" to 16, "szesnasty" to 16,
            "siedemnascie" to 17, "siedemnasty" to 17,
            "osiemnascie" to 18, "osiemnasty" to 18,
            "dziewietnascie" to 19, "dziewietnasty" to 19
        )
        val tens = mapOf(
            "dwadziescia" to 20, "dwudziesty" to 20, "dwudziestego" to 20, "dwudziestej" to 20,
            "trzydziesci" to 30, "trzydziesty" to 30, "trzydziestego" to 30,
            "czterdziesci" to 40, "czterdziesty" to 40,
            "piecdziesiat" to 50, "piecdziesiaty" to 50,
            "szescdziesiat" to 60, "siedemdziesiat" to 70, "osiemdziesiat" to 80, "dziewiecdziesiat" to 90
        )
        val hundreds = mapOf(
            "sto" to 100, "setny" to 100,
            "dwiescie" to 200, "trzysta" to 300, "czterysta" to 400,
            "piecset" to 500, "szescset" to 600, "siedemset" to 700, "osiemset" to 800, "dziewiecset" to 900
        )

        val tokens = normText.split(" ").filter { it.isNotBlank() }
        val out = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val w = tokens.get(i)
            val hVal = hundreds.get(w)
            val tVal = tens.get(w)
            val teenVal = teens.get(w)
            val uVal = units.get(w)

            if (hVal != null) {
                var sum = hVal
                var consumed = 1
                val next1 = tokens.getOrNull(i + 1)
                if (next1 != null) {
                    val nt = tens.get(next1)
                    val nteen = teens.get(next1)
                    val nu = units.get(next1)
                    if (nt != null) {
                        sum += nt
                        consumed++
                        val next2 = tokens.getOrNull(i + 2)?.let { units.get(it) }
                        if (next2 != null) { sum += next2; consumed++ }
                    } else if (nteen != null) {
                        sum += nteen; consumed++
                    } else if (nu != null) {
                        sum += nu; consumed++
                    }
                }
                out.add(sum.toString())
                i += consumed
            } else if (tVal != null) {
                var sum = tVal
                var consumed = 1
                val nextU = tokens.getOrNull(i + 1)?.let { units.get(it) }
                if (nextU != null) { sum += nextU; consumed++ }
                out.add(sum.toString())
                i += consumed
            } else if (teenVal != null) {
                out.add(teenVal.toString())
                i++
            } else if (uVal != null) {
                out.add(uVal.toString())
                i++
            } else {
                out.add(w)
                i++
            }
        }
        return out.joinToString(" ")
    }

    private fun stemPl(word: String): String {
        if (word.length <= 4) return word
        val suffixes = listOf(
            "owaniem", "owaniu", "owania", "owac", "iejszy", "iejsza",
            "ami", "ach", "owi", "iem", "ego", "iej", "ych", "ymi", "owa", "owe", "owy",
            "em", "ie", "om", "ow", "ia", "iu", "ka", "ki", "ke", "ce", "ze",
            "a", "e", "i", "o", "u", "y"
        )
        for (suf in suffixes) {
            if (word.length - suf.length >= 4 && word.endsWith(suf)) {
                return word.removeSuffix(suf)
            }
        }
        return word
    }

    private fun levenshteinSimilarity(a: String, b: String): Float {
        if (a == b) return 1.0f
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1.0f
        if (abs(a.length - b.length) > 4) return 0f

        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)

        for (i in 1..a.length) {
            curr.set(0, i)
            val ca = a.get(i - 1)
            for (j in 1..b.length) {
                val cost = if (ca == b.get(j - 1)) 0 else 1
                val del = prev.get(j) + 1
                val ins = curr.get(j - 1) + 1
                val sub = prev.get(j - 1) + cost
                curr.set(j, minOf(del, ins, sub))
            }
            for (j in 0..b.length) {
                prev.set(j, curr.get(j))
            }
        }
        val dist = prev.get(b.length)
        return (1.0f - (dist.toFloat() / maxLen.toFloat())).coerceIn(0f, 1f)
    }
}
