package pl.majsterradio

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

/**
 * Rezultat analizy i wykonania intencji głosowej lub tekstowej przez JoiNluRouter (JOI 4.5 Mikro AI).
 */
data class JoiRouterOutcome(
    val spokenReply: String,
    val executedActionSummary: String = spokenReply,
    val expectFollowUpAnswer: Boolean = false,
    val startedNewMedia: Boolean = false,
    val explicitStopOrPause: Boolean = false,
    val matchedIntent: JoiIntentKey = JoiIntentKey.UNKNOWN,
    val nluDiagnosticJson: String = "",
    val stateSnapshotBeforeJson: String = ""
)

/**
 * Centralny router hybrydowy JOI 4.5 Mikro AI (100% offline, bez kluczy API):
 * 0) Gwarancja wątku Main dla wywołań ExoPlayera (chroni przed crashem z wątków IO),
 * 1) Warstwa 0: Strażnik Negacji i Kontrastu („nie ściszaj”, „nie radio tylko podcast...”),
 * 2) Warstwa 1: Korekcja błędów BT STT + deterministyczne szybkie reguły JOI 4.0,
 * 3) Warstwa 2: Sieć neuronowa ONNX 384D (`JoiSemanticEngine` — `multilingual-e5-small`),
 * 4) Warstwa 3: Żelazny podział Polskie Stacje Radiowe vs Polskie Podcasty.
 */
object JoiNluRouter {

    private const val PREF_BRAIN = "k2049_joi_brain_v1"
    private const val KEY_ALIASES = "aliases_json"
    private const val MAX_BRAIN_BYTES = 512 * 1024

    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var sleepTimerJob: Job? = null
    @Volatile private var stopAtEndOfCurrentEpisode: Boolean = false
    @Volatile private var lastDiscussedPodcast: PodcastPreset? = null

    private val strictRadioPrefixes = listOf(
        "stacje radiowa ", "stacja radiowa ", "stacji radiowej ",
        "stacje muzyczna ", "stacja muzyczna ", "rozglosnie radiowa ",
        "rozglosnie ", "audycje radiowa ", "kanal radiowy ",
        "polskie radio ", "stacje ", "radia ", "radiowa ", "radio "
    )

    private val strictPodcastMarkers = listOf(
        "podcast", "podkast", "podcastu", "podkastu", "podcasty", "podkasty"
    )

    // Frazy konwersacyjne, których nigdy nie wolno wrzucać jako tytułu podcastu/radia do wyszukiwarki
    private val conversationalNonMediaPrefixes = listOf(
        "jest za ", "za glosno", "za cicho", "nie ", "nic nie ",
        "uszy ", "ledwo ", "troche za ", "zbyt ", "mam ochote",
        "nudzi ", "denerwuje ", "przeszkadza "
    )

    fun init(context: Context) {
        trimBrainIfNeeded(context)
    }

    fun clearDialogContext() {
        JoiContextSearchEngine.clearDialog()
    }

    fun shouldStopAtEndOfEpisode(): Boolean = stopAtEndOfCurrentEpisode

    fun consumeEndOfEpisodeSleepFlag(): Boolean {
        val wasSet = stopAtEndOfCurrentEpisode
        stopAtEndOfCurrentEpisode = false
        return wasSet
    }

    private fun isPodcastContentActiveInPlayer(): Boolean =
        RadioCommander.isPodcastMode ||
            RadioCommander.currentPodcastPreset != null ||
            RadioCommander.currentEpisodeItem != null

    /**
     * Naprawia przekręcenia Google STT ze słuchawek BT (np. „czewin”, „podczas”, ucięte „o 5 minut”, „618”, „pisz”).
     */
    private fun normalizeBtGlitchesJoi4(rawInput: String, podcastActiveNow: Boolean): String {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) return ""
        val folded = JoiPolishGrammarCatalog.foldPl(trimmed)

        if (folded in setOf("pisz", "spisz", "cisz", "scis")) return "ścisz"
        if (folded == "przedni odcinek" || folded == "badz poprzedni odcinek") return "poprzedni odcinek"
        if (folded == "stepny odcinek") return "następny odcinek"

        if (podcastActiveNow) {
            if (Regex("^o\\s+\\d+\\s*(?:min|sek|godz).*").matches(folded)) {
                return "przewiń $trimmed"
            }
            if (Regex("^do\\s+\\d+[:.]?\\d*\\s*(?:min|sek|godz).*").matches(folded)) {
                return "przewiń $trimmed"
            }
            val bareNum = folded.toIntOrNull()
            if (bareNum != null && bareNum in 1..2500 && bareNum != 357 && bareNum != 24) {
                return "włącz odcinek $bareNum"
            }
        }

        var fixed = " $trimmed "
        val replacements = listOf(
            Regex("(?i)\\b(czewin|czewim|czewiń|trzewiń|trzewin|przepij|przewij)\\b") to "przewiń",
            Regex("(?i)\\b(kopnij)\\s+o\\b") to "cofnij o",
            Regex("(?i)^\\s*podczas\\s+") to "podcast ",
            Regex("(?i)^\\s*łącz\\s+") to "włącz ",
            Regex("(?i)\\bradio\\s+z\\s+na\\s+święta\\b") to "Radio ZET na Święta",
            Regex("(?i)\\bradio\\s+z\\b") to "Radio ZET"
        )
        for ((pattern, target) in replacements) {
            fixed = pattern.replace(fixed, " $target ")
        }
        return fixed.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Główny punkt wejścia — zawsze przełącza wykonanie sterowania ExoPlayerem na wątek Main,
     * a ciężkie operacje (ONNX / sieć) deleguje wewnętrznie na Dispatchers.IO.
     */
    suspend fun routeMultiCandidateAndExecute(
        ctx: Context,
        sttCandidates: List<String>,
        allowLearnedLookup: Boolean = true
    ): JoiRouterOutcome = withContext(Dispatchers.Main.immediate) {
        val appCtx = ctx.applicationContext
        val startNs = System.nanoTime()
        val stateBefore = runCatching {
            JoiContextSearchEngine.buildJoi4StateSnapshotJson(appCtx)
        }.getOrDefault("{}")
        val podcastActive = isPodcastContentActiveInPlayer()

        val cleanedList = sttCandidates
            .map { stripWakeWords(it) }
            .map { normalizeBtGlitchesJoi4(it, podcastActive) }
            .filter { it.isNotBlank() }
            .distinct()

        if (cleanedList.isEmpty()) {
            return@withContext JoiRouterOutcome(
                spokenReply = "",
                matchedIntent = JoiIntentKey.UNKNOWN,
                stateSnapshotBeforeJson = stateBefore
            )
        }

        // 0. Aktywna lista wyboru dialogowego
        if (JoiContextSearchEngine.hasActiveDialog()) {
            for ((idx, cand) in cleanedList.withIndex()) {
                handleActiveDialogTurn(appCtx, cand, idx, startNs, stateBefore)?.let {
                    return@withContext it
                }
            }
        }

        // 1. WARSTWA 0: Strażnik Negacji i Kontrastu („nie ściszaj”, „nie radio tylko podcast X”)
        //    Działa ZANIM którakolwiek reguła dotknie głośności lub odtwarzacza!
        for ((idx, cand) in cleanedList.withIndex()) {
            when (val guard = JoiSemanticEngine.evaluateNegationOrContrast(cand)) {
                is JoiSemanticEngine.NegationGuardResult.BlockedCancel -> {
                    return@withContext buildOutcome(
                        reply = guard.spokenReply,
                        action = guard.reason,
                        intent = JoiIntentKey.DIALOG_CANCEL,
                        slots = mapOf("negatedInput" to cand, "sttRank" to idx),
                        startNs = startNs,
                        stateBefore = stateBefore,
                        confidence = 0.99f
                    )
                }
                is JoiSemanticEngine.NegationGuardResult.RewrittenPositiveClause -> {
                    val rewrittenHit = executeSinglePhrase(
                        ctx = appCtx,
                        rawPhrase = guard.extractedCommand,
                        candidateRank = idx,
                        startNs = startNs,
                        stateBefore = stateBefore,
                        allowMediaFallback = true
                    )
                    if (rewrittenHit != null) {
                        return@withContext rewrittenHit.copy(
                            executedActionSummary = "${guard.note}: ${rewrittenHit.executedActionSummary}"
                        )
                    }
                }
                JoiSemanticEngine.NegationGuardResult.PassThrough -> Unit
            }
        }

        // 2. Wyuczone reguły korekt z Trybu Nauki
        if (allowLearnedLookup) {
            for ((idx, cand) in cleanedList.withIndex()) {
                val rule = JoiLearningStore.findMatchingRule(appCtx, cand)
                if (rule != null) {
                    val delegated = executeSinglePhrase(
                        ctx = appCtx,
                        rawPhrase = rule.targetCommandRaw,
                        candidateRank = idx,
                        startNs = startNs,
                        stateBefore = stateBefore,
                        allowMediaFallback = true
                    )
                    if (delegated != null) {
                        return@withContext delegated.copy(
                            executedActionSummary = "Reguła nauki („$cand” ➔ „${rule.targetCommandRaw}”): ${delegated.executedActionSummary}"
                        )
                    }
                }
            }
        }

        // 3. Szybkie, deterministyczne reguły JOI 4.0 (bez rozmytego zgadywania mediów)
        for ((idx, cand) in cleanedList.withIndex()) {
            val strictHit = executeSinglePhrase(
                ctx = appCtx,
                rawPhrase = cand,
                candidateRank = idx,
                startNs = startNs,
                stateBefore = stateBefore,
                allowMediaFallback = false
            )
            if (strictHit != null) return@withContext strictHit
        }

        // 4. WARSTWA MIKRO AI (ONNX 384D — `multilingual-e5-small` Offline)
        if (JoiSemanticModelManager.isSemanticAiEnabled(appCtx)) {
            var borderlineClarification: JoiRouterOutcome? = null

            for ((idx, cand) in cleanedList.take(3).withIndex()) {
                val classification = runCatching {
                    JoiSemanticEngine.classifyUtterance(appCtx, cand)
                }.getOrDefault(JoiSemanticEngine.SemanticClassification.EngineUnavailable)

                when (classification) {
                    is JoiSemanticEngine.SemanticClassification.ConfidentHit -> {
                        val executed = executeSinglePhrase(
                            ctx = appCtx,
                            rawPhrase = classification.canonicalCommand,
                            candidateRank = idx,
                            startNs = startNs,
                            stateBefore = stateBefore,
                            allowMediaFallback = false
                        )
                        if (executed != null) {
                            val simStr = String.format(Locale.US, "%.3f", classification.similarity)
                            val marginStr = String.format(Locale.US, "%.3f", classification.margin)
                            val diag = JoiContextSearchEngine.buildJoi4ToolDiagnosticJson(
                                intent = executed.matchedIntent,
                                slots = mapOf(
                                    "engine" to "ONNX_E5_384D",
                                    "canonical" to classification.canonicalCommand,
                                    "anchor" to classification.matchedExampleText,
                                    "sim" to simStr,
                                    "margin" to marginStr,
                                    "learnedVec" to classification.fromUserLearnedMemory,
                                    "onnxMs" to classification.latencyMs
                                ),
                                confidence = classification.similarity,
                                latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                            )
                            return@withContext executed.copy(
                                executedActionSummary = "Mikro AI ($simStr ➔ „${classification.canonicalCommand}”): ${executed.executedActionSummary}",
                                nluDiagnosticJson = diag
                            )
                        }
                    }
                    is JoiSemanticEngine.SemanticClassification.AmbiguousNearTie -> {
                        if (borderlineClarification == null) {
                            val simStr = String.format(Locale.US, "%.3f", classification.similarity)
                            val marginStr = String.format(Locale.US, "%.3f", classification.margin)
                            borderlineClarification = buildOutcome(
                                reply = classification.spokenClarification,
                                action = "Bramka pewności Mikro AI: remis ${classification.topIntent.name} vs ${classification.runnerUpIntent?.name ?: "BRAK"} (sim=$simStr, margin=$marginStr)",
                                intent = JoiIntentKey.UNKNOWN,
                                slots = mapOf(
                                    "engine" to "ONNX_E5_384D_AMBIGUOUS",
                                    "top1" to classification.topIntent.name,
                                    "top2" to (classification.runnerUpIntent?.name ?: "NONE"),
                                    "sim" to simStr,
                                    "margin" to marginStr
                                ),
                                startNs = startNs,
                                stateBefore = stateBefore,
                                expectFollowUp = true,
                                confidence = classification.similarity
                            )
                        }
                    }
                    JoiSemanticEngine.SemanticClassification.BelowThreshold,
                    JoiSemanticEngine.SemanticClassification.EngineUnavailable -> Unit
                }
            }

            // Jeśli wypowiedź wygląda na potoczną prośbę sterującą (a nie nazwę stacji/podcastu), zwracamy prośbę o doprecyzowanie
            val primaryFolded = JoiPolishGrammarCatalog.foldPl(cleanedList.first())
            if (borderlineClarification != null && !hasLeadingPlayVerb(primaryFolded)) {
                return@withContext borderlineClarification
            }
        }

        // 5. Rozmyte wyszukiwanie nazwy polskiej stacji / podcastu (z ochroną przed zdaniami potocznymi)
        val primary = cleanedList.first()
        val primaryCleanFolded = JoiPolishGrammarCatalog.stripLeadingFillers(JoiPolishGrammarCatalog.foldPl(primary))
        val looksConversational = conversationalNonMediaPrefixes.any {
            primaryCleanFolded == it.trim() || primaryCleanFolded.startsWith(it)
        }

        if (!looksConversational) {
            executeSinglePhrase(
                ctx = appCtx,
                rawPhrase = primary,
                candidateRank = 0,
                startNs = startNs,
                stateBefore = stateBefore,
                allowMediaFallback = true
            )?.let { return@withContext it }
        }

        buildUnknownOutcome(primary, startNs, stateBefore)
    }

    suspend fun parseAndExecute(
        ctx: Context,
        rawInput: String,
        allowLearnedLookup: Boolean = true
    ): JoiRouterOutcome = routeMultiCandidateAndExecute(ctx, listOf(rawInput), allowLearnedLookup)

    private suspend fun handleActiveDialogTurn(
        ctx: Context,
        rawCandidate: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome? {
        val f = JoiPolishGrammarCatalog.stripLeadingFillers(JoiPolishGrammarCatalog.foldPl(rawCandidate))
        if (f.isBlank()) return null

        if (matchesDirectPhrase(f, JoiIntentKey.DIALOG_CANCEL)) {
            JoiContextSearchEngine.clearDialog()
            return buildOutcome(
                reply = "Dobrze, zostajemy przy obecnym odtwarzaniu.",
                action = "Anulowano wybór z listy dialogowej",
                intent = JoiIntentKey.DIALOG_CANCEL,
                slots = mapOf("sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore
            )
        }

        if (matchesDirectPhrase(f, JoiIntentKey.DIALOG_MORE_RESULTS)) {
            val nextPage = JoiContextSearchEngine.nextDialogPage() ?: return null
            if (nextPage.pageItems.isEmpty()) {
                JoiContextSearchEngine.clearDialog()
                return buildOutcome(
                    reply = "Nie mam już więcej propozycji na tej liście.",
                    action = "Koniec listy propozycji",
                    intent = JoiIntentKey.DIALOG_MORE_RESULTS,
                    slots = mapOf("remaining" to 0),
                    startNs = startNs,
                    stateBefore = stateBefore
                )
            }
            val reply = formatPaginatedPrompt(nextPage, isNextPage = true)
            return buildOutcome(
                reply = reply,
                action = "Kolejna strona wyników (${nextPage.pageItems.size}, zostało ${nextPage.remainingAfterPage})",
                intent = JoiIntentKey.DIALOG_MORE_RESULTS,
                slots = mapOf("shown" to nextPage.pageItems.size, "remaining" to nextPage.remainingAfterPage),
                startNs = startNs,
                stateBefore = stateBefore,
                expectFollowUp = true
            )
        }

        val picked = JoiContextSearchEngine.selectFromActiveDialog(rawCandidate) ?: return null
        return executePickedCandidate(ctx, picked, rank, startNs, stateBefore)
    }

    private fun executePickedCandidate(
        ctx: Context,
        picked: JoiSearchCandidate,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome = when (picked) {
        is JoiSearchCandidate.PodcastEpisodeHit -> {
            lastDiscussedPodcast = picked.podcast
            RadioCommander.playPodcastEpisode(picked.podcast, picked.episode, autoResume = true, speakConfirm = false)
            buildOutcome(
                reply = "Już włączam ${picked.podcast.name}: ${picked.episode.title}.",
                action = "Wybrano z dialogu: ${picked.shortLogLabel}",
                intent = JoiIntentKey.DIALOG_SELECT_INDEX,
                slots = mapOf("podcast" to picked.podcast.name, "episode" to picked.episode.title, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore,
                startedNewMedia = true
            )
        }
        is JoiSearchCandidate.RadioStationHit -> {
            RadioCommander.playOnlineRadioDirect(
                name = picked.name,
                subtitle = picked.subtitle,
                streamUrl = picked.streamUrl,
                artworkUrl = picked.artworkUrl,
                speakConfirm = false
            )
            buildOutcome(
                reply = "Przełączam na ${picked.name}.",
                action = "Wybrano stację z dialogu: ${picked.name}",
                intent = JoiIntentKey.DIALOG_SELECT_INDEX,
                slots = mapOf("station" to picked.name, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore,
                startedNewMedia = true
            )
        }
    }

    private suspend fun executeSinglePhrase(
        ctx: Context,
        rawPhrase: String,
        candidateRank: Int,
        startNs: Long,
        stateBefore: String,
        allowMediaFallback: Boolean
    ): JoiRouterOutcome? {
        val aliasedRaw = applySavedAliases(ctx, rawPhrase)
        val foldedFull = JoiPolishGrammarCatalog.foldPl(aliasedRaw)
        val f = JoiPolishGrammarCatalog.stripLeadingFillers(foldedFull)
        if (f.isBlank()) return null

        // Dodatkowa blokada zaprzeczeń wewnątrz pojedynczej frazy
        if (f.startsWith("nie ") && f != "nie wylaczaj" && !f.startsWith("nie wylaczaj radia")) {
            return null
        }

        if (f.startsWith("zapamietaj ") || f.startsWith("naucz sie ")) {
            return handleTeachAlias(ctx, f, startNs, stateBefore)
        }

        if (matchesDirectPhrase(f, JoiIntentKey.PAUSE_STOP)) {
            RadioCommander.pause(ctx)
            return buildOutcome(
                reply = "Zatrzymałam odtwarzanie.",
                action = "Pauza",
                intent = JoiIntentKey.PAUSE_STOP,
                slots = mapOf("sttRank" to candidateRank),
                startNs = startNs,
                stateBefore = stateBefore,
                explicitStopOrPause = true
            )
        }
        if (matchesDirectPhrase(f, JoiIntentKey.PLAY_RESUME)) {
            RadioCommander.resume(ctx)
            return buildOutcome(
                reply = "Wznawiam.",
                action = "Wznowienie odtwarzania",
                intent = JoiIntentKey.PLAY_RESUME,
                slots = mapOf("sttRank" to candidateRank),
                startNs = startNs,
                stateBefore = stateBefore,
                startedNewMedia = true
            )
        }

        handleVolumeIntents(f, candidateRank, startNs, stateBefore)?.let { return it }

        JoiTimeAndDateParser.parseSeekCommand(aliasedRaw)?.let { seekSpec ->
            return executeSeekSpec(seekSpec, candidateRank, startNs, stateBefore)
        }

        handleSpeedAndSleepIntents(ctx, f, aliasedRaw, candidateRank, startNs, stateBefore)?.let { return it }

        if (f.contains("czulosc") && (f.contains("tla") || f.contains("tlo") || f.contains("nasluch") || f.contains("mikrofon"))) {
            val lvl = JoiTimeAndDateParser.parseSpokenInt(f)?.coerceIn(1, 5)
            if (lvl != null) {
                val applied = RadioCommander.setGuardSensitivity(ctx, lvl)
                return buildOutcome(
                    reply = "Ustawiłam czułość nasłuchu w tle na poziom $applied z pięciu.",
                    action = "Czułość VoiceGuard: $applied/5",
                    intent = JoiIntentKey.SET_GUARD_SENSITIVITY,
                    slots = mapOf("level" to applied),
                    startNs = startNs,
                    stateBefore = stateBefore
                )
            }
        }

        handleRdsAndScheduleInfoIntents(f, candidateRank, startNs, stateBefore)?.let { return it }
        handleFindNowPlayingTrackIntent(ctx, f, candidateRank, startNs, stateBefore)?.let { return it }
        handleFavoritesIntents(ctx, f, candidateRank, startNs, stateBefore)?.let { return it }
        handleNextPrevContextual(ctx, f, candidateRank, startNs, stateBefore)?.let { return it }
        handleOfflineAndCompletionIntents(ctx, f, candidateRank, startNs, stateBefore)?.let { return it }
        handleContextualTopicSearchIntents(ctx, f, candidateRank, startNs, stateBefore)?.let { return it }
        handleRadioGenreOrRegionIntents(ctx, f, candidateRank, startNs, stateBefore)?.let { return it }

        return handlePlaySpecificMediaIntent(
            ctx = ctx,
            foldedClean = f,
            rawPhrase = aliasedRaw,
            candidateRank = candidateRank,
            startNs = startNs,
            stateBefore = stateBefore,
            allowFuzzyFallback = allowMediaFallback
        )
    }

    private fun handleVolumeIntents(
        f: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome? {
        if (f.startsWith("nie ") || f.contains(" nie scisz") || f.contains(" nie podgl") || f.contains(" nie zmniejsz") || f.contains(" nie zwieksz")) {
            return null
        }

        if (matchesDirectPhrase(f, JoiIntentKey.VOLUME_MUTE)) {
            RadioCommander.mutePlaybackAudio()
            return buildOutcome("Wyciszono.", "Wyciszenie 0%", JoiIntentKey.VOLUME_MUTE, emptyMap(), startNs, stateBefore)
        }
        if (matchesDirectPhrase(f, JoiIntentKey.VOLUME_UNMUTE)) {
            val pct = RadioCommander.unmutePlaybackAudio()
            return buildOutcome("Przywracam głośność na $pct procent.", "Odciszenie ($pct%)", JoiIntentKey.VOLUME_UNMUTE, mapOf("pct" to pct), startNs, stateBefore)
        }
        if (matchesDirectPhrase(f, JoiIntentKey.VOLUME_MAX)) {
            RadioCommander.adjustVolumePercent(100)
            return buildOutcome("Głośność na sto procent.", "Głośność 100%", JoiIntentKey.VOLUME_MAX, mapOf("pct" to 100), startNs, stateBefore)
        }
        if (matchesDirectPhrase(f, JoiIntentKey.VOLUME_HALF_DOWN)) {
            val newPct = RadioCommander.scaleVolumeByRelativePercent(50, decrease = true)
            return buildOutcome("Ściszyłam o połowę, teraz jest $newPct procent.", "Ściszenie o 50% -> $newPct%", JoiIntentKey.VOLUME_HALF_DOWN, mapOf("pct" to newPct), startNs, stateBefore)
        }
        if (matchesDirectPhrase(f, JoiIntentKey.VOLUME_QUARTER_DOWN)) {
            val newPct = RadioCommander.scaleVolumeByRelativePercent(25, decrease = true)
            return buildOutcome("Ściszyłam o jedną czwartą, do $newPct procent.", "Ściszenie o 25% -> $newPct%", JoiIntentKey.VOLUME_QUARTER_DOWN, mapOf("pct" to newPct), startNs, stateBefore)
        }

        val isDown = f.contains("scisz") || f.contains("ciszej") || f.contains("przyscisz") ||
            f.contains("przykrec") || f.contains("zmniejsz glos") ||
            f.contains("za glosno") || f.contains("zbyt glosno")
        val isUp = f.contains("podglos") || f.contains("glosniej") || f.contains("zglosnij") ||
            f.contains("podkrec") || f.contains("zwieksz glos") ||
            f.contains("za cicho") || f.contains("zbyt cicho")
        val hasVolWord = f.contains("glosnosc") || f.contains("poziom glosu")

        if (!isDown && !isUp && !hasVolWord) return null

        val pctNum = Regex("(\\d{1,3})\\s*(?:%|procent)?").find(f)?.groupValues?.get(1)?.toIntOrNull()
            ?: JoiTimeAndDateParser.parseSpokenInt(f)

        if (pctNum != null && (f.contains(" o ") || (isDown || isUp) && (f.contains("%") || f.contains("procent")))) {
            val applied = RadioCommander.scaleVolumeByRelativePercent(pctNum.coerceIn(5, 95), decrease = isDown)
            return buildOutcome(
                reply = "Głośność $applied procent.",
                action = "Zmiana względna głośności -> $applied%",
                intent = JoiIntentKey.VOLUME_DELTA_PERCENT,
                slots = mapOf("deltaPct" to pctNum, "down" to isDown, "resultPct" to applied, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore
            )
        }

        if (pctNum != null && (hasVolWord || f.contains(" na "))) {
            val target = pctNum.coerceIn(0, 100)
            RadioCommander.adjustVolumePercent(target)
            return buildOutcome(
                reply = "Głośność ustawiona na $target procent.",
                action = "Głośność ustawiona na $target%",
                intent = JoiIntentKey.VOLUME_SET_PERCENT,
                slots = mapOf("pct" to target, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore
            )
        }

        if (isUp || isDown) {
            val smallStep = f.contains("troche") || f.contains("minimalnie") || f.contains("lekko") || f.contains("odrobine")
            val cur = RadioCommander.getCurrentVolumePercent()
            val step = if (smallStep) 9 else 16
            val target = if (isUp) (cur + step).coerceAtMost(100) else (cur - step).coerceAtLeast(4)
            RadioCommander.adjustVolumePercent(target)
            return buildOutcome(
                reply = "Głośność $target procent.",
                action = if (isUp) "Głośniej -> $target%" else "Ciszej -> $target%",
                intent = if (isUp) JoiIntentKey.VOLUME_UP else JoiIntentKey.VOLUME_DOWN,
                slots = mapOf("pct" to target, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore
            )
        }

        return null
    }

    private fun executeSeekSpec(
        spec: JoiSeekSpec,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome {
        if (!isPodcastContentActiveInPlayer()) {
            return buildOutcome(
                reply = "Teraz gra radio na żywo — przewijanie czasu działa podczas słuchania podcastów.",
                action = "Odmowa przewijania (tryb radia na żywo)",
                intent = JoiIntentKey.SEEK_RELATIVE_FORWARD,
                slots = mapOf("mode" to "RADIO"),
                startNs = startNs,
                stateBefore = stateBefore
            )
        }

        return when (spec) {
            is JoiSeekSpec.Restart -> {
                RadioCommander.seekToMs(0L)
                buildOutcome(
                    reply = "Wracam na sam początek odcinka.",
                    action = "Przewinięto na początek (0:00)",
                    intent = JoiIntentKey.SEEK_RESTART,
                    slots = mapOf("targetMs" to 0L, "sttRank" to rank),
                    startNs = startNs,
                    stateBefore = stateBefore
                )
            }
            is JoiSeekSpec.AbsoluteMs -> {
                val dur = RadioCommander.getDurationMs()
                val safeTarget = if (dur > 0L) spec.targetMs.coerceIn(0L, (dur - 2_000L).coerceAtLeast(0L)) else spec.targetMs
                RadioCommander.seekToMs(safeTarget)
                buildOutcome(
                    reply = "Przewijam do ${spec.spokenLabel}.",
                    action = "Skok do ${spec.spokenLabel}",
                    intent = JoiIntentKey.SEEK_ABSOLUTE,
                    slots = mapOf("targetMs" to safeTarget, "sttRank" to rank),
                    startNs = startNs,
                    stateBefore = stateBefore
                )
            }
            is JoiSeekSpec.RelativeMs -> {
                RadioCommander.seekRelativeMs(spec.deltaMs)
                val back = spec.deltaMs < 0L
                buildOutcome(
                    reply = if (back) "Cofam o ${spec.spokenLabel}." else "Przewijam do przodu o ${spec.spokenLabel}.",
                    action = if (back) "Cofnięto o ${spec.spokenLabel}" else "Przeskoczono o +${spec.spokenLabel}",
                    intent = if (back) JoiIntentKey.SEEK_RELATIVE_BACKWARD else JoiIntentKey.SEEK_RELATIVE_FORWARD,
                    slots = mapOf("deltaMs" to spec.deltaMs, "sttRank" to rank),
                    startNs = startNs,
                    stateBefore = stateBefore
                )
            }
            is JoiSeekSpec.FractionOfDuration -> {
                val dur = RadioCommander.getDurationMs()
                if (dur <= 0L) {
                    buildOutcome(
                        reply = "Jeszcze nie znam pełnej długości tego odcinka — spróbuj za chwilę lub podaj minutę.",
                        action = "Brak czasu trwania dla ułamka odcinka",
                        intent = JoiIntentKey.SEEK_ABSOLUTE,
                        slots = mapOf("fraction" to spec.fraction),
                        startNs = startNs,
                        stateBefore = stateBefore
                    )
                } else {
                    val target = (dur * spec.fraction).toLong().coerceIn(0L, dur)
                    RadioCommander.seekToMs(target)
                    val clock = JoiTimeAndDateParser.formatDurationPolish(target)
                    buildOutcome(
                        reply = "Ustawiam na ${spec.spokenLabel}, czyli $clock.",
                        action = "Skok na ułamek ${spec.fraction} ($clock)",
                        intent = JoiIntentKey.SEEK_ABSOLUTE,
                        slots = mapOf("fraction" to spec.fraction, "targetMs" to target, "sttRank" to rank),
                        startNs = startNs,
                        stateBefore = stateBefore
                    )
                }
            }
        }
    }

    private fun handleSpeedAndSleepIntents(
        ctx: Context,
        f: String,
        rawText: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome? {
        if (matchesDirectPhrase(f, JoiIntentKey.SPEED_NORMAL)) {
            RadioCommander.setPlaybackSpeed(1.0f)
            return buildOutcome("Przywracam normalną prędkość odtwarzania.", "Prędkość 1.0x", JoiIntentKey.SPEED_NORMAL, mapOf("speed" to 1.0), startNs, stateBefore)
        }
        if (f.contains("poltora") && f.contains("predkosc")) {
            RadioCommander.setPlaybackSpeed(1.5f)
            return buildOutcome("Ustawiam prędkość półtora raza.", "Prędkość 1.5x", JoiIntentKey.SPEED_SET, mapOf("speed" to 1.5), startNs, stateBefore)
        }
        if (f.contains("predkosc") || f.contains("tempo")) {
            val decMatch = Regex("(\\d)[.,](\\d{1,2})").find(f)
            val speedVal = when {
                decMatch != null -> "${decMatch.groupValues[1]}.${decMatch.groupValues[2]}".toFloatOrNull()
                f.contains("dwa") || f.contains("podwojn") -> 2.0f
                else -> null
            }
            if (speedVal != null) {
                val clamped = speedVal.coerceIn(0.6f, 2.5f)
                RadioCommander.setPlaybackSpeed(clamped)
                return buildOutcome("Ustawiam prędkość ${String.format(Locale.US, "%.2f", clamped)} raza.", "Prędkość ${clamped}x", JoiIntentKey.SPEED_SET, mapOf("speed" to clamped), startNs, stateBefore)
            }
        }
        if (matchesDirectPhrase(f, JoiIntentKey.SPEED_FASTER)) {
            val next = (RadioCommander.playbackSpeed + 0.25f).coerceAtMost(2.25f)
            RadioCommander.setPlaybackSpeed(next)
            return buildOutcome("Przyspieszam do ${String.format(Locale.US, "%.2f", next)} raza.", "Przyspieszenie -> ${next}x", JoiIntentKey.SPEED_FASTER, mapOf("speed" to next), startNs, stateBefore)
        }
        if (matchesDirectPhrase(f, JoiIntentKey.SPEED_SLOWER)) {
            val next = (RadioCommander.playbackSpeed - 0.20f).coerceAtLeast(0.70f)
            RadioCommander.setPlaybackSpeed(next)
            return buildOutcome("Zwalniam do ${String.format(Locale.US, "%.2f", next)} raza.", "Zwolnienie -> ${next}x", JoiIntentKey.SPEED_SLOWER, mapOf("speed" to next), startNs, stateBefore)
        }

        if (matchesDirectPhrase(f, JoiIntentKey.SLEEP_TIMER_CANCEL)) {
            sleepTimerJob?.cancel()
            sleepTimerJob = null
            stopAtEndOfCurrentEpisode = false
            return buildOutcome("Anulowałam wyłącznik czasowy.", "Anulowano Sleep Timer", JoiIntentKey.SLEEP_TIMER_CANCEL, emptyMap(), startNs, stateBefore)
        }
        if (matchesDirectPhrase(f, JoiIntentKey.SLEEP_TIMER_END_OF_EPISODE)) {
            sleepTimerJob?.cancel()
            if (!isPodcastContentActiveInPlayer()) {
                return buildOutcome("Teraz gra radio na żywo — powiedz na przykład: wyłącz za 30 minut.", "Brak odcinka dla timera końca odcinka", JoiIntentKey.SLEEP_TIMER_END_OF_EPISODE, emptyMap(), startNs, stateBefore)
            }
            val remMs = (RadioCommander.getDurationMs() - RadioCommander.getPositionMs()).coerceAtLeast(0L)
            stopAtEndOfCurrentEpisode = true
            if (remMs > 5_000L) {
                val effectiveWait = (remMs / RadioCommander.playbackSpeed.coerceAtLeast(0.5f)).toLong()
                sleepTimerJob = timerScope.launch {
                    delay(effectiveWait)
                    if (stopAtEndOfCurrentEpisode) {
                        stopAtEndOfCurrentEpisode = false
                        RadioCommander.pause(ctx)
                    }
                }
            }
            return buildOutcome("Dobrze, zatrzymam odtwarzanie po zakończeniu tego odcinka.", "Timer: koniec odcinka", JoiIntentKey.SLEEP_TIMER_END_OF_EPISODE, mapOf("remMs" to remMs), startNs, stateBefore)
        }

        JoiTimeAndDateParser.parseSleepTimerMinutes(rawText)?.let { mins ->
            sleepTimerJob?.cancel()
            stopAtEndOfCurrentEpisode = false
            sleepTimerJob = timerScope.launch {
                delay(mins * 60_000L)
                RadioCommander.pause(ctx)
            }
            return buildOutcome(
                reply = "Ustawiłam wyłącznik — zatrzymam granie za $mins minut.",
                action = "Sleep Timer: $mins min",
                intent = JoiIntentKey.SLEEP_TIMER_SET,
                slots = mapOf("minutes" to mins, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore
            )
        }

        return null
    }

    private fun handleRdsAndScheduleInfoIntents(
        f: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome? {
        if (matchesDirectPhrase(f, JoiIntentKey.RADIO_RDS_HISTORY)) {
            val hist = RadioCommander.liveTrackHistory.toList()
            val prevTracks = if (RadioCommander.liveRdsTrack.isNotBlank()) hist.drop(1) else hist
            val reply = if (prevTracks.isEmpty()) {
                "Nie mam jeszcze zapisanych wcześniejszych utworów z tej stacji."
            } else {
                "Przed chwilą na ${RadioCommander.currentStationTitle} leciało: ${prevTracks.take(3).joinToString(", a wcześniej ")}."
            }
            return buildOutcome(reply, "Odczyt historii RDS (${prevTracks.size})", JoiIntentKey.RADIO_RDS_HISTORY, mapOf("count" to prevTracks.size), startNs, stateBefore)
        }

        if (matchesDirectPhrase(f, JoiIntentKey.RADIO_EPG_SCHEDULE)) {
            val card = RadioCommander.getCurrentRadioEpgCard().lines().take(3).joinToString(". ")
            return buildOutcome(card, "Odczyt ramówki EPG", JoiIntentKey.RADIO_EPG_SCHEDULE, emptyMap(), startNs, stateBefore)
        }

        if (matchesDirectPhrase(f, JoiIntentKey.RADIO_WHAT_IS_PLAYING)) {
            val reply = if (isPodcastContentActiveInPlayer()) {
                val pod = RadioCommander.currentPodcastPreset?.name ?: RadioCommander.channelTitle
                val ep = RadioCommander.currentEpisodeItem?.title ?: ""
                val rem = (RadioCommander.getDurationMs() - RadioCommander.getPositionMs()).coerceAtLeast(0L)
                val remStr = if (rem >= 60_000L) " Zostało około ${rem / 60_000L} minut." else ""
                "Słuchasz podcastu $pod, odcinek: $ep.$remStr"
            } else {
                val track = RadioRdsAndTrackArtEngine.currentTrack
                if (track != null) {
                    "Na stacji ${RadioCommander.currentStationTitle} gra teraz ${track.displayLine}."
                } else if (RadioCommander.liveRdsTrack.isNotBlank()) {
                    "Na stacji ${RadioCommander.currentStationTitle} gra teraz ${RadioCommander.liveRdsTrack}."
                } else {
                    "Słuchasz stacji ${RadioCommander.currentStationTitle}. Rozgłośnia nie wysyła w tej chwili tytułu utworu."
                }
            }
            return buildOutcome(reply, "Informacja co teraz gra", JoiIntentKey.RADIO_WHAT_IS_PLAYING, mapOf("sttRank" to rank), startNs, stateBefore)
        }

        return null
    }

    private suspend fun handleFindNowPlayingTrackIntent(
        ctx: Context,
        f: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome? {
        val trigger = JoiPolishGrammarCatalog.nowPlayingSearchTriggers.firstOrNull { f.startsWith(it) || f.contains(" $it ") }
            ?: return null

        var query = f.substringAfter(trigger).trim()
            .removePrefix("teraz ")
            .removePrefix("utwor ")
            .removePrefix("piosenka ")
            .removePrefix("zespol ")
            .trim()

        if (query.isBlank() || query.contains("ta piosenk") || query.contains("ten utwor") || query.contains("tego wykonawc")) {
            val curRds = RadioRdsAndTrackArtEngine.currentTrack
            query = curRds?.artist?.ifBlank { curRds.title } ?: ""
        }

        if (query.length < 2) {
            return buildOutcome("Powiedz nazwę wykonawcy lub tytuł piosenki, której mam poszukać w polskich stacjach.", "Brak zapytania dla skanera RDS", JoiIntentKey.RADIO_FIND_NOW_PLAYING_TRACK, emptyMap(), startNs, stateBefore)
        }

        val matches = withContext(Dispatchers.IO) {
            RadioRdsAndTrackArtEngine.findStationsPlayingQuery(ctx, query, maxStationsToScan = 22)
        }

        if (matches.isEmpty()) {
            return buildOutcome(
                reply = "Sprawdziłam polskie stacje na żywo — w tej chwili nigdzie nie gra $query.",
                action = "Skaner RDS: brak wyników dla „$query”",
                intent = JoiIntentKey.RADIO_FIND_NOW_PLAYING_TRACK,
                slots = mapOf("query" to query, "matches" to 0),
                startNs = startNs,
                stateBefore = stateBefore
            )
        }

        if (matches.size == 1) {
            val hit = matches.first()
            RadioCommander.playOnlineRadioDirect(hit.stationName, hit.stationSubtitle, hit.streamUrl, hit.stationArtworkUrl, speakConfirm = false)
            return buildOutcome(
                reply = "Znalazłam! Na ${hit.stationName} gra teraz ${hit.track.displayLine}. Już przełączam.",
                action = "Skaner RDS -> włączono ${hit.stationName} (${hit.track.displayLine})",
                intent = JoiIntentKey.RADIO_FIND_NOW_PLAYING_TRACK,
                slots = mapOf("query" to query, "station" to hit.stationName, "track" to hit.track.displayLine, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore,
                startedNewMedia = true
            )
        }

        val candidates = matches.map { m ->
            JoiSearchCandidate.RadioStationHit(m.stationName, m.stationSubtitle, m.streamUrl, m.stationArtworkUrl, m.track.displayLine)
        }
        val page = JoiContextSearchEngine.startPaginatedSession("gdzie gra $query", candidates, autoPlayIfSingle = true)
        val reply = formatPaginatedPrompt(page, isNextPage = false)
        return buildOutcome(
            reply = reply,
            action = "Skaner RDS: znaleziono ${matches.size} stacje dla „$query”",
            intent = JoiIntentKey.RADIO_FIND_NOW_PLAYING_TRACK,
            slots = mapOf("query" to query, "matches" to matches.size),
            startNs = startNs,
            stateBefore = stateBefore,
            expectFollowUp = true
        )
    }

    private fun handleFavoritesIntents(
        ctx: Context,
        f: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome? {
        if (matchesDirectPhrase(f, JoiIntentKey.RADIO_FAVORITE_ADD)) {
            if (!RadioCommander.isCurrentItemFavorite(ctx)) {
                RadioCommander.toggleCurrentItemFavorite(ctx)
            }
            return buildOutcome("Dodałam ${RadioCommander.channelTitle} do ulubionych.", "Dodano do ulubionych", JoiIntentKey.RADIO_FAVORITE_ADD, emptyMap(), startNs, stateBefore)
        }
        if (matchesDirectPhrase(f, JoiIntentKey.RADIO_FAVORITE_REMOVE)) {
            if (RadioCommander.isCurrentItemFavorite(ctx)) {
                RadioCommander.toggleCurrentItemFavorite(ctx)
            }
            return buildOutcome("Usunęłam ${RadioCommander.channelTitle} z ulubionych.", "Usunięto z ulubionych", JoiIntentKey.RADIO_FAVORITE_REMOVE, emptyMap(), startNs, stateBefore)
        }
        if (matchesDirectPhrase(f, JoiIntentKey.RADIO_PLAY_FAVORITE)) {
            val favs = FavoritesAndRecentsStore.getFavoriteRadios(ctx)
            return if (favs.isNotEmpty()) {
                val firstFav = favs.first()
                val preset = Catalog.radios.firstOrNull { it.name.equals(firstFav.name, ignoreCase = true) }
                if (preset != null) {
                    RadioCommander.playRadioPreset(preset, speakConfirm = false)
                } else {
                    RadioCommander.playOnlineRadioDirect(firstFav.name, firstFav.subtitle, firstFav.streamUrl, firstFav.artworkUrl, speakConfirm = false)
                }
                buildOutcome("Włączam Twoje ulubione radio: ${firstFav.name}.", "Ulubione radio: ${firstFav.name}", JoiIntentKey.RADIO_PLAY_FAVORITE, mapOf("station" to firstFav.name, "sttRank" to rank), startNs, stateBefore, startedNewMedia = true)
            } else {
                val def = Catalog.radios.first()
                RadioCommander.playRadioPreset(def, speakConfirm = false)
                buildOutcome("Nie masz jeszcze zapisanych ulubionych stacji — włączam ${def.name}.", "Brak ulubionych -> ${def.name}", JoiIntentKey.RADIO_PLAY_FAVORITE, emptyMap(), startNs, stateBefore, startedNewMedia = true)
            }
        }
        return null
    }

    private suspend fun handleNextPrevContextual(
        ctx: Context,
        f: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome? {
        val podcastActive = isPodcastContentActiveInPlayer()
        val explicitPodcastNext = f.contains("odcinek") && (f.contains("nastepn") || f.contains("kolejn") || f.contains("dalej"))
        val explicitPodcastPrev = f.contains("odcinek") && (f.contains("poprzedn") || f.contains("wczesniejsz") || f.contains("cofnij") || f.contains("wroc"))
        val explicitRadioNext = matchesDirectPhrase(f, JoiIntentKey.RADIO_NEXT)
        val explicitRadioPrev = matchesDirectPhrase(f, JoiIntentKey.RADIO_PREV)

        val ambiguousNext = f in listOf("nastepny", "kolejny", "pusc kolejny", "przelacz dalej", "dalej")
        val ambiguousPrev = f in listOf("poprzedni", "poprzednia", "wczesniejszy", "wroc")

        if (explicitPodcastNext || (ambiguousNext && podcastActive)) {
            val res = JoiContextSearchEngine.stepEpisodeInCurrentPodcast(ctx, nextChronological = true)
            if (res.success && res.podcast != null && res.episode != null) {
                lastDiscussedPodcast = res.podcast
                RadioCommander.playPodcastEpisode(res.podcast, res.episode, autoResume = true, speakConfirm = false)
            }
            return buildOutcome(
                reply = res.spokenMessage,
                action = "Następny odcinek: ${res.episode?.title ?: "brak"}",
                intent = JoiIntentKey.PODCAST_NEXT_EPISODE,
                slots = mapOf("podcast" to res.podcast?.name, "episode" to res.episode?.title, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore,
                startedNewMedia = res.success
            )
        }

        if (explicitPodcastPrev || (ambiguousPrev && podcastActive)) {
            val res = JoiContextSearchEngine.stepEpisodeInCurrentPodcast(ctx, nextChronological = false)
            if (res.success && res.podcast != null && res.episode != null) {
                lastDiscussedPodcast = res.podcast
                RadioCommander.playPodcastEpisode(res.podcast, res.episode, autoResume = true, speakConfirm = false)
            }
            return buildOutcome(
                reply = res.spokenMessage,
                action = "Poprzedni odcinek: ${res.episode?.title ?: "brak"}",
                intent = JoiIntentKey.PODCAST_PREV_EPISODE,
                slots = mapOf("podcast" to res.podcast?.name, "episode" to res.episode?.title, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore,
                startedNewMedia = res.success
            )
        }

        if (explicitRadioNext || (ambiguousNext && !podcastActive)) {
            RadioCommander.nextRadioPreset(speakConfirm = false)
            return buildOutcome("Przełączam na ${RadioCommander.currentStationTitle}.", "Następna stacja: ${RadioCommander.currentStationTitle}", JoiIntentKey.RADIO_NEXT, mapOf("station" to RadioCommander.currentStationTitle), startNs, stateBefore, startedNewMedia = true)
        }

        if (explicitRadioPrev || (ambiguousPrev && !podcastActive)) {
            RadioCommander.prevRadioPreset(speakConfirm = false)
            return buildOutcome("Wracam do ${RadioCommander.currentStationTitle}.", "Poprzednia stacja: ${RadioCommander.currentStationTitle}", JoiIntentKey.RADIO_PREV, mapOf("station" to RadioCommander.currentStationTitle), startNs, stateBefore, startedNewMedia = true)
        }

        return null
    }

    private suspend fun handleOfflineAndCompletionIntents(
        ctx: Context,
        f: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome? {
        if (matchesDirectPhrase(f, JoiIntentKey.PODCAST_MARK_COMPLETED)) {
            val pod = RadioCommander.currentPodcastPreset
            val ep = RadioCommander.currentEpisodeItem
            if (pod == null || ep == null) {
                return buildOutcome("Teraz nie jest otwarty żaden odcinek podcastu.", "Brak odcinka do oznaczenia", JoiIntentKey.PODCAST_MARK_COMPLETED, emptyMap(), startNs, stateBefore)
            }
            PodcastHistoryStore.markEpisodeCompleted(ctx, pod.name, ep, pod.accentHex, pod.artworkUrl)
            return buildOutcome("Oznaczyłam odcinek jako ukończony.", "Ukończono ✓: ${ep.title}", JoiIntentKey.PODCAST_MARK_COMPLETED, mapOf("episode" to ep.title), startNs, stateBefore)
        }

        if (matchesDirectPhrase(f, JoiIntentKey.PODCAST_LIST_OFFLINE)) {
            val list = MajsterOfflineStore.getAllEntries(ctx)
            if (list.isEmpty()) {
                return buildOutcome("Nie masz jeszcze żadnych odcinków pobranych w pamięci Offline.", "Lista Offline: 0", JoiIntentKey.PODCAST_LIST_OFFLINE, mapOf("count" to 0), startNs, stateBefore)
            }
            val cands = list.map { e ->
                val pod = OnlineCatalogRepository.resolveOrBuildPodcastPreset(ctx, e.podcastName, e.artworkUrl, e.rssUrl, e.itunesId)
                JoiSearchCandidate.PodcastEpisodeHit(pod, e.toEpisodeItem(), score = 10)
            }
            val page = JoiContextSearchEngine.startPaginatedSession("pobrane offline", cands, autoPlayIfSingle = false)
            val reply = "Masz pobrane ${list.size} odcinki offline. " + formatPaginatedPrompt(page, isNextPage = false)
            return buildOutcome(reply, "Lista Offline (${list.size})", JoiIntentKey.PODCAST_LIST_OFFLINE, mapOf("count" to list.size), startNs, stateBefore, expectFollowUp = true)
        }

        if (matchesDirectPhrase(f, JoiIntentKey.PODCAST_PLAY_OFFLINE)) {
            val list = MajsterOfflineStore.getAllEntries(ctx)
            if (list.isEmpty()) {
                return buildOutcome("Pamięć Offline jest pusta. Powiedz: pobierz ten odcinek offline, gdy słuchasz podcastu.", "Brak plików Offline", JoiIntentKey.PODCAST_PLAY_OFFLINE, emptyMap(), startNs, stateBefore)
            }
            val chosen = list.firstOrNull { !PodcastHistoryStore.isEpisodeCompleted(ctx, it.audioUrl, it.episodeTitle) } ?: list.first()
            RadioCommander.playOfflineEntry(chosen, speakConfirm = false)
            return buildOutcome("Włączam z pamięci Offline ${chosen.podcastName}: ${chosen.episodeTitle}.", "Odtwarzanie Offline: ${chosen.episodeTitle}", JoiIntentKey.PODCAST_PLAY_OFFLINE, mapOf("episode" to chosen.episodeTitle), startNs, stateBefore, startedNewMedia = true)
        }

        val dlTrigger = JoiPolishGrammarCatalog.offlineDownloadTriggers.firstOrNull { f.startsWith(it) || f.contains(it) }
        if (dlTrigger != null) {
            val tail = f.substringAfter(dlTrigger).trim().removePrefix("offline").trim()
            if (tail.length >= 3) {
                val targetPod = withContext(Dispatchers.IO) { JoiContextSearchEngine.resolvePodcastChannel(ctx, tail) }
                if (targetPod != null) {
                    val eps = withContext(Dispatchers.IO) { RadioCommander.fetchPodcastEpisodesList(targetPod, maxCount = 5) }
                    val latest = eps.firstOrNull()
                    if (latest != null) {
                        MajsterOfflineStore.startDownload(ctx, targetPod.name, latest, targetPod.artworkUrl, targetPod.accentHex)
                        return buildOutcome("Pobieram w tle najnowszy odcinek ${targetPod.name}: ${latest.title}.", "Pobieranie Offline: ${latest.title}", JoiIntentKey.PODCAST_DOWNLOAD_OFFLINE, mapOf("podcast" to targetPod.name, "sttRank" to rank), startNs, stateBefore)
                    }
                }
            }
            val curPod = RadioCommander.currentPodcastPreset
            val curEp = RadioCommander.currentEpisodeItem
            if (curPod != null && curEp != null) {
                if (MajsterOfflineStore.isDownloaded(ctx, curEp.audioUrl)) {
                    return buildOutcome("Ten odcinek masz już zapisany w pamięci Offline.", "Już w Offline", JoiIntentKey.PODCAST_DOWNLOAD_OFFLINE, emptyMap(), startNs, stateBefore)
                }
                MajsterOfflineStore.startDownload(ctx, curPod.name, curEp, curPod.artworkUrl, curPod.accentHex)
                return buildOutcome("Pobieram ten odcinek do pamięci Offline.", "Pobieranie Offline bieżącego odcinka", JoiIntentKey.PODCAST_DOWNLOAD_OFFLINE, mapOf("episode" to curEp.title), startNs, stateBefore)
            }
            return buildOutcome("Włącz najpierw odcinek podcastu lub powiedz na przykład: pobierz najnowszy odcinek Astrofazy.", "Brak odcinka do pobrania", JoiIntentKey.PODCAST_DOWNLOAD_OFFLINE, emptyMap(), startNs, stateBefore)
        }

        return null
    }

    private suspend fun handleContextualTopicSearchIntents(
        ctx: Context,
        f: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome? {
        if (matchesDirectPhrase(f, JoiIntentKey.SEARCH_SIMILAR_TOPIC)) {
            if (!isPodcastContentActiveInPlayer() || RadioCommander.currentEpisodeItem == null) {
                return buildOutcome("Włącz najpierw dowolny odcinek podcastu, żebym wiedziała, do jakiego tematu szukać podobnych rozmów.", "Brak aktywnego odcinka dla podobnego tematu", JoiIntentKey.SEARCH_SIMILAR_TOPIC, emptyMap(), startNs, stateBefore)
            }
            val page = JoiContextSearchEngine.searchSimilarToCurrentEpisode(ctx)
            if (page.pageItems.isEmpty()) {
                return buildOutcome("Nie znalazłam w polskich podcastach innych odcinków o zbliżonym temacie.", "Podobny temat: 0 wyników", JoiIntentKey.SEARCH_SIMILAR_TOPIC, emptyMap(), startNs, stateBefore)
            }
            return buildOutcome(
                reply = formatPaginatedPrompt(page, isNextPage = false),
                action = "Szukanie podobnych odcinków (${page.totalMatches})",
                intent = JoiIntentKey.SEARCH_SIMILAR_TOPIC,
                slots = mapOf("total" to page.totalMatches, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore,
                expectFollowUp = true
            )
        }

        val topicTriggers = listOf(
            "podcasty o ", "podcast o ", "odcinki o ", "odcinek o ",
            "rozmowa o ", "rozmowy o ", "wywiad o ", "audycja o ",
            "cos ciekawego o ", "cos o ", "znajdz cos o ", "poszukaj o "
        )
        val matchedTrigger = topicTriggers.firstOrNull { f.contains(it) } ?: return null

        val beforeTrigger = stripPlayVerbPrefix(f.substringBefore(matchedTrigger).trim())
            .removePrefix("polskie ").removePrefix("polski ").removePrefix("zagraniczne ").trim()
        if (beforeTrigger.length >= 3 && beforeTrigger !in setOf("znajdz", "szukaj", "podaj", "jakies", "jakis")) {
            return null
        }

        val foreignCode = JoiPolishGrammarCatalog.detectForeignMode(f)
        val topicRaw = f.substringAfter(matchedTrigger).trim()
        if (topicRaw.length < 3) return null

        val page = JoiContextSearchEngine.searchPodcastEpisodesByTopic(ctx, topicRaw, foreignCode = foreignCode)
        if (page.pageItems.isEmpty()) {
            return buildOutcome("Nie znalazłam polskich odcinków na temat: $topicRaw.", "Szukanie tematyczne „$topicRaw”: 0", JoiIntentKey.SEARCH_TOPIC_PODCASTS, mapOf("topic" to topicRaw), startNs, stateBefore)
        }

        return buildOutcome(
            reply = formatPaginatedPrompt(page, isNextPage = false),
            action = "Wyszukiwanie tematyczne „$topicRaw” (${page.totalMatches} wyników)",
            intent = JoiIntentKey.SEARCH_TOPIC_PODCASTS,
            slots = mapOf("topic" to topicRaw, "total" to page.totalMatches, "foreign" to (foreignCode ?: "PL"), "sttRank" to rank),
            startNs = startNs,
            stateBefore = stateBefore,
            expectFollowUp = true
        )
    }

    private suspend fun handleRadioGenreOrRegionIntents(
        ctx: Context,
        f: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome? {
        if (strictPodcastMarkers.any { f.contains(it) } || f.contains("odcinek")) return null

        val foreignCode = JoiPolishGrammarCatalog.detectForeignMode(f)
        val wantsRadioStyle = JoiPolishGrammarCatalog.radioKeywords.any { f.contains(it) } ||
            f.contains("cos ") || f.contains("muzyk") || f.contains("jakies ") || foreignCode != null

        if (!wantsRadioStyle) return null

        val matchedRegion = JoiPolishGrammarCatalog.polishRegions.entries.firstOrNull { (_, variants) ->
            variants.any { v -> (" $f ").contains(" $v ") }
        }?.key

        if (matchedRegion != null && (f.contains("radio") || f.contains("stacj") || f.contains("regional"))) {
            val hit = withContext(Dispatchers.IO) {
                JoiContextSearchEngine.findBestRadioByGenreOrRegion(ctx, genreKey = null, regionName = matchedRegion, foreignCode = null)
            }
            if (hit != null) {
                RadioCommander.playOnlineRadioDirect(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl, speakConfirm = false)
                return buildOutcome("Włączam stację z regionu $matchedRegion: ${hit.name}.", "Radio regionalne ($matchedRegion): ${hit.name}", JoiIntentKey.RADIO_PLAY_BY_REGION, mapOf("region" to matchedRegion, "station" to hit.name), startNs, stateBefore, startedNewMedia = true)
            }
        }

        val matchedGenre = JoiPolishGrammarCatalog.radioGenres.entries.firstOrNull { (_, synonyms) ->
            synonyms.any { syn -> (" $f ").contains(" $syn ") }
        }?.key

        if (matchedGenre != null) {
            val hit = withContext(Dispatchers.IO) {
                JoiContextSearchEngine.findBestRadioByGenreOrRegion(ctx, genreKey = matchedGenre, regionName = null, foreignCode = foreignCode)
            }
            if (hit != null) {
                RadioCommander.playOnlineRadioDirect(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl, speakConfirm = false)
                return buildOutcome(
                    reply = "Włączam ${hit.name}.",
                    action = "Radio wg gatunku ($matchedGenre): ${hit.name}",
                    intent = JoiIntentKey.RADIO_PLAY_BY_GENRE,
                    slots = mapOf("genre" to matchedGenre, "station" to hit.name, "foreign" to (foreignCode ?: "PL"), "sttRank" to rank),
                    startNs = startNs,
                    stateBefore = stateBefore,
                    startedNewMedia = true
                )
            }
        }

        return null
    }

    private suspend fun handlePlaySpecificMediaIntent(
        ctx: Context,
        foldedClean: String,
        rawPhrase: String,
        candidateRank: Int,
        startNs: Long,
        stateBefore: String,
        allowFuzzyFallback: Boolean
    ): JoiRouterOutcome? {
        val hasPlayVerb = hasLeadingPlayVerb(foldedClean)
        val body = stripPlayVerbPrefix(foldedClean)
        if (body.isBlank()) return null

        if (matchesDirectPhrase(foldedClean, JoiIntentKey.PODCAST_RESUME_LAST) || body in listOf("ostatni podcast", "podcast")) {
            if (RadioCommander.resumeLastPodcast(ctx, speakConfirm = false)) {
                lastDiscussedPodcast = RadioCommander.currentPodcastPreset
                return buildOutcome("Wznawiam podcast ${RadioCommander.channelTitle}.", "Wznowiono ostatni podcast: ${RadioCommander.channelTitle}", JoiIntentKey.PODCAST_RESUME_LAST, emptyMap(), startNs, stateBefore, startedNewMedia = true)
            }
        }

        val isRadioNaukoweException = body.contains("radio naukowe")
        val explicitPodcastDomain = isRadioNaukoweException ||
            strictPodcastMarkers.any { (" $body ").contains(" $it ") } ||
            body.contains("odcinek") || body.contains("odcinki")

        val matchedRadioPrefix = if (!explicitPodcastDomain) {
            strictRadioPrefixes.firstOrNull { body.startsWith(it) || body == it.trim() }
        } else null

        val hasRadioBrand = !explicitPodcastDomain && (
            body.startsWith("rmf") || body.startsWith("eska") || body.startsWith("antyradio") ||
                body.startsWith("vox") || body.startsWith("tok fm") || body.contains("radio zet")
            )

        val strictRadioOnly = (matchedRadioPrefix != null || hasRadioBrand) && !explicitPodcastDomain

        if (strictRadioOnly) {
            val cleanedStationQuery = stripAllRadioPrefixes(body)
            if (cleanedStationQuery.length < 2) {
                return buildOutcome(
                    reply = "Jaką polską stację radiową mam włączyć?",
                    action = "Dopytanie o nazwę stacji radiowej",
                    intent = JoiIntentKey.RADIO_PLAY_STATION,
                    slots = mapOf("incomplete" to body),
                    startNs = startNs,
                    stateBefore = stateBefore,
                    expectFollowUp = true
                )
            }
            return resolveAndPlayPolishRadioStrict(ctx, cleanedStationQuery, candidateRank, startNs, stateBefore)
        }

        val stationBody = stripAllRadioPrefixes(body)
        val canonicalStation = if (!explicitPodcastDomain) {
            JoiPolishGrammarCatalog.stationAliases[stationBody] ?: JoiPolishGrammarCatalog.stationAliases[body]
        } else null

        if (canonicalStation != null) {
            val preset = Catalog.radios.firstOrNull { JoiPolishGrammarCatalog.foldPl(it.name) == JoiPolishGrammarCatalog.foldPl(canonicalStation) }
            if (preset != null) {
                RadioCommander.playRadioPreset(preset, speakConfirm = false)
            } else {
                RadioCommander.playOnlineRadioByName(canonicalStation, speakConfirm = false)
            }
            return buildOutcome(
                reply = "Włączam $canonicalStation.",
                action = "Włączono stację (alias): $canonicalStation",
                intent = JoiIntentKey.RADIO_PLAY_STATION,
                slots = mapOf("station" to canonicalStation, "sttRank" to candidateRank),
                startNs = startNs,
                stateBefore = stateBefore,
                startedNewMedia = true
            )
        }

        if (!explicitPodcastDomain) {
            val exactPreset = Catalog.radios.firstOrNull { r ->
                val rn = JoiPolishGrammarCatalog.foldPl(r.name)
                rn == stationBody || r.keywords.any { kw -> kw == stationBody }
            }
            if (exactPreset != null) {
                RadioCommander.playRadioPreset(exactPreset, speakConfirm = false)
                return buildOutcome(
                    reply = "Włączam ${exactPreset.name}.",
                    action = "Włączono stację: ${exactPreset.name}",
                    intent = JoiIntentKey.RADIO_PLAY_STATION,
                    slots = mapOf("station" to exactPreset.name, "sttRank" to candidateRank),
                    startNs = startNs,
                    stateBefore = stateBefore,
                    startedNewMedia = true
                )
            }
        }

        val dateSpec = JoiTimeAndDateParser.parseDateRange(rawPhrase)
        val epNumber = JoiTimeAndDateParser.extractEpisodeNumber(rawPhrase)
        val wantsLatest = body.contains("najnowsz") || body.contains("ostatni odcinek") || body.contains("nowy odcinek")
        val wantsResume = foldedClean.startsWith("wznow ") || foldedClean.startsWith("dokoncz ") || foldedClean.startsWith("wroc do ")
        val foreignCode = JoiPolishGrammarCatalog.detectForeignMode(foldedClean)

        val strippedChannelCandidate = extractChannelNameFromPodcastCommand(body)
        val isConversationalNoise = conversationalNonMediaPrefixes.any {
            strippedChannelCandidate == it.trim() || strippedChannelCandidate.startsWith(it)
        }
        val isValidChannelQuery = !isConversationalNoise &&
            strippedChannelCandidate.length >= 3 &&
            (hasPlayVerb || explicitPodcastDomain || strippedChannelCandidate.split(" ").size <= 3) &&
            !Regex("^(?:o\\s+)?\\d+\\s*(?:min|sek|godz).*").matches(strippedChannelCandidate)

        val contextualPodcast: PodcastPreset? = when {
            isValidChannelQuery -> withContext(Dispatchers.IO) {
                val resolved = JoiContextSearchEngine.resolvePodcastChannel(ctx, strippedChannelCandidate, foreignCode)
                if (resolved != null && foreignCode == null && looksLikeUnwantedForeignPodcast(resolved.name)) {
                    null
                } else {
                    resolved
                }
            }
            (dateSpec != null || epNumber != null || wantsLatest) ->
                RadioCommander.currentPodcastPreset ?: lastDiscussedPodcast
            else -> null
        }

        if (contextualPodcast != null) {
            lastDiscussedPodcast = contextualPodcast

            if (dateSpec != null) {
                val eps = withContext(Dispatchers.IO) { RadioCommander.fetchPodcastEpisodesList(contextualPodcast, maxCount = 260) }
                val page = JoiContextSearchEngine.searchEpisodesByDateRange(
                    preset = contextualPodcast,
                    episodes = eps,
                    startMs = dateSpec.startMs,
                    endMs = dateSpec.endMs,
                    rangeLabel = dateSpec.spokenLabel
                )
                if (page.totalMatches == 0) {
                    return buildOutcome(
                        reply = "W okresie ${dateSpec.spokenLabel} nie znalazłam odcinków w ${contextualPodcast.name}.",
                        action = "Brak odcinków z okresu ${dateSpec.spokenLabel} (${contextualPodcast.name})",
                        intent = JoiIntentKey.PODCAST_PLAY_BY_DATE,
                        slots = mapOf("podcast" to contextualPodcast.name, "period" to dateSpec.spokenLabel),
                        startNs = startNs,
                        stateBefore = stateBefore
                    )
                }
                page.singleImmediateHit?.let { single ->
                    if (single is JoiSearchCandidate.PodcastEpisodeHit) {
                        RadioCommander.playPodcastEpisode(single.podcast, single.episode, autoResume = true, speakConfirm = false)
                        return buildOutcome(
                            reply = "Włączam odcinek ${contextualPodcast.name} (${dateSpec.spokenLabel}): ${single.episode.title}.",
                            action = "Włączono odcinek z daty: ${single.episode.title}",
                            intent = JoiIntentKey.PODCAST_PLAY_BY_DATE,
                            slots = mapOf("podcast" to contextualPodcast.name, "period" to dateSpec.spokenLabel, "episode" to single.episode.title),
                            startNs = startNs,
                            stateBefore = stateBefore,
                            startedNewMedia = true
                        )
                    }
                }
                val reply = formatPaginatedPrompt(page, isNextPage = false)
                return buildOutcome(
                    reply = reply,
                    action = "Lista ${page.totalMatches} odcinków z okresu ${dateSpec.spokenLabel}",
                    intent = JoiIntentKey.PODCAST_PLAY_BY_DATE,
                    slots = mapOf("podcast" to contextualPodcast.name, "period" to dateSpec.spokenLabel, "matches" to page.totalMatches),
                    startNs = startNs,
                    stateBefore = stateBefore,
                    expectFollowUp = true
                )
            }

            if (epNumber != null) {
                val eps = withContext(Dispatchers.IO) { RadioCommander.fetchPodcastEpisodesList(contextualPodcast, maxCount = 450) }
                val byNum = JoiContextSearchEngine.findEpisodeByNumber(eps, epNumber)
                return if (byNum != null) {
                    RadioCommander.playPodcastEpisode(contextualPodcast, byNum, autoResume = true, speakConfirm = false)
                    buildOutcome(
                        reply = "Włączam ${contextualPodcast.name}, odcinek $epNumber: ${byNum.title}.",
                        action = "Odcinek #$epNumber w ${contextualPodcast.name}",
                        intent = JoiIntentKey.PODCAST_PLAY_BY_NUMBER,
                        slots = mapOf("podcast" to contextualPodcast.name, "number" to epNumber, "episode" to byNum.title),
                        startNs = startNs,
                        stateBefore = stateBefore,
                        startedNewMedia = true
                    )
                } else {
                    buildOutcome(
                        reply = "Nie znalazłam odcinka numer $epNumber na kanale ${contextualPodcast.name}.",
                        action = "Brak odcinka #$epNumber w ${contextualPodcast.name}",
                        intent = JoiIntentKey.PODCAST_PLAY_BY_NUMBER,
                        slots = mapOf("podcast" to contextualPodcast.name, "number" to epNumber),
                        startNs = startNs,
                        stateBefore = stateBefore
                    )
                }
            }

            if (!wantsLatest) {
                val saved = PodcastHistoryStore.getLatestForPodcast(ctx, contextualPodcast.name)
                if (saved != null && (!saved.isCompleted || wantsResume)) {
                    RadioCommander.resumeSavedPodcast(saved, speakConfirm = false)
                    val min = (saved.positionMs / 60_000L).coerceAtLeast(1L)
                    return buildOutcome(
                        reply = "Wznawiam ${contextualPodcast.name} od $min minuty.",
                        action = "Wznowiono ${contextualPodcast.name} (${saved.episodeTitle})",
                        intent = JoiIntentKey.PODCAST_PLAY,
                        slots = mapOf("podcast" to contextualPodcast.name, "resumeMin" to min),
                        startNs = startNs,
                        stateBefore = stateBefore,
                        startedNewMedia = true
                    )
                }
            }

            val eps = withContext(Dispatchers.IO) { RadioCommander.fetchPodcastEpisodesList(contextualPodcast, maxCount = 30) }
            if (eps.isNotEmpty()) {
                RadioCommander.playPodcastEpisode(contextualPodcast, eps.first(), autoResume = true, speakConfirm = false)
                return buildOutcome(
                    reply = "Włączam najnowszy odcinek ${contextualPodcast.name}: ${eps.first().title}.",
                    action = "Najnowszy odcinek ${contextualPodcast.name}",
                    intent = if (wantsLatest) JoiIntentKey.PODCAST_PLAY_LATEST else JoiIntentKey.PODCAST_PLAY,
                    slots = mapOf("podcast" to contextualPodcast.name, "episode" to eps.first().title, "sttRank" to candidateRank),
                    startNs = startNs,
                    stateBefore = stateBefore,
                    startedNewMedia = true
                )
            }
        }

        if (explicitPodcastDomain) {
            if (!allowFuzzyFallback) return null
            return buildOutcome(
                reply = "Nie znalazłam polskiego podcastu o nazwie ${strippedChannelCandidate.ifBlank { body }}.",
                action = "Brak polskiego podcastu: $strippedChannelCandidate",
                intent = JoiIntentKey.PODCAST_PLAY,
                slots = mapOf("query" to strippedChannelCandidate),
                startNs = startNs,
                stateBefore = stateBefore
            )
        }

        if (!allowFuzzyFallback) return null

        val knownOnlineRadio = OnlineCatalogRepository.getAllKnownRadiosMerged(ctx).firstOrNull {
            JoiPolishGrammarCatalog.foldPl(it.name).contains(stationBody) && stationBody.length >= 3
        }
        if (knownOnlineRadio != null) {
            RadioCommander.playOnlineRadioDirect(knownOnlineRadio.name, knownOnlineRadio.subtitle, knownOnlineRadio.streamUrl, knownOnlineRadio.artworkUrl, speakConfirm = false)
            return buildOutcome("Włączam ${knownOnlineRadio.name}.", "Włączono stację online: ${knownOnlineRadio.name}", JoiIntentKey.RADIO_PLAY_STATION, mapOf("station" to knownOnlineRadio.name), startNs, stateBefore, startedNewMedia = true)
        }

        if (hasPlayVerb && stationBody.length in 3..36) {
            return resolveAndPlayPolishRadioStrict(ctx, stationBody, candidateRank, startNs, stateBefore)
        }

        return null
    }

    private suspend fun resolveAndPlayPolishRadioStrict(
        ctx: Context,
        cleanQuery: String,
        rank: Int,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome {
        val foldedQ = JoiPolishGrammarCatalog.foldPl(cleanQuery)

        val aliasHit = JoiPolishGrammarCatalog.stationAliases[foldedQ]
        if (aliasHit != null) {
            val preset = Catalog.radios.firstOrNull { JoiPolishGrammarCatalog.foldPl(it.name) == JoiPolishGrammarCatalog.foldPl(aliasHit) }
            if (preset != null) {
                RadioCommander.playRadioPreset(preset, speakConfirm = false)
                return buildOutcome("Włączam ${preset.name}.", "Włączono stację: ${preset.name}", JoiIntentKey.RADIO_PLAY_STATION, mapOf("station" to preset.name, "sttRank" to rank), startNs, stateBefore, startedNewMedia = true)
            }
        }

        val queryTokens = foldedQ.split(" ").filter { it.length >= 2 && it !in setOf("na", "fm") }
        val cachedBest = OnlineCatalogRepository.getAllKnownRadiosMerged(ctx)
            .map { st ->
                val sn = JoiPolishGrammarCatalog.foldPl(st.name)
                val matchedTokens = queryTokens.count { tok -> sn.contains(tok) }
                val exactBonus = if (sn == foldedQ || sn == "radio $foldedQ") 10 else 0
                (matchedTokens + exactBonus) to st
            }
            .filter { (score, _) -> score >= queryTokens.size.coerceAtLeast(1) }
            .maxByOrNull { it.first }?.second

        if (cachedBest != null) {
            RadioCommander.playOnlineRadioDirect(cachedBest.name, cachedBest.subtitle, cachedBest.streamUrl, cachedBest.artworkUrl, speakConfirm = false)
            return buildOutcome("Włączam ${cachedBest.name}.", "Włączono polską stację: ${cachedBest.name}", JoiIntentKey.RADIO_PLAY_STATION, mapOf("station" to cachedBest.name, "sttRank" to rank), startNs, stateBefore, startedNewMedia = true)
        }

        val searchVariants = buildList {
            add(cleanQuery)
            val withoutFmNa = foldedQ.replace(" fm ", " ").replace(" na ", " ").replace(Regex("\\s+"), " ").trim()
            if (withoutFmNa != foldedQ && withoutFmNa.length >= 3) add(withoutFmNa)
            if (!foldedQ.startsWith("radio ")) add("Radio $cleanQuery")
        }.distinct()

        val liveHit = withContext(Dispatchers.IO) {
            for (variant in searchVariants) {
                val results = RadioCommander.searchRadioBrowserStations(variant, limit = 10)
                if (results.isNotEmpty()) {
                    return@withContext results.first()
                }
            }
            null
        }

        if (liveHit != null) {
            RadioCommander.playOnlineRadioDirect(liveHit.name, liveHit.subtitle, liveHit.streamUrl, liveHit.artworkUrl, speakConfirm = false)
            return buildOutcome(
                reply = "Włączam ${liveHit.name}.",
                action = "Włączono polską stację online: ${liveHit.name}",
                intent = JoiIntentKey.RADIO_PLAY_STATION,
                slots = mapOf("station" to liveHit.name, "query" to cleanQuery, "sttRank" to rank),
                startNs = startNs,
                stateBefore = stateBefore,
                startedNewMedia = true
            )
        }

        return buildOutcome(
            reply = "Nie znalazłam polskiej stacji radiowej o nazwie $cleanQuery.",
            action = "Brak polskiej stacji: $cleanQuery",
            intent = JoiIntentKey.RADIO_PLAY_STATION,
            slots = mapOf("query" to cleanQuery),
            startNs = startNs,
            stateBefore = stateBefore
        )
    }

    private fun stripAllRadioPrefixes(input: String): String {
        var s = input.trim()
        var changed = true
        while (changed) {
            changed = false
            for (p in strictRadioPrefixes) {
                if (s == p.trim()) return ""
                if (s.startsWith(p)) {
                    s = s.removePrefix(p).trim()
                    changed = true
                }
            }
            if (s.startsWith("na ")) {
                s = s.removePrefix("na ").trim()
                changed = true
            }
        }
        return s.trim()
    }

    private fun looksLikeUnwantedForeignPodcast(title: String): Boolean {
        val low = " ${title.lowercase(Locale.ROOT)} "
        val foreignStopWords = listOf(
            " con ", " los ", " las ", " minutos ", " jesús", " episode ",
            " daily news ", " podcast show ", " metrosports ", " español"
        )
        return foreignStopWords.any { low.contains(it) }
    }

    private fun formatPaginatedPrompt(page: JoiSearchPageResult, isNextPage: Boolean): String {
        val listed = page.pageItems.mapIndexed { idx, item ->
            "numer ${idx + 1}: ${item.spokenLabel}"
        }.joinToString("; ")

        val intro = if (isNextPage) {
            "Kolejne propozycje: "
        } else {
            "Mam ${page.totalMatches} propozycji (${page.queryDescription}). Oto pierwsze: "
        }
        val tail = if (page.remainingAfterPage > 0) {
            ". Który włączyć? Możesz też powiedzieć: podaj inne."
        } else {
            ". Który wybierasz?"
        }
        return intro + listed + tail
    }

    private suspend fun handleTeachAlias(
        ctx: Context,
        folded: String,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome {
        val body = folded
            .removePrefix("zapamietaj ze ")
            .removePrefix("zapamietaj ")
            .removePrefix("naucz sie ze ")
            .removePrefix("naucz sie ")
            .trim()

        val separators = listOf(" oznacza ", " znaczy ", " to jest ", " to podcast ", " to radio ", " to ")
        var aliasKey = ""
        var targetVal = ""
        for (sep in separators) {
            val idx = body.indexOf(sep)
            if (idx > 0) {
                aliasKey = body.substring(0, idx).trim()
                targetVal = body.substring(idx + sep.length).trim()
                if (sep == " to podcast ") targetVal = "podcast $targetVal"
                if (sep == " to radio ") targetVal = "radio $targetVal"
                break
            }
        }

        if (aliasKey.length < 2 || targetVal.length < 2) {
            return buildOutcome("Powiedz na przykład: zapamiętaj Majcher to podcast Cyprian Majcher.", "Niepełna komenda aliasu", JoiIntentKey.LEARN_ALIAS, emptyMap(), startNs, stateBefore)
        }

        val resolvedTarget = withContext(Dispatchers.IO) {
            val podClean = targetVal.removePrefix("podcast ").trim()
            val foundPod = JoiContextSearchEngine.resolvePodcastChannel(ctx, podClean)
            if (foundPod != null) "podcast ${foundPod.name}" else targetVal
        }

        saveAlias(ctx, aliasKey, resolvedTarget)
        val spokenTarget = resolvedTarget.removePrefix("podcast ").removePrefix("radio ")
        return buildOutcome(
            reply = "Zapamiętałam: $aliasKey to $spokenTarget.",
            action = "Zapisano alias: $aliasKey -> $resolvedTarget",
            intent = JoiIntentKey.LEARN_ALIAS,
            slots = mapOf("alias" to aliasKey, "target" to resolvedTarget),
            startNs = startNs,
            stateBefore = stateBefore
        )
    }

    private fun extractChannelNameFromPodcastCommand(body: String): String {
        var s = body
            .removePrefix("najnowszy odcinek ")
            .removePrefix("ostatni odcinek ")
            .removePrefix("nowy odcinek ")
            .removePrefix("polski podcast ")
            .removePrefix("podcast ")
            .removePrefix("podkast ")
            .trim()

        if ((s.startsWith("odcinek ") || s.startsWith("numer ") || s.startsWith("nr ")) && s.contains(" w ")) {
            return s.substringAfter(" w ").trim()
        }

        val cutMarkers = listOf(
            " odcinek ", " odc ", " numer ", " nr ", " z dnia ", " z okresu ",
            " miedzy ", " sprzed ", " z wczoraj", " z dzisiaj", " z przedwczoraj",
            " z zeszlego", " z tego ", " z ostatniego", " najnowszy", " ostatni"
        )
        for (m in cutMarkers) {
            val idx = s.indexOf(m)
            if (idx >= 2) {
                s = s.substring(0, idx).trim()
            }
        }
        if (s.startsWith("odcinek ") || s.startsWith("numer ") || s.startsWith("z ")) {
            return ""
        }
        return s.trim()
    }

    private fun matchesDirectPhrase(foldedInput: String, key: JoiIntentKey): Boolean {
        val list = JoiPolishGrammarCatalog.directPhrases[key] ?: return false
        return list.any { p ->
            foldedInput == p || foldedInput.startsWith("$p ") || foldedInput.endsWith(" $p")
        }
    }

    private fun hasLeadingPlayVerb(folded: String): Boolean =
        JoiPolishGrammarCatalog.playVerbs.any { v -> folded == v || folded.startsWith("$v ") } ||
            folded.startsWith("wznow ") || folded.startsWith("dokoncz ") || folded.startsWith("wroc do ")

    private fun stripPlayVerbPrefix(folded: String): String {
        var cur = folded.trim()
        for (v in JoiPolishGrammarCatalog.playVerbs.sortedByDescending { it.length }) {
            if (cur.startsWith("$v ")) {
                cur = cur.removePrefix("$v ").trim()
                break
            }
        }
        cur = cur.removePrefix("wznow ").removePrefix("dokoncz ").removePrefix("wroc do ").removePrefix("mi ").trim()
        return cur
    }

    private fun stripWakeWords(raw: String): String {
        var working = raw.trim()
        val prefixes = listOf(
            "hej joi", "halo joi", "sluchaj joi", "ok joi", "okej joi",
            "joi", "dzoj", "dzoi", "joy", "joie", "joja", "joji", "jola", "joli"
        )
        val norm = JoiPolishGrammarCatalog.foldPl(working)
        for (p in prefixes) {
            if (norm == p) return ""
            if (norm.startsWith("$p ")) {
                val dropCount = p.split(" ").size
                val origWords = working.split(Regex("\\s+"))
                return if (origWords.size > dropCount) {
                    origWords.drop(dropCount).joinToString(" ").trim(',', '.', '!', '?', ' ', '-')
                } else ""
            }
        }
        return working
    }

    private fun buildOutcome(
        reply: String,
        action: String,
        intent: JoiIntentKey,
        slots: Map<String, Any?>,
        startNs: Long,
        stateBefore: String,
        expectFollowUp: Boolean = false,
        startedNewMedia: Boolean = false,
        explicitStopOrPause: Boolean = false,
        confidence: Float = 0.96f
    ): JoiRouterOutcome {
        val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val diagJson = JoiContextSearchEngine.buildJoi4ToolDiagnosticJson(
            intent = intent,
            slots = slots,
            confidence = confidence,
            latencyMs = latencyMs
        )
        return JoiRouterOutcome(
            spokenReply = reply,
            executedActionSummary = action,
            expectFollowUpAnswer = expectFollowUp,
            startedNewMedia = startedNewMedia,
            explicitStopOrPause = explicitStopOrPause,
            matchedIntent = intent,
            nluDiagnosticJson = diagJson,
            stateSnapshotBeforeJson = stateBefore
        )
    }

    private fun buildUnknownOutcome(
        rawText: String,
        startNs: Long,
        stateBefore: String
    ): JoiRouterOutcome {
        val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val diag = JoiContextSearchEngine.buildJoi4ToolDiagnosticJson(
            intent = JoiIntentKey.UNKNOWN,
            slots = mapOf("unmatched" to rawText),
            confidence = 0.0f,
            latencyMs = latencyMs,
            note = "Brak dopasowania w JOI 4.5"
        )
        return JoiRouterOutcome(
            spokenReply = "Nie rozpoznałam tego polecenia. Powiedz nazwę polskiej stacji, podcastu albo komendę.",
            executedActionSummary = "Nierozpoznana komenda: „$rawText”",
            matchedIntent = JoiIntentKey.UNKNOWN,
            nluDiagnosticJson = diag,
            stateSnapshotBeforeJson = stateBefore
        )
    }

    private fun saveAlias(ctx: Context, keyNorm: String, targetVal: String) {
        val prefs = ctx.getSharedPreferences(PREF_BRAIN, Context.MODE_PRIVATE)
        val obj = runCatching { JSONObject(prefs.getString(KEY_ALIASES, "{}").orEmpty()) }.getOrDefault(JSONObject())
        obj.put(JoiPolishGrammarCatalog.foldPl(keyNorm), targetVal.trim())
        prefs.edit().putString(KEY_ALIASES, obj.toString()).apply()
        trimBrainIfNeeded(ctx)
    }

    private fun applySavedAliases(ctx: Context, rawInput: String): String {
        val rawJson = ctx.getSharedPreferences(PREF_BRAIN, Context.MODE_PRIVATE).getString(KEY_ALIASES, null) ?: return rawInput
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return rawInput
        var working = " ${JoiPolishGrammarCatalog.foldPl(rawInput)} "
        var replaced = false
        val keys = obj.keys().asSequence().toList().sortedByDescending { it.length }
        for (k in keys) {
            val target = obj.optString(k).trim()
            if (k.isNotBlank() && target.isNotBlank() && working.contains(" $k ")) {
                working = working.replaceFirst(" $k ", " $target ")
                replaced = true
            }
        }
        return if (replaced) working.trim() else rawInput
    }

    private fun trimBrainIfNeeded(ctx: Context) {
        runCatching {
            val prefs = ctx.getSharedPreferences(PREF_BRAIN, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_ALIASES, null) ?: return
            if (raw.toByteArray(Charsets.UTF_8).size <= MAX_BRAIN_BYTES) return
            val obj = JSONObject(raw)
            val keys = obj.keys().asSequence().toList()
            for (k in keys.take(keys.size / 3)) obj.remove(k)
            prefs.edit().putString(KEY_ALIASES, obj.toString()).apply()
        }
    }
}
