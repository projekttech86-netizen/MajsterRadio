package pl.majsterradio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

object JoiAssistant {

    private enum class ListenMode {
        MANUAL_BUTTON,
        HEADSET_TAP,
        BACKGROUND_WAKE_CHECK,
        BACKGROUND_FOLLOW_UP,
        DIALOG_CHOICE_FOLLOW_UP
    }

    private enum class DaySlot(val key: String) {
        MORNING("morning"),
        DAY("day"),
        EVENING("evening")
    }

    private data class CommandOutcome(
        val spokenReply: String,
        val resumeBtPlayback: Boolean = true,
        val expectFollowUpAnswer: Boolean = false
    )

    private data class HabitEntry(
        val kind: String, // "R" = Radio, "P" = Podcast
        val targetName: String,
        val slotKey: String,
        var count: Int,
        var updatedAtMs: Long
    )

    private data class AliasEntry(
        val aliasNorm: String,
        val targetRaw: String,
        var updatedAtMs: Long
    )

    private data class PendingEpisodeSelection(
        val podcast: PodcastPreset,
        val episodes: List<EpisodeItem>,
        val createdAtMs: Long
    )

    private data class DateRangeFilter(
        val startEpochDay: Long,
        val endEpochDay: Long,
        val humanLabel: String,
        val cleanedQueryText: String
    )

    private const val BRAIN_PREFS_NAME = "k2049_joi_brain_v1"
    private const val KEY_BRAIN_JSON = "brain_payload_v1"
    private const val MAX_BRAIN_BYTES = 512 * 1024 // Twardy limit 512 KB
    private const val MAX_ALIASES = 220
    private const val MAX_HABITS_TOTAL = 600

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val sessionRunning = AtomicBoolean(false)
    private val sessionTokenGen = AtomicInteger(0)

    val isSessionActive: Boolean get() = sessionRunning.get()

    @Volatile var isListening: Boolean = false
        private set
    @Volatile var isSpeaking: Boolean = false
        private set
    @Volatile var lastTranscript: String = ""
        private set

    var onStateChanged: (() -> Unit)? = null
    var onTranscriptChanged: ((String) -> Unit)? = null
    var onVisualizerLevel: ((Float, Boolean) -> Unit)? = null
    var onAutoCloseDrawerRequested: (() -> Unit)? = null

    private var appCtx: Context? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady: Boolean = false
    private var pendingUtterance: Pair<String, (() -> Unit)?>? = null

    private var listenTimeoutRunnable: Runnable? = null
    private var speechWatchdogRunnable: Runnable? = null
    private var speakingWaveRunnable: Runnable? = null

    // Niezależny wyłącznik snu sterowany głosem (działa również przy zgaszonym ekranie i w Android Auto)
    private var sleepTimerRunnable: Runnable? = null
    @Volatile private var sleepTimerDeadlineRealtimeMs: Long = 0L

    // Pamięć przed wyciszeniem ("wycisz" -> "odcisz")
    @Volatile private var preMuteGain: Float = 0.85f
    @Volatile private var preMuteSystemVol: Int = -1
    @Volatile private var isMediaMutedByJoi: Boolean = false

    // Stan bieżącego okna nasłuchu
    @Volatile private var manualWindowStartedAtMs: Long = 0L
    @Volatile private var manualSilentRetriesUsed: Int = 0
    @Volatile private var peakRmsInCurrentAttempt: Float = 0f
    @Volatile private var latestPartialText: String = ""

    // Pamięć krótkotrwała rozmowy (Follow-up i kontekst kategorii / listy odcinków z dat)
    @Volatile private var pendingEpisodeSelection: PendingEpisodeSelection? = null
    @Volatile private var lastDiscoveryCategoryId: String = ""
    @Volatile private var lastDiscoveryIsPodcast: Boolean = false
    @Volatile private var lastDiscoveryIndex: Int = 0
    @Volatile private var lastContextTimestampMs: Long = 0L

    // Pamięć długotrwała NLU ("k2049_joi_brain_v1" w RAM, synchronizowana z limitem 512 KB)
    @Volatile private var brainLoaded: Boolean = false
    private val aliasMap = ConcurrentHashMap<String, AliasEntry>()
    private val habitMap = ConcurrentHashMap<String, HabitEntry>()

    private val wakeWordVariants = listOf(
        "joi", "joy", "dzoj", "dzoi", "czoj", "czoi", "zoj", "zoi",
        "choj", "jola", "joe", "dzo", "hej joi", "hej joy", "halo joi"
    )

    private val shortClippedWakeSyllables = setOf(
        "joi", "joy", "dzoj", "dzoi", "czoj", "zoj", "zoi", "oj", "aj", "ej", "hej", "halo", "sluchaj"
    )

    private val directCommandPrefixes = listOf(
        "wlacz ", "odtworz ", "pusc ", "przelacz ", "zmien ", "ustaw ", "daj ",
        "nastepna stacja", "poprzeczna stacja", "poprzednia stacja", "nastepne radio", "poprzednie radio",
        "nastepny odcinek", "poprzedni odcinek", "inny ", "cos innego",
        "zatrzymaj", "stop", "pauza", "wznow", "graj dalej", "kontynuuj",
        "glosniej", "troche glosniej", "duzo glosniej", "ciszej", "scisz", "wycisz", "odcisz", "glosnosc ",
        "przewin ", "cofnij ", "skocz do ", "do przodu", "do tylu", "od poczatku",
        "przyspiesz", "zwolnij", "predkosc ", "dodaj do ulubionych", "ulubione",
        "tryb snu", "wylacznik snu", "ramowka", "co jest grane", "co leci", "zapamietaj ze "
    )

    private val polishMonthRoots = listOf(
        1 to listOf("stycznia", "styczen", "styczniu", "sty"),
        2 to listOf("lutego", "luty", "lutym", "lut"),
        3 to listOf("marca", "marzec", "marcu", "mar"),
        4 to listOf("kwietnia", "kwiecien", "kwietniu", "kwi"),
        5 to listOf("maja", "maj", "maju"),
        6 to listOf("czerwca", "czerwiec", "czerwcu", "cze"),
        7 to listOf("lipca", "lipiec", "lipcu", "lip"),
        8 to listOf("sierpnia", "sierpien", "sierpniu", "sie"),
        9 to listOf("wrzesnia", "wrzesien", "wrzesniu", "wrz"),
        10 to listOf("pazdziernika", "pazdziernik", "pazdzierniku", "paz"),
        11 to listOf("listopada", "listopad", "listopadzie", "lis"),
        12 to listOf("grudnia", "grudzien", "grudniu", "gru")
    )

    private val englishRssMonths = mapOf(
        "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4,
        "may" to 5, "jun" to 6, "jul" to 7, "aug" to 8,
        "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12
    )

    private val polishNumberWords = mapOf(
        "zero" to 0,
        "jeden" to 1, "jedna" to 1, "jednego" to 1, "pierwszy" to 1, "pierwsza" to 1, "pierwszego" to 1, "pierwszej" to 1,
        "dwa" to 2, "dwie" to 2, "dwoch" to 2, "drugi" to 2, "druga" to 2, "drugiego" to 2, "drugiej" to 2,
        "trzy" to 3, "trzech" to 3, "trzeci" to 3, "trzecia" to 3, "trzeciego" to 3, "trzeciej" to 3,
        "cztery" to 4, "czterech" to 4, "czwarty" to 4, "czwarta" to 4, "czwartego" to 4, "czwartej" to 4,
        "piec" to 5, "pieciu" to 5, "piaty" to 5, "piata" to 5, "piatego" to 5, "piatej" to 5,
        "szesc" to 6, "szesciu" to 6, "szosty" to 6, "szosta" to 6, "szostego" to 6, "szostej" to 6,
        "siedem" to 7, "siedmiu" to 7, "siodmy" to 7, "siodma" to 7, "siodmego" to 7, "siodmej" to 7,
        "osiem" to 8, "osmiu" to 8, "osmy" to 8, "osma" to 8, "osmego" to 8, "osmej" to 8,
        "dziewiec" to 9, "dziewieciu" to 9, "dziewiaty" to 9, "dziewiata" to 9, "dziewiatego" to 9, "dziewiatej" to 9,
        "dziesiec" to 10, "dziesieciu" to 10, "dziesiaty" to 10, "dziesiata" to 10, "dziesiatego" to 10, "dziesiatej" to 10,
        "jedenascie" to 11, "jedenastu" to 11, "jedenasty" to 11, "jedenasta" to 11, "jedenastego" to 11,
        "dwanascie" to 12, "dwunastu" to 12, "dwunasty" to 12, "dwunasta" to 12, "dwunastego" to 12,
        "trzynascie" to 13, "trzynastu" to 13, "trzynasty" to 13, "trzynastego" to 13,
        "czternascie" to 14, "czternastu" to 14, "czternasty" to 14, "czternastego" to 14,
        "pietnascie" to 15, "pietnastu" to 15, "pietnasty" to 15, "pietnastego" to 15, "kwadrans" to 15,
        "szesnascie" to 16, "szesnastu" to 16, "szesnasty" to 16, "szesnastego" to 16,
        "siedemnascie" to 17, "siedemnastu" to 17, "siedemnastego" to 17,
        "osiemnascie" to 18, "osiemnastu" to 18, "osiemnastego" to 18,
        "dziewietnascie" to 19, "dziewietnastu" to 19, "dziewietnastego" to 19,
        "dwadziescia" to 20, "dwudziestu" to 20, "dwudziesty" to 20, "dwudziestego" to 20,
        "trzydziesci" to 30, "trzydziestu" to 30, "trzydziesty" to 30, "trzydziestego" to 30,
        "czterdziesci" to 40, "czterdziestu" to 40, "czterdziesty" to 40,
        "piecdziesiat" to 50, "piecdziesieciu" to 50,
        "szescdziesiat" to 60, "siedemdziesiat" to 70, "osiemdziesiat" to 80, "dziewiecdziesiat" to 90,
        "sto" to 100, "dwiescie" to 200, "trzysta" to 300, "czterysta" to 400, "piecset" to 500, "szescset" to 600
    )

    private val phoneticAliasCorrections = listOf(
        "korczyk" to "gorczyk",
        "gornik" to "gorczyk",
        "gurczyk" to "gorczyk",
        "burczyk" to "gorczyk",
        "tok efek" to "tok fm",
        "tok efem" to "tok fm",
        "tok efe" to "tok fm",
        "woks" to "vox",
        "voks" to "vox",
        "boks fm" to "vox fm",
        "er en es" to "rns",
        "erenes" to "rns",
        "zetke" to "radio zet",
        "zetka" to "radio zet",
        "eske" to "radio eska",
        "trzysta piecdziesiat siedem" to "357",
        "350 7" to "357",
        "imponderabilia" to "imponderabilia",
        "kryminatorium" to "kryminatorium",
        "astro faza" to "astrofaza"
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appCtx = app
        ensureBrainLoadedAsync(app)
        ensureTtsInitialized(app)
    }

    // =========================================================================
    // PAMIĘĆ DŁUGOTRWAŁA NLU ("k2049_joi_brain_v1") Z TWARDYM LIMITEM 512 KB
    // =========================================================================

    private fun ensureBrainLoadedAsync(app: Context) {
        if (brainLoaded) return
        brainLoaded = true
        ioScope.launch {
            loadBrainFromPrefs(app)
        }
    }

    @Synchronized
    private fun loadBrainFromPrefs(app: Context) {
        runCatching {
            val prefs = app.getSharedPreferences(BRAIN_PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_BRAIN_JSON, null) ?: return
            val root = JSONObject(raw)

            val aliasesArr = root.optJSONArray("aliases")
            if (aliasesArr != null) {
                for (i in 0 until aliasesArr.length()) {
                    val o = aliasesArr.getJSONObject(i)
                    val a = o.optString("a").trim()
                    val t = o.optString("t").trim()
                    val ts = o.optLong("ts", 0L)
                    if (a.isNotBlank() && t.isNotBlank()) {
                        aliasMap.put(a, AliasEntry(a, t, ts))
                    }
                }
            }

            val habitsArr = root.optJSONArray("habits")
            if (habitsArr != null) {
                for (i in 0 until habitsArr.length()) {
                    val o = habitsArr.getJSONObject(i)
                    val kind = o.optString("k", "R")
                    val name = o.optString("n").trim()
                    val slot = o.optString("s", DaySlot.DAY.key)
                    val cnt = o.optInt("c", 1)
                    val ts = o.optLong("ts", 0L)
                    if (name.isNotBlank()) {
                        val mapKey = "$kind|$slot|${normalizePl(name)}"
                        habitMap.put(mapKey, HabitEntry(kind, name, slot, cnt, ts))
                    }
                }
            }
        }
    }

    private fun saveBrainToPrefsBounded(app: Context) {
        ioScope.launch {
            saveBrainSynchronized(app)
        }
    }

    @Synchronized
    private fun saveBrainSynchronized(app: Context) {
        runCatching {
            var keepAliases = aliasMap.values.sortedByDescending { it.updatedAtMs }.take(MAX_ALIASES)
            var keepHabits = habitMap.values
                .sortedWith(compareByDescending<HabitEntry> { it.count }.thenByDescending { it.updatedAtMs })
                .take(MAX_HABITS_TOTAL)

            var serialized = buildBrainJsonString(keepAliases, keepHabits)
            var byteLen = serialized.toByteArray(Charsets.UTF_8).size

            // Twardy bezpiecznik rozmiaru 512 KB — automatyczne przycinanie najstarszych wpisów
            while (byteLen > MAX_BRAIN_BYTES && (keepHabits.size > 20 || keepAliases.size > 10)) {
                if (keepHabits.size > 20) {
                    keepHabits = keepHabits.take((keepHabits.size * 3) / 4)
                }
                if (keepAliases.size > 10) {
                    keepAliases = keepAliases.take((keepAliases.size * 3) / 4)
                }
                serialized = buildBrainJsonString(keepAliases, keepHabits)
                byteLen = serialized.toByteArray(Charsets.UTF_8).size
            }

            aliasMap.clear()
            for (a in keepAliases) aliasMap.put(a.aliasNorm, a)
            habitMap.clear()
            for (h in keepHabits) habitMap.put("${h.kind}|${h.slotKey}|${normalizePl(h.targetName)}", h)

            app.getSharedPreferences(BRAIN_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_BRAIN_JSON, serialized)
                .apply()
        }
    }

    private fun buildBrainJsonString(aliases: List<AliasEntry>, habits: List<HabitEntry>): String {
        val aArr = JSONArray()
        for (a in aliases) {
            aArr.put(JSONObject().apply {
                put("a", a.aliasNorm)
                put("t", a.targetRaw.take(90))
                put("ts", a.updatedAtMs)
            })
        }
        val hArr = JSONArray()
        for (h in habits) {
            hArr.put(JSONObject().apply {
                put("k", h.kind)
                put("n", h.targetName.take(90))
                put("s", h.slotKey)
                put("c", h.count)
                put("ts", h.updatedAtMs)
            })
        }
        return JSONObject().apply {
            put("v", 1)
            put("aliases", aArr)
            put("habits", hArr)
        }.toString()
    }

    private fun currentDaySlot(): DaySlot {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw"))
        val h = cal.get(Calendar.HOUR_OF_DAY)
        return when {
            h in 5..10 -> DaySlot.MORNING
            h in 11..17 -> DaySlot.DAY
            else -> DaySlot.EVENING
        }
    }

    private fun recordHabitPlay(app: Context, kind: String, targetName: String) {
        if (targetName.isBlank()) return
        val slot = currentDaySlot().key
        val key = "$kind|$slot|${normalizePl(targetName)}"
        val now = System.currentTimeMillis()
        val existing = habitMap.get(key)
        if (existing != null) {
            existing.count = (existing.count + 1).coerceAtMost(99_999)
            existing.updatedAtMs = now
        } else {
            habitMap.put(key, HabitEntry(kind, targetName, slot, 1, now))
        }
        saveBrainToPrefsBounded(app)
    }

    private fun findBestHabitTarget(preferredKind: String?): Pair<String, String>? {
        val slot = currentDaySlot().key
        val all = habitMap.values.filter { preferredKind == null || it.kind == preferredKind }
        if (all.isEmpty()) return null
        val inSlot = all.filter { it.slotKey == slot }
            .maxWithOrNull(compareBy<HabitEntry> { it.count }.thenBy { it.updatedAtMs })
        if (inSlot != null) return inSlot.kind to inSlot.targetName
        val overall = all.maxWithOrNull(compareBy<HabitEntry> { it.count }.thenBy { it.updatedAtMs })
        return overall?.let { it.kind to it.targetName }
    }

    private fun resolveLearnedAliases(normQuery: String): String {
        if (aliasMap.isEmpty() || normQuery.isBlank()) return normQuery
        aliasMap.get(normQuery)?.let { return normalizePl(it.targetRaw) }
        var out = normQuery
        for (entry in aliasMap.values) {
            if (entry.aliasNorm.length >= 3 && (" $out ").contains(" ${entry.aliasNorm} ")) {
                out = (" $out ").replace(" ${entry.aliasNorm} ", " ${normalizePl(entry.targetRaw)} ").trim()
            }
        }
        return out
    }

    // =========================================================================
    // SYNTEZA MOWY TTS, MIKROFON BLUETOOTH I SESJE NASŁUCHU
    // =========================================================================

    private fun ensureTtsInitialized(context: Context) {
        if (tts != null && ttsReady) return
        if (tts != null) return
        val app = context.applicationContext
        mainHandler.post {
            if (tts != null) return@post
            runCatching {
                tts = TextToSpeech(app) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val engine = tts ?: return@TextToSpeech
                        val plLocale = Locale.forLanguageTag("pl-PL")
                        val langRes = engine.setLanguage(plLocale)
                        if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            engine.setLanguage(Locale.getDefault())
                        }
                        engine.setSpeechRate(1.04f)
                        engine.setPitch(0.98f)
                        engine.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        ttsReady = true
                        pendingUtterance?.let { (txt, cb) ->
                            pendingUtterance = null
                            speak(txt, cb)
                        }
                    } else {
                        ttsReady = false
                        tts = null
                    }
                }
            }
        }
    }

    private fun canSpeakOutLoud(ctx: Context?): Boolean {
        if (RadioCommander.ttsMuted) return false
        val c = ctx ?: appCtx ?: return true
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
            am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0
        } catch (_: Throwable) {
            true
        }
    }

    private fun playCueTone(toneType: Int = ToneGenerator.TONE_PROP_BEEP, durationMs: Int = 95) {
        if (RadioCommander.ttsMuted) return
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
            tg.startTone(toneType, durationMs)
            mainHandler.postDelayed({ runCatching { tg.release() } }, (durationMs + 140).toLong())
        }
    }

    private fun prepareBluetoothScoIfNeeded(ctx: Context) {
        if (!RadioCommander.hasBluetoothHeadsetConnected(ctx) || RadioCommander.isCarUiMode(ctx)) return
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val scoDev = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (scoDev != null) {
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    am.setCommunicationDevice(scoDev)
                }
            } else {
                @Suppress("DEPRECATION")
                if (!am.isBluetoothScoOn) {
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                }
            }
        }
    }

    fun startManualListen(context: Context) {
        startManualListen(context, playStartTone = true)
    }

    fun startManualListen(context: Context, playStartTone: Boolean) {
        val app = context.applicationContext
        init(app)
        RadioCommander.init(app)

        val token = sessionTokenGen.incrementAndGet()
        sessionRunning.set(true)
        manualWindowStartedAtMs = SystemClock.elapsedRealtime()
        manualSilentRetriesUsed = 0

        mainHandler.post {
            cancelTimersAndWave()
            runCatching { tts?.stop() }
            isSpeaking = false
            destroyRecognizerOnMain()

            RadioCommander.setAudioDucked(true)
            if (RadioCommander.hasBluetoothHeadsetConnected(app) && !RadioCommander.isCarUiMode(app)) {
                RadioCommander.notifyBtVoiceSessionStarting(app)
                prepareBluetoothScoIfNeeded(app)
            }

            if (playStartTone) playCueTone(ToneGenerator.TONE_PROP_BEEP, 90)
            val hasPendingChoice = isPendingChoiceFresh()
            updateTranscriptUi(
                if (hasPendingChoice) "Podaj numer lub tytuł wybranego odcinka..."
                else "Słucham polecenia (masz ~10 sekund)..."
            )
            val delayMs = if (RadioCommander.hasBluetoothHeadsetConnected(app) && !RadioCommander.isCarUiMode(app)) 240L else 70L
            mainHandler.postDelayed({
                if (sessionTokenGen.get() == token) {
                    val mode = if (hasPendingChoice) ListenMode.DIALOG_CHOICE_FOLLOW_UP else ListenMode.MANUAL_BUTTON
                    startRecognizerInternal(app, mode, token)
                }
            }, delayMs)
        }
    }

    fun triggerHeadsetTouchListen(context: Context) {
        val app = context.applicationContext
        init(app)
        RadioCommander.init(app)

        if (isSessionActive && (isListening || isSpeaking)) {
            cancelActiveSession(app)
            return
        }

        val token = sessionTokenGen.incrementAndGet()
        sessionRunning.set(true)
        manualWindowStartedAtMs = SystemClock.elapsedRealtime()
        manualSilentRetriesUsed = 0

        mainHandler.post {
            cancelTimersAndWave()
            runCatching { tts?.stop() }
            isSpeaking = false
            destroyRecognizerOnMain()

            RadioCommander.setAudioDucked(true)
            prepareBluetoothScoIfNeeded(app)
            playCueTone(ToneGenerator.TONE_PROP_BEEP, 100)
            updateTranscriptUi("Słuchawka BT • Słucham polecenia...")

            mainHandler.postDelayed({
                if (sessionTokenGen.get() == token) {
                    val mode = if (isPendingChoiceFresh()) ListenMode.DIALOG_CHOICE_FOLLOW_UP else ListenMode.HEADSET_TAP
                    startRecognizerInternal(app, mode, token)
                }
            }, 300L)
        }
    }

    fun onBackgroundWakeDetected(context: Context) {
        val app = context.applicationContext
        init(app)
        RadioCommander.init(app)

        if (!sessionRunning.compareAndSet(false, true)) return
        val token = sessionTokenGen.incrementAndGet()

        mainHandler.post {
            cancelTimersAndWave()
            destroyRecognizerOnMain()
            RadioCommander.setAudioDucked(true)
            if (RadioCommander.hasBluetoothHeadsetConnected(app) && !RadioCommander.isCarUiMode(app)) {
                prepareBluetoothScoIfNeeded(app)
            }
            updateGuardBanner("NASŁUCH HASŁA „JOI”...")
            startRecognizerInternal(app, ListenMode.BACKGROUND_WAKE_CHECK, token)
        }
    }

    fun stopListening(context: Context? = null) {
        cancelActiveSession(context)
    }

    fun cancelActiveSession(context: Context? = null) {
        val c = context?.applicationContext ?: appCtx
        sessionTokenGen.incrementAndGet()
        mainHandler.post {
            cancelTimersAndWave()
            runCatching { tts?.stop() }
            destroyRecognizerOnMain()
            isListening = false
            isSpeaking = false
            sessionRunning.set(false)
            onVisualizerLevel?.invoke(0.02f, false)
            if (!isMediaMutedByJoi) {
                RadioCommander.setAudioDucked(false)
            }
            if (c != null && RadioCommander.hasBluetoothHeadsetConnected(c)) {
                RadioCommander.scheduleBluetoothA2dpRestoreIfNeeded(c, resumeIfWasPlaying = true)
            }
            updateGuardBanner(if (VoiceGuardService.guardEnabled) "AKTYWNY • POWIEDZ „JOI”" else "WYŁ. • DYFUZJA 3D")
            onStateChanged?.invoke()
        }
    }

    private fun finishSession(
        context: Context?,
        resumeBtIfWasPlaying: Boolean = true,
        closeDrawer: Boolean = false
    ) {
        val c = context?.applicationContext ?: appCtx
        sessionTokenGen.incrementAndGet()
        mainHandler.post {
            cancelTimersAndWave()
            destroyRecognizerOnMain()
            isListening = false
            isSpeaking = false
            sessionRunning.set(false)
            onVisualizerLevel?.invoke(0.02f, false)
            if (!isMediaMutedByJoi) {
                RadioCommander.setAudioDucked(false)
            } else {
                RadioCommander.player?.volume = 0f
            }
            if (c != null && RadioCommander.hasBluetoothHeadsetConnected(c)) {
                RadioCommander.scheduleBluetoothA2dpRestoreIfNeeded(c, resumeBtIfWasPlaying)
            }
            updateGuardBanner(if (VoiceGuardService.guardEnabled) "AKTYWNY • POWIEDZ „JOI”" else "WYŁ. • DYFUZJA 3D")
            if (closeDrawer) {
                onAutoCloseDrawerRequested?.invoke()
            }
            onStateChanged?.invoke()
        }
    }

    private fun startRecognizerInternal(app: Context, mode: ListenMode, token: Int) {
        if (!SpeechRecognizer.isRecognitionAvailable(app)) {
            updateTranscriptUi("Brak systemowej usługi rozpoznawania mowy Google.")
            finishSession(app)
            return
        }

        destroyRecognizerOnMain()
        peakRmsInCurrentAttempt = 0f
        latestPartialText = ""

        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(app)
        } catch (_: Throwable) {
            finishSession(app)
            return
        }
        speechRecognizer = recognizer
        isListening = true
        onStateChanged?.invoke()

        val maxListenMs = when (mode) {
            ListenMode.MANUAL_BUTTON -> 14_500L
            ListenMode.DIALOG_CHOICE_FOLLOW_UP -> 12_500L
            ListenMode.HEADSET_TAP -> 11_000L
            ListenMode.BACKGROUND_WAKE_CHECK -> 5_800L
            ListenMode.BACKGROUND_FOLLOW_UP -> 10_500L
        }

        val timeoutTask = Runnable {
            if (sessionTokenGen.get() != token) return@Runnable
            val fallbackPartial = latestPartialText.trim()
            destroyRecognizerOnMain()
            isListening = false
            if (fallbackPartial.isNotEmpty()) {
                routeRecognizedCandidates(app, listOf(fallbackPartial), mode, token)
            } else {
                handleSilenceOrNoMatch(app, mode, token)
            }
        }
        listenTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, maxListenMs)

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (sessionTokenGen.get() != token) return
                isListening = true
                onStateChanged?.invoke()
            }

            override fun onBeginningOfSpeech() {
                if (sessionTokenGen.get() != token) return
                peakRmsInCurrentAttempt = peakRmsInCurrentAttempt.coerceAtLeast(4.5f)
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (sessionTokenGen.get() != token) return
                if (rmsdB > peakRmsInCurrentAttempt) peakRmsInCurrentAttempt = rmsdB
                val normLevel = ((rmsdB + 2f) / 12f).coerceIn(0.04f, 1.0f)
                onVisualizerLevel?.invoke(normLevel, false)
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                if (sessionTokenGen.get() != token) return
                onVisualizerLevel?.invoke(0.05f, false)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (sessionTokenGen.get() != token) return
                val part = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (part.isNotBlank()) {
                    latestPartialText = part
                    if (mode != ListenMode.BACKGROUND_WAKE_CHECK) {
                        updateTranscriptUi("„$part...”")
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                if (sessionTokenGen.get() != token) return
                listenTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                val matches = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                destroyRecognizerOnMain()
                isListening = false
                onStateChanged?.invoke()

                val effectiveList = if (matches.isNotEmpty()) matches
                else if (latestPartialText.isNotBlank()) listOf(latestPartialText)
                else emptyList()

                if (effectiveList.isEmpty()) {
                    handleSilenceOrNoMatch(app, mode, token)
                } else {
                    routeRecognizedCandidates(app, effectiveList, mode, token)
                }
            }

            override fun onError(error: Int) {
                if (sessionTokenGen.get() != token) return
                listenTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                val partialFallback = latestPartialText.trim()
                destroyRecognizerOnMain()
                isListening = false
                onStateChanged?.invoke()

                if (partialFallback.isNotEmpty()) {
                    routeRecognizedCandidates(app, listOf(partialFallback), mode, token)
                    return
                }

                val isSilenceError = (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                if (isSilenceError) {
                    handleSilenceOrNoMatch(app, mode, token)
                } else if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY && manualSilentRetriesUsed == 0) {
                    manualSilentRetriesUsed++
                    mainHandler.postDelayed({
                        if (sessionTokenGen.get() == token) startRecognizerInternal(app, mode, token)
                    }, 280L)
                } else {
                    finishSession(app)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val silenceCompleteMs = when (mode) {
            ListenMode.MANUAL_BUTTON, ListenMode.DIALOG_CHOICE_FOLLOW_UP -> 3800L
            ListenMode.HEADSET_TAP, ListenMode.BACKGROUND_FOLLOW_UP -> 3000L
            ListenMode.BACKGROUND_WAKE_CHECK -> 1800L
        }
        val minLengthMs = when (mode) {
            ListenMode.MANUAL_BUTTON -> 9000L
            ListenMode.DIALOG_CHOICE_FOLLOW_UP -> 7500L
            ListenMode.HEADSET_TAP, ListenMode.BACKGROUND_FOLLOW_UP -> 6500L
            ListenMode.BACKGROUND_WAKE_CHECK -> 2500L
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, minLengthMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceCompleteMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, (silenceCompleteMs - 700L).coerceAtLeast(1500L))
        }

        try {
            recognizer.startListening(intent)
        } catch (_: Throwable) {
            finishSession(app)
        }
    }

    private fun handleSilenceOrNoMatch(app: Context, mode: ListenMode, token: Int) {
        if (sessionTokenGen.get() != token) return

        if (mode == ListenMode.MANUAL_BUTTON || mode == ListenMode.DIALOG_CHOICE_FOLLOW_UP) {
            val elapsed = SystemClock.elapsedRealtime() - manualWindowStartedAtMs
            if (elapsed < 8_500L && manualSilentRetriesUsed < 2) {
                manualSilentRetriesUsed++
                updateTranscriptUi(
                    if (mode == ListenMode.DIALOG_CHOICE_FOLLOW_UP) "Podaj numer odcinka (np. pierwszy, drugi)..."
                    else "Nadal słucham... powiedz komendę"
                )
                mainHandler.postDelayed({
                    if (sessionTokenGen.get() == token) {
                        startRecognizerInternal(app, mode, token)
                    }
                }, 120L)
                return
            }
            updateTranscriptUi("Nie usłyszałam polecenia.")
            finishSession(app, closeDrawer = false)
            return
        }

        if (mode == ListenMode.BACKGROUND_WAKE_CHECK) {
            if (peakRmsInCurrentAttempt >= 4.2f) {
                promptWakeGreetingAndListenFollowUp(app, token)
            } else {
                finishSession(app)
            }
            return
        }

        if (mode == ListenMode.BACKGROUND_FOLLOW_UP) {
            speak("Do usług.", onDone = { finishSession(app) })
            return
        }

        finishSession(app)
    }

    private fun promptWakeGreetingAndListenFollowUp(app: Context, token: Int) {
        if (sessionTokenGen.get() != token) return
        updateGuardBanner("JOI SŁUCHA ROZKAZU...")
        updateTranscriptUi("Joi: „Tak? Słucham.”")
        playCueTone(ToneGenerator.TONE_PROP_ACK, 80)

        if (canSpeakOutLoud(app)) {
            speakInternal("Tak? Słucham.", keepSessionAlive = true) {
                if (sessionTokenGen.get() != token) return@speakInternal
                mainHandler.postDelayed({
                    if (sessionTokenGen.get() == token) {
                        val nextMode = if (isPendingChoiceFresh()) ListenMode.DIALOG_CHOICE_FOLLOW_UP else ListenMode.BACKGROUND_FOLLOW_UP
                        startRecognizerInternal(app, nextMode, token)
                    }
                }, 140L)
            }
        } else {
            mainHandler.postDelayed({
                if (sessionTokenGen.get() == token) {
                    val nextMode = if (isPendingChoiceFresh()) ListenMode.DIALOG_CHOICE_FOLLOW_UP else ListenMode.BACKGROUND_FOLLOW_UP
                    startRecognizerInternal(app, nextMode, token)
                }
            }, 180L)
        }
    }

    private fun routeRecognizedCandidates(app: Context, candidates: List<String>, mode: ListenMode, token: Int) {
        if (sessionTokenGen.get() != token) return

        when (mode) {
            ListenMode.BACKGROUND_WAKE_CHECK -> {
                var matchedWakeCandidate: String? = null
                var strippedCommandAfterWake = ""

                for (cand in candidates) {
                    val norm = normalizePl(cand)
                    val wakeCheck = extractWakeWordCommand(norm)
                    if (wakeCheck != null) {
                        matchedWakeCandidate = cand
                        strippedCommandAfterWake = wakeCheck
                        break
                    }
                }

                if (matchedWakeCandidate != null) {
                    if (strippedCommandAfterWake.length >= 2) {
                        updateGuardBanner("JOI WYKONUJE: ${strippedCommandAfterWake.uppercase(Locale.ROOT).take(22)}")
                        executeCommandAsync(
                            app = app,
                            rawCommand = strippedCommandAfterWake,
                            speakFeedback = true,
                            closeDrawerWhenDone = false,
                            originToken = token
                        )
                    } else {
                        promptWakeGreetingAndListenFollowUp(app, token)
                    }
                    return
                }

                val directCmd = candidates.firstOrNull { cand ->
                    val n = normalizePl(cand)
                    directCommandPrefixes.any { pref -> n.startsWith(pref) || n == pref.trim() }
                }
                if (directCmd != null) {
                    updateGuardBanner("JOI WYKONUJE POLECENIE...")
                    executeCommandAsync(
                        app = app,
                        rawCommand = directCmd,
                        speakFeedback = true,
                        closeDrawerWhenDone = false,
                        originToken = token
                    )
                    return
                }

                finishSession(app)
            }

            ListenMode.BACKGROUND_FOLLOW_UP -> {
                val chosen = pickBestSttCandidate(candidates)
                updateTranscriptUi("Rozpoznano: „$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = false,
                    originToken = token
                )
            }

            ListenMode.DIALOG_CHOICE_FOLLOW_UP -> {
                val chosen = pickBestSttCandidate(candidates)
                updateTranscriptUi("Wybór: „$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = true,
                    originToken = token
                )
            }

            ListenMode.HEADSET_TAP -> {
                val chosen = pickBestSttCandidate(candidates)
                updateTranscriptUi("Słuchawka BT: „$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = false,
                    originToken = token
                )
            }

            ListenMode.MANUAL_BUTTON -> {
                val chosen = pickBestSttCandidate(candidates)
                updateTranscriptUi("„$chosen”")
                executeCommandAsync(
                    app = app,
                    rawCommand = chosen,
                    speakFeedback = true,
                    closeDrawerWhenDone = true,
                    originToken = token
                )
            }
        }
    }

    private fun pickBestSttCandidate(candidates: List<String>): String {
        if (candidates.isEmpty()) return ""
        val withVerb = candidates.firstOrNull { c ->
            val n = stripOptionalWakePrefix(c).let { normalizePl(it) }
            directCommandPrefixes.any { p -> n.startsWith(p) }
        }
        return stripOptionalWakePrefix(withVerb ?: candidates.first())
    }

    private fun extractWakeWordCommand(normText: String): String? {
        if (normText.isBlank()) return null
        val words = normText.split(" ").filter { it.isNotBlank() }
        if (words.isEmpty()) return null

        if (words.size == 1 && words.first() in shortClippedWakeSyllables) {
            return ""
        }
        if (words.size == 2 && words.get(0) in setOf("hej", "halo", "ej") &&
            (words.get(1) in shortClippedWakeSyllables || wakeWordVariants.any { words.get(1).startsWith(it) })
        ) {
            return ""
        }

        for (w in wakeWordVariants) {
            if (normText == w) return ""
            if (normText.startsWith("$w ")) {
                return normText.removePrefix("$w ").trim()
            }
            val idx = normText.indexOf(" $w ")
            if (idx >= 0) {
                return normText.substring(idx + w.length + 2).trim()
            }
            if (normText.endsWith(" $w")) {
                return normText.removeSuffix(" $w").trim()
            }
        }

        if (words.first() in setOf("oj", "aj", "ej", "hej", "halo") && words.size >= 2) {
            return words.drop(1).joinToString(" ")
        }

        return null
    }

    private fun stripOptionalWakePrefix(raw: String): String {
        val norm = normalizePl(raw)
        for (w in wakeWordVariants) {
            if (norm.startsWith("$w ")) {
                return norm.removePrefix("$w ").trim().ifBlank { raw.trim() }
            }
        }
        return raw.trim()
    }

    fun handleTextCommand(context: Context, rawText: String): Boolean =
        handleTextCommand(context, rawText, speakFeedback = true)

    fun handleTextCommand(context: Context, rawText: String, speakFeedback: Boolean): Boolean {
        val cleaned = stripOptionalWakePrefix(rawText)
        if (cleaned.isBlank()) return false
        val app = context.applicationContext
        init(app)
        RadioCommander.init(app)
        val token = sessionTokenGen.incrementAndGet()
        sessionRunning.set(true)
        RadioCommander.setAudioDucked(true)
        updateTranscriptUi("Komenda: „$cleaned”")
        executeCommandAsync(
            app = app,
            rawCommand = cleaned,
            speakFeedback = speakFeedback,
            closeDrawerWhenDone = true,
            originToken = token
        )
        return true
    }

    fun speak(text: String) {
        speak(text, null)
    }

    fun speak(text: String, onDone: (() -> Unit)?) {
        val clean = text.trim()
        if (clean.isBlank()) {
            onDone?.invoke()
            return
        }
        val ctx = appCtx
        if (!canSpeakOutLoud(ctx)) {
            onDone?.invoke()
            return
        }
        speakInternal(clean, keepSessionAlive = isSessionActive, onDone = onDone)
    }

    private fun speakInternal(text: String, keepSessionAlive: Boolean, onDone: (() -> Unit)?) {
        val clean = text.trim()
        if (clean.isBlank()) {
            onDone?.invoke()
            return
        }
        val ctx = appCtx
        if (!canSpeakOutLoud(ctx)) {
            onDone?.invoke()
            return
        }

        val completedOnce = AtomicBoolean(false)
        val safeComplete: () -> Unit = {
            if (completedOnce.compareAndSet(false, true)) {
                mainHandler.post {
                    speechWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                    speechWatchdogRunnable = null
                    stopSpeakingWaveAnimation()
                    isSpeaking = false
                    if (!keepSessionAlive && !isMediaMutedByJoi) {
                        RadioCommander.setAudioDucked(false)
                    }
                    onStateChanged?.invoke()
                    onDone?.invoke()
                }
            }
        }

        mainHandler.post {
            speechWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
            val safetyMs = (clean.length * 85L + 2600L).coerceIn(2800L, 22_000L)
            val watchdog = Runnable { safeComplete() }
            speechWatchdogRunnable = watchdog
            mainHandler.postDelayed(watchdog, safetyMs)

            if (ctx != null && (!ttsReady || tts == null)) {
                pendingUtterance = clean to safeComplete
                ensureTtsInitialized(ctx)
                return@post
            }

            val engine = tts
            if (engine == null) {
                safeComplete()
                return@post
            }

            RadioCommander.setAudioDucked(true)
            isSpeaking = true
            startSpeakingWaveAnimation()
            onStateChanged?.invoke()

            val uttId = "JOI_${UUID.randomUUID()}"
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == uttId) safeComplete()
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == uttId) safeComplete()
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId == uttId) safeComplete()
                }
            })

            val params = Bundle().apply {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            val speakResult = runCatching {
                engine.speak(clean, TextToSpeech.QUEUE_FLUSH, params, uttId)
            }.getOrDefault(TextToSpeech.ERROR)

            if (speakResult == TextToSpeech.ERROR) {
                safeComplete()
            }
        }
    }

    private fun executeCommandAsync(
        app: Context,
        rawCommand: String,
        speakFeedback: Boolean,
        closeDrawerWhenDone: Boolean,
        originToken: Int
    ) {
        ioScope.launch {
            val outcome = runCatching {
                parseAndExecuteCommand(app, rawCommand)
            }.getOrElse {
                CommandOutcome("Wystąpił błąd wykonania polecenia.", resumeBtPlayback = true)
            }

            withContext(Dispatchers.Main) {
                updateTranscriptUi(outcome.spokenReply)

                // Jeśli Joi zadaje pytanie (np. wybór odcinka z zakresu dat), po wypowiedzeniu listy otwiera mikrofon automatycznie!
                if (outcome.expectFollowUpAnswer) {
                    val followToken = sessionTokenGen.incrementAndGet()
                    manualWindowStartedAtMs = SystemClock.elapsedRealtime()
                    manualSilentRetriesUsed = 0
                    if (speakFeedback && outcome.spokenReply.isNotBlank() && canSpeakOutLoud(app)) {
                        speakInternal(outcome.spokenReply, keepSessionAlive = true) {
                            if (sessionTokenGen.get() == followToken) {
                                mainHandler.postDelayed({
                                    if (sessionTokenGen.get() == followToken) {
                                        playCueTone(ToneGenerator.TONE_PROP_ACK, 75)
                                        startRecognizerInternal(app, ListenMode.DIALOG_CHOICE_FOLLOW_UP, followToken)
                                    }
                                }, 180L)
                            }
                        }
                    } else {
                        mainHandler.postDelayed({
                            if (sessionTokenGen.get() == followToken) {
                                startRecognizerInternal(app, ListenMode.DIALOG_CHOICE_FOLLOW_UP, followToken)
                            }
                        }, 220L)
                    }
                    return@withContext
                }

                if (speakFeedback && outcome.spokenReply.isNotBlank() && canSpeakOutLoud(app)) {
                    speakInternal(outcome.spokenReply, keepSessionAlive = true) {
                        finishSession(
                            context = app,
                            resumeBtIfWasPlaying = outcome.resumeBtPlayback,
                            closeDrawer = closeDrawerWhenDone
                        )
                    }
                } else {
                    finishSession(
                        context = app,
                        resumeBtIfWasPlaying = outcome.resumeBtPlayback,
                        closeDrawer = closeDrawerWhenDone
                    )
                }
            }
        }
    }

    // =========================================================================
    // NATYWNY SILNIK NLU K-2049 — ROZUMIENIE MOWY POTOCZNEJ, DAT, CZASU I NAWYKÓW
    // =========================================================================

    private fun isPendingChoiceFresh(): Boolean {
        val pending = pendingEpisodeSelection ?: return false
        return (SystemClock.elapsedRealtime() - pending.createdAtMs) <= 95_000L && pending.episodes.isNotEmpty()
    }

    private suspend fun parseAndExecuteCommand(app: Context, rawText: String): CommandOutcome {
        var norm = normalizePl(rawText)
        if (norm.isBlank()) return CommandOutcome("Nie zrozumiałam polecenia.")

        // 0. Jeśli trwa dialog wyboru odcinka (np. po podaniu zakresu dat) — sprawdzamy odpowiedź użytkownika
        if (isPendingChoiceFresh()) {
            val choiceOutcome = tryResolvePendingEpisodeChoice(app, norm)
            if (choiceOutcome != null) return choiceOutcome
        } else {
            pendingEpisodeSelection = null
        }

        // 1. Uczenie własnych aliasów głosowych: „zapamiętaj że [skrót] to [stacja/podcast]”
        val aliasOutcome = tryHandleAliasTrainingCommands(app, norm)
        if (aliasOutcome != null) return aliasOutcome

        // Korekcja fonetyczna i podmiana wyuczonych skrótów użytkownika
        norm = applyPhoneticCorrections(resolveLearnedAliases(norm))
        val normDigits = convertPolishNumberWordsInText(norm)

        // 2. Wyłącznik snu / Tryb snu („ustaw tryb snu na 15 minut”, „wyłącz tryb snu”)
        if (normDigits.contains("tryb snu") || normDigits.contains("wylacznik snu") ||
            normDigits.contains("timer snu") || Regex("(?:uspij|zasnij|wylacz radio|wylacz muzyke|wylacz odtwarzanie)\\s+za\\s+").containsMatchIn(normDigits)
        ) {
            return handleSleepTimerCommand(app, normDigits)
        }

        // 3. Precyzyjne sterowanie głośnością i wyciszaniem (stopniowanie: trochę / standard / dużo / wycisz / odcisz)
        val volumeOutcome = tryHandleVolumeCommand(app, normDigits)
        if (volumeOutcome != null) return volumeOutcome

        // 4. Zatrzymywanie / Pauza
        if (normDigits in setOf("stop", "pauza", "zatrzymaj", "cisza", "wylacz", "zatrzymaj odtwarzanie", "wstrzymaj", "spauzuj")) {
            withContext(Dispatchers.Main) { RadioCommander.pause(app) }
            return CommandOutcome("Zatrzymuję odtwarzanie.", resumeBtPlayback = false)
        }

        // 5. Wznawianie odtwarzania
        if (normDigits in setOf("graj", "wznow", "start", "kontynuuj", "graj dalej", "odtwarzaj", "pusc dalej", "wznow odtwarzanie")) {
            unmuteIfMutedByJoi(app)
            withContext(Dispatchers.Main) { RadioCommander.resume(app) }
            return CommandOutcome("Wznawiam odtwarzanie.", resumeBtPlayback = true)
        }

        // 6. Precyzyjne przewijanie bezwzględne („przewiń do 12 minuty i 30 sekundy”, „od początku”) i względne („przewiń / cofnij o ...”)
        val seekOutcome = tryHandleSeekCommand(normDigits)
        if (seekOutcome != null) return seekOutcome

        // 7. Prędkość odtwarzania podcastu
        if (normDigits.contains("przyspiesz") || normDigits.contains("zwolnij") || normDigits.contains("predkosc") || normDigits.contains("tempo") || normDigits.contains("normalna predkosc")) {
            val targetSpeed = when {
                normDigits.contains("normaln") || normDigits.contains("zwykl") -> 1.0f
                normDigits.contains("2 0") || normDigits.contains("dwa razy") || normDigits.endsWith(" 2") -> 2.0f
                normDigits.contains("1 75") -> 1.75f
                normDigits.contains("poltora") || normDigits.contains("1 5") -> 1.5f
                normDigits.contains("1 25") -> 1.25f
                normDigits.contains("1 15") -> 1.15f
                normDigits.contains("przyspiesz") -> (RadioCommander.playbackSpeed + 0.25f).coerceIn(1.0f, 2.0f)
                normDigits.contains("zwolnij") || normDigits.contains("0 8") -> 0.85f
                else -> 1.0f
            }
            withContext(Dispatchers.Main) { RadioCommander.setPlaybackSpeed(targetSpeed) }
            return CommandOutcome("Ustawiam prędkość na $targetSpeed.")
        }

        // 8. Następny / poprzedni odcinek aktualnie słuchanego podcastu
        if (RadioCommander.isPodcastMode && normDigits.contains("odcinek") &&
            (normDigits.contains("nastepn") || normDigits.contains("kolejn") || normDigits.contains("poprzedn") || normDigits.contains("starsz") || normDigits.contains("wczeniejsz") || normDigits.contains("nowsz"))
        ) {
            return switchAdjacentPodcastEpisode(normDigits)
        }

        // 9. Następna / poprzednia stacja lub „daj inny / zmień na coś innego” z pamięci kontekstu
        if ((normDigits.contains("nastepn") || normDigits.contains("kolejn")) &&
            (normDigits.contains("stacj") || normDigits.contains("radi") || normDigits == "nastepna" || normDigits == "dalej" || normDigits == "przelacz dalej")
        ) {
            withContext(Dispatchers.Main) { RadioCommander.nextRadioPreset(speakConfirm = false) }
            val title = RadioCommander.currentStationTitle
            return CommandOutcome("Przełączam na $title.")
        }
        if (normDigits.contains("poprzedni") && (normDigits.contains("stacj") || normDigits.contains("radi") || normDigits == "poprzednia" || normDigits == "wroc")) {
            withContext(Dispatchers.Main) { RadioCommander.prevRadioPreset(speakConfirm = false) }
            val title = RadioCommander.currentStationTitle
            return CommandOutcome("Wracam do $title.")
        }
        if (normDigits in setOf("inny", "inna", "cos innego", "daj inny", "daj inna", "zmien na inny", "zmien na cos innego", "przelacz na inny", "inny kanal")) {
            return handleContextNextAlternative(app)
        }

        // 10. Zmiana jakości strumienia
        if (normDigits.contains("jakosc") || normDigits.contains("bitrate") || normDigits.contains("strumien hd") || normDigits.contains("lepszy strumien")) {
            val badge = withContext(Dispatchers.Main) { RadioCommander.cycleStreamQuality() }
            return CommandOutcome("Przełączam jakość strumienia na $badge.")
        }

        // 11. Ulubione
        if (normDigits.contains("ulubion") && (normDigits.contains("dodaj") || normDigits.contains("usun") || normDigits.contains("zapisz") || normDigits.contains("zapamietaj"))) {
            val added = withContext(Dispatchers.Main) { RadioCommander.toggleCurrentItemFavorite(app) }
            return if (added) CommandOutcome("Dodano do ulubionych.") else CommandOutcome("Usunięto z ulubionych.")
        }

        // 12. Ramówka EPG / Co jest grane / Kto prowadzi
        if (normDigits.contains("co leci") || normDigits.contains("co jest grane") || normDigits.contains("co to za piosenka") ||
            normDigits.contains("co to za utwor") || normDigits.contains("co to leci") || normDigits.contains("jaka audycja") ||
            normDigits.contains("kto prowadzi") || normDigits.contains("ramowk") || normDigits.contains("co bedzie dalej")
        ) {
            return buildWhatIsPlayingOutcome(normDigits)
        }

        // 13. Wznawianie ostatniego podcastu lub nawyku („włącz to co zwykle / moje radio / mój podcast”)
        if (normDigits.contains("ostatni podcast") || (normDigits.contains("wznow") && normDigits.contains("podcast"))) {
            val ok = withContext(Dispatchers.Main) { RadioCommander.resumeLastPodcast(app, speakConfirm = false) }
            return if (ok) CommandOutcome("Wznawiam ostatnio słuchany podcast.")
            else CommandOutcome("Brak zapisanego podcastu w historii.")
        }

        if (normDigits.contains("to co zwykle") || normDigits.contains("moje radio") || normDigits.contains("moja stacj") ||
            normDigits.contains("moj podcast") || normDigits.contains("moje ulubione")
        ) {
            return playUserHabitTarget(app, normDigits)
        }

        // 14. Nastrój i odkrywanie tematyczne („puść coś spokojnego”, „mam ochotę na rocka”, „jakiś podcast kryminalny”)
        val moodOutcome = tryHandleMoodOrGenreDiscovery(app, normDigits)
        if (moodOutcome != null) return moodOutcome

        // 15. Wyszukiwanie odcinków z zakresu dat („włącz Przemek Górczyk z okresu 1 maja do 15 maja 2026 roku”)
        val dateRangeFilter = extractPolishDateRangeQuery(normDigits)
        if (dateRangeFilter != null) {
            val dateOutcome = searchPodcastEpisodesByDateRange(app, dateRangeFilter)
            if (dateOutcome != null) return dateOutcome
        }

        // 16. Główne dopasowanie stacji i podcastów (przełącz / zmień / włącz / puść + Fuzzy Matching Levenshteina)
        return resolveAndPlayStationOrPodcast(app, normDigits)
    }

    // =========================================================================
    // SZCZEGÓŁOWE MODUŁY WYKONAWCZE SILNIKA NLU K-2049
    // =========================================================================

    private fun tryHandleAliasTrainingCommands(app: Context, norm: String): CommandOutcome? {
        if (norm.contains("wyczysc skroty") || norm.contains("usun wszystkie skroty")) {
            aliasMap.clear()
            saveBrainToPrefsBounded(app)
            return CommandOutcome("Wyczyszczono wszystkie własne skróty głosowe.")
        }

        val removeMatch = Regex("^(?:usun skrot|zapomnij skrot)\\s+(.+)$").find(norm)
        if (removeMatch != null) {
            val key = removeMatch.groupValues.getOrNull(1).orEmpty().trim()
            val removed = aliasMap.remove(key) != null
            saveBrainToPrefsBounded(app)
            return if (removed) CommandOutcome("Usunięto skrót $key.")
            else CommandOutcome("Nie miałam zapisanego skrótu $key.")
        }

        val learnMatch = Regex("^(?:zapamietaj ze|naucz sie ze|ustaw skrot)\\s+(.+?)\\s+(?:to|znaczy|oznacza)\\s+(.+)$").find(norm)
        if (learnMatch != null) {
            val aliasKey = learnMatch.groupValues.getOrNull(1).orEmpty().trim()
            val targetVal = learnMatch.groupValues.getOrNull(2).orEmpty().trim()
            if (aliasKey.length >= 2 && targetVal.length >= 2 && aliasKey != targetVal) {
                aliasMap.put(aliasKey, AliasEntry(aliasKey, targetVal, System.currentTimeMillis()))
                saveBrainToPrefsBounded(app)
                return CommandOutcome("Zapamiętałam: $aliasKey oznacza $targetVal.")
            }
        }
        return null
    }

    private fun handleSleepTimerCommand(app: Context, normDigits: String): CommandOutcome {
        if (normDigits.contains("wylacz tryb snu") || normDigits.contains("anuluj") ||
            normDigits.contains("kasuj") || normDigits.contains("odwolaj") || normDigits.endsWith(" snu wylacz")
        ) {
            mainHandler.post {
                sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
                sleepTimerRunnable = null
                sleepTimerDeadlineRealtimeMs = 0L
            }
            return CommandOutcome("Wyłącznik snu został anulowany.")
        }

        if (normDigits.contains("ile zostalo") || normDigits.contains("sprawdz tryb snu")) {
            val remMs = sleepTimerDeadlineRealtimeMs - SystemClock.elapsedRealtime()
            return if (remMs > 15_000L) {
                val mins = (remMs / 60_000L).coerceAtLeast(1L)
                CommandOutcome("Do wyłączenia odtwarzania pozostało około $mins minut.")
            } else {
                CommandOutcome("Wyłącznik snu nie jest teraz aktywny.")
            }
        }

        val durationMs = parseSpokenDurationMs(normDigits, defaultMinutesIfUnitMissing = 15L)
            .let { if (it <= 0L) 15L * 60_000L else it.coerceIn(60_000L, 8L * 3_600_000L) }

        mainHandler.post {
            sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
            sleepTimerDeadlineRealtimeMs = SystemClock.elapsedRealtime() + durationMs
            val task = Runnable {
                sleepTimerDeadlineRealtimeMs = 0L
                sleepTimerRunnable = null
                RadioCommander.pause(app)
            }
            sleepTimerRunnable = task
            mainHandler.postDelayed(task, durationMs)
        }

        val humanTime = formatDurationForSpeech(durationMs)
        return CommandOutcome("Ustawiam tryb snu na $humanTime.")
    }

    private suspend fun tryHandleVolumeCommand(app: Context, normDigits: String): CommandOutcome? {
        // Wyciszanie całkowite
        if (normDigits in setOf("wycisz", "wycisz dzwiek", "wycisz glos", "wycisz radio", "wycisz calkowicie", "mute", "calkiem cicho", "zero glosu")) {
            withContext(Dispatchers.Main) {
                if (!isMediaMutedByJoi) {
                    preMuteGain = RadioCommander.userGain.coerceIn(0.15f, 1.0f)
                    runCatching {
                        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                        if (am != null) {
                            preMuteSystemVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                        }
                    }
                }
                isMediaMutedByJoi = true
                RadioCommander.player?.volume = 0f
                RadioCommander.notifyUiState(app)
            }
            return CommandOutcome("Wyciszono dźwięk.")
        }

        // Odciszanie
        if (normDigits in setOf("odcisz", "przywroc dzwiek", "przywroc glos", "wlacz dzwiek", "unmute")) {
            unmuteIfMutedByJoi(app, forceRestore = true)
            return CommandOutcome("Przywracam dźwięk.")
        }

        // Konkretny procent głośności („głośność 60”, „ustaw głośność na 40 procent”)
        Regex("(?:glosnosc|ustaw glosnosc|poziom glosnosci).*?(\\d{1,3})").find(normDigits)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { pct ->
            unmuteIfMutedByJoi(app)
            val clamped = pct.coerceIn(5, 100)
            withContext(Dispatchers.Main) { RadioCommander.adjustVolumePercent(clamped) }
            return CommandOutcome("Ustawiam głośność na $clamped procent.")
        }

        if (normDigits.contains("na maksa") || normDigits.contains("maksymalna glosnosc") || normDigits.contains("pelna glosnosc")) {
            unmuteIfMutedByJoi(app)
            withContext(Dispatchers.Main) { RadioCommander.adjustVolumePercent(100) }
            return CommandOutcome("Daję pełną głośność.")
        }

        val wantsLouder = normDigits.contains("glosniej") || normDigits.contains("podglos") ||
            normDigits.contains("za cicho") || normDigits.contains("nie slysze") || normDigits.contains("wiecej glosu")
        val wantsQuieter = normDigits.contains("ciszej") || normDigits.contains("scisz") ||
            normDigits.contains("przycisz") || normDigits.contains("za glosno")

        if (!wantsLouder && !wantsQuieter) return null

        val isSmallStep = normDigits.contains("troche") || normDigits.contains("lekko") ||
            normDigits.contains("odrobine") || normDigits.contains("ciut") || normDigits.contains("minimalnie")
        val isBigStep = normDigits.contains("duzo") || normDigits.contains("znacznie") ||
            normDigits.contains("mocno") || normDigits.contains("bardzo") || normDigits.contains("sporo")

        val stepPct = when {
            isSmallStep -> 7
            isBigStep -> 26
            else -> 15
        }

        unmuteIfMutedByJoi(app)
        val currentPct = (RadioCommander.userGain * 100f).roundToInt()
        val targetPct = if (wantsLouder) {
            (currentPct + stepPct).coerceIn(10, 100)
        } else {
            (currentPct - stepPct).coerceIn(5, 100)
        }

        withContext(Dispatchers.Main) {
            RadioCommander.adjustVolumePercent(targetPct)
        }

        val reply = when {
            wantsLouder && isSmallStep -> "Podgłaśniam odrobinę, na $targetPct procent."
            wantsLouder && isBigStep -> "Daję znacznie głośniej, $targetPct procent."
            wantsLouder -> "Podgłaśniam na $targetPct procent."
            isSmallStep -> "Ściszam trochę, na $targetPct procent."
            isBigStep -> "Ściszam wyraźnie, na $targetPct procent."
            else -> "Ściszam na $targetPct procent."
        }
        return CommandOutcome(reply)
    }

    private fun unmuteIfMutedByJoi(app: Context, forceRestore: Boolean = false) {
        if (!isMediaMutedByJoi && !forceRestore) return
        isMediaMutedByJoi = false
        mainHandler.post {
            runCatching {
                val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am != null && am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                    val maxV = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val targetV = if (preMuteSystemVol > 0) preMuteSystemVol else (maxV / 2).coerceAtLeast(2)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, targetV, 0)
                }
            }
            RadioCommander.setGain(preMuteGain.coerceIn(0.15f, 1.0f))
        }
    }

    private suspend fun tryHandleSeekCommand(normDigits: String): CommandOutcome? {
        if (normDigits == "od poczatku" || normDigits == "pusc od poczatku" || normDigits == "cofnij na poczatek" || normDigits == "przewin na poczatek") {
            withContext(Dispatchers.Main) { RadioCommander.seekToMs(0L) }
            return CommandOutcome("Przewijam odcinek na sam początek.")
        }

        if (normDigits.contains("do polowy") || normDigits.contains("na srodek odcinka")) {
            val dur = withContext(Dispatchers.Main) { RadioCommander.getDurationMs() }
            if (dur > 0L) {
                withContext(Dispatchers.Main) { RadioCommander.seekToMs(dur / 2L) }
                return CommandOutcome("Przewijam do połowy odcinka.")
            }
        }

        if (normDigits.contains("przeskocz reklam") || normDigits.contains("pomin reklam") || normDigits.contains("omin wstep")) {
            withContext(Dispatchers.Main) { RadioCommander.seekRelativeMs(90_000L) }
            return CommandOutcome("Przeskakuję o półtorej minuty do przodu.")
        }

        // Rozróżnienie: BEZWZGLĘDNE („przewiń DO 25 minuty”, „skocz DO 1 godziny 10 minuty”)
        val isAbsoluteSeek = Regex("(?:przewin|skocz|idz|przejdz|ustaw)\\s+(?:do|na)\\s+").containsMatchIn(normDigits) &&
            !normDigits.contains("do przodu") && !normDigits.contains("do tylu")

        if (isAbsoluteSeek) {
            val afterDo = normDigits.substringAfter(" do ", normDigits.substringAfter(" na "))
            val targetMs = parseSpokenDurationMs(afterDo, defaultMinutesIfUnitMissing = 1L)
            if (targetMs >= 0L && (afterDo.contains("sek") || afterDo.contains("min") || afterDo.contains("godz") || Regex("\\d+").containsMatchIn(afterDo))) {
                withContext(Dispatchers.Main) { RadioCommander.seekToMs(targetMs) }
                return CommandOutcome("Przewijam do ${formatDurationForSpeech(targetMs)}.")
            }
        }

        // WZGLĘDNE („przewiń o 5 minut”, „cofnij o 30 sekund”, „cofnij kawałek”)
        val hasSeekTrigger = normDigits.contains("przewin") || normDigits.contains("cofnij") ||
            normDigits.contains("do przodu") || normDigits.contains("do tylu") || normDigits.contains("przeskocz o ")
        if (!hasSeekTrigger) return null

        val backward = normDigits.contains("cofnij") || normDigits.contains("do tylu") || normDigits.contains("wstecz")
        val parsedMs = parseSpokenDurationMs(normDigits, defaultMinutesIfUnitMissing = null)
        val deltaMs = when {
            parsedMs > 0L -> parsedMs
            normDigits.contains("kawalek") || normDigits.contains("chwile") || normDigits.contains("troche") -> 20_000L
            else -> if (backward) 15_000L else 30_000L
        }
        val signedMs = if (backward) -deltaMs else deltaMs
        withContext(Dispatchers.Main) { RadioCommander.seekRelativeMs(signedMs) }
        val human = formatDurationForSpeech(deltaMs)
        return if (backward) CommandOutcome("Cofam o $human.") else CommandOutcome("Przewijam o $human.")
    }

    // =========================================================================
    // ZAKRESY DAT PODCASTÓW + DIALOG WYBORU ODCINKA ("Który wybierasz?")
    // =========================================================================

    private suspend fun tryResolvePendingEpisodeChoice(app: Context, norm: String): CommandOutcome? {
        val pending = pendingEpisodeSelection ?: return null
        if (norm in setOf("anuluj", "zaden", "nic", "nie", "rezygnuje", "wyjdz")) {
            pendingEpisodeSelection = null
            return CommandOutcome("Anulowano wybór odcinka.")
        }

        val normDigits = convertPolishNumberWordsInText(norm)

        // Jeśli użytkownik wydał zupełnie inną wyraźną komendę (np. „włącz Radio ZET”, „ścisz”), przerywamy dialog i przepuszczamy dalej
        if (normDigits.startsWith("wlacz radio") || normDigits.startsWith("przelacz na radio") ||
            normDigits.contains("glosniej") || normDigits.contains("ciszej") || normDigits.contains("scisz") || normDigits == "stop"
        ) {
            pendingEpisodeSelection = null
            return null
        }

        val eps = pending.episodes
        var chosen: EpisodeItem? = null

        if (normDigits.contains("ostatni") || normDigits.contains("najstarszy")) {
            chosen = eps.lastOrNull()
        } else if (normDigits.contains("pierwszy") || normDigits.contains("najnowszy")) {
            chosen = eps.firstOrNull()
        }

        // Wyciągnięcie liczby (np. „2”, „numer 2”, „drugi”, albo „odcinek 615”)
        if (chosen == null) {
            val numberVal = Regex("(\\d{1,4})").find(normDigits)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (numberVal != null) {
                chosen = if (numberVal in 1..eps.size && !normDigits.contains("#")) {
                    eps.getOrNull(numberVal - 1)
                } else {
                    val sNum = numberVal.toString()
                    eps.firstOrNull { ep ->
                        ep.title.contains("#$sNum") || (" ${normalizePl(ep.title)} ").contains(" $sNum ")
                    } ?: eps.getOrNull(numberVal - 1)
                }
            }
        }

        // Dopasowanie rozmyte po słowach tytułu odcinka
        if (chosen == null && normDigits.length >= 3) {
            chosen = eps.maxByOrNull { ep -> tokenFuzzySimilarity(normDigits, normalizePl(ep.title)) }
                ?.takeIf { tokenFuzzySimilarity(normDigits, normalizePl(it.title)) >= 0.42f }
        }

        if (chosen != null) {
            pendingEpisodeSelection = null
            unmuteIfMutedByJoi(app)
            recordHabitPlay(app, "P", pending.podcast.name)
            withContext(Dispatchers.Main) {
                RadioCommander.playPodcastEpisode(pending.podcast, chosen, autoResume = true, speakConfirm = false)
            }
            return CommandOutcome("Włączam wybrany odcinek: ${chosen.title.take(62)}.")
        }

        return null
    }

    private suspend fun searchPodcastEpisodesByDateRange(app: Context, filter: DateRangeFilter): CommandOutcome? {
        val targetQuery = cleanActionVerbsAndTypes(filter.cleanedQueryText)
        val matchedPod = if (targetQuery.isBlank()) {
            RadioCommander.currentPodcastPreset ?: FavoritesAndRecentsStore.getFavoritePodcastsList(app).firstOrNull()
        } else {
            findBestPodcastFuzzy(app, targetQuery, allowOnlineSearch = true)
        } ?: return null

        val allEps = RadioCommander.fetchPodcastEpisodesList(matchedPod, maxCount = 220)
        if (allEps.isEmpty()) {
            return CommandOutcome("Nie udało się pobrać listy odcinków podcastu ${matchedPod.name}.")
        }

        val matchingEps = allEps.filter { ep ->
            val epDay = parseEpisodePubDateToEpochDay(ep.pubDate)
            epDay != null && epDay >= filter.startEpochDay && epDay <= filter.endEpochDay
        }

        if (matchingEps.isEmpty()) {
            return CommandOutcome("W podcaście ${matchedPod.name} nie znalazłam odcinków z okresu ${filter.humanLabel}.")
        }

        if (matchingEps.size == 1) {
            val single = matchingEps.first()
            unmuteIfMutedByJoi(app)
            recordHabitPlay(app, "P", matchedPod.name)
            withContext(Dispatchers.Main) {
                RadioCommander.playPodcastEpisode(matchedPod, single, autoResume = true, speakConfirm = false)
            }
            return CommandOutcome("Znalazłam 1 odcinek ${matchedPod.name} z tego okresu i od razu go włączam: ${single.title.take(65)}.")
        }

        val shownEps = matchingEps.take(6)
        pendingEpisodeSelection = PendingEpisodeSelection(
            podcast = matchedPod,
            episodes = shownEps,
            createdAtMs = SystemClock.elapsedRealtime()
        )

        val listingSpeech = buildString {
            val total = matchingEps.size
            append("Znalazłam $total ${polishEpisodesWord(total)} podcastu ${matchedPod.name}. ")
            shownEps.forEachIndexed { idx, ep ->
                val choiceNum = idx + 1
                val epHashNum = extractEpisodeNumberBadge(ep.title)
                val shortTitle = shortenEpisodeTitleForSpeech(ep.title, matchedPod.name)
                append("Numer $choiceNum")
                if (epHashNum.isNotBlank()) append(", odcinek $epHashNum")
                append(": $shortTitle. ")
            }
            append("Który wybierasz?")
        }

        return CommandOutcome(
            spokenReply = listingSpeech,
            resumeBtPlayback = false,
            expectFollowUpAnswer = true
        )
    }

    private fun polishEpisodesWord(n: Int): String = when {
        n == 1 -> "odcinek"
        n % 10 in 2..4 && (n % 100 < 12 || n % 100 > 14) -> "odcinki"
        else -> "odcinków"
    }

    private fun extractEpisodeNumberBadge(title: String): String {
        Regex("#\\s*(\\d{1,4})").find(title)?.groupValues?.getOrNull(1)?.let { return it }
        Regex("(?:odc\\.?|odcinek)\\s*(\\d{1,4})", RegexOption.IGNORE_CASE).find(title)?.groupValues?.getOrNull(1)?.let { return it }
        return ""
    }

    private fun shortenEpisodeTitleForSpeech(title: String, podcastName: String): String {
        return title
            .replace(podcastName, "", ignoreCase = true)
            .replace(Regex("#\\s*\\d{1,4}"), "")
            .replace(Regex("\\s+"), " ")
            .trim(' ', '-', '|', ':', '•')
            .take(54)
            .ifBlank { title.take(48) }
    }

    private fun extractPolishDateRangeQuery(normDigits: String): DateRangeFilter? {
        val currentYear = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).get(Calendar.YEAR)

        // Wariant A: „(z okresu / od) 1 maja (2026) do 15 maja (2026) (roku)” lub „od 1 do 15 maja 2026”
        val rangeRegexFull = Regex("(?:z okresu\\s+|w okresie\\s+)?(?:od\\s+)?(\\d{1,2})\\s*([a-z]{3,13})?\\s*(\\d{4})?\\s*(?:roku\\s*)?(?:do|az do)\\s+(\\d{1,2})\\s+([a-z]{3,13})\\s*(\\d{4})?(?:\\s*roku)?")
        val mFull = rangeRegexFull.find(normDigits)
        if (mFull != null) {
            val d1 = mFull.groupValues.getOrNull(1)?.toIntOrNull() ?: return null
            val m1Word = mFull.groupValues.getOrNull(2).orEmpty()
            val y1Opt = mFull.groupValues.getOrNull(3)?.toIntOrNull()
            val d2 = mFull.groupValues.getOrNull(4)?.toIntOrNull() ?: return null
            val m2Word = mFull.groupValues.getOrNull(5).orEmpty()
            val y2Opt = mFull.groupValues.getOrNull(6)?.toIntOrNull()

            val month2 = matchPolishMonthNumber(m2Word)
            val month1 = if (m1Word.isNotBlank()) matchPolishMonthNumber(m1Word) else month2
            if (month1 != null && month2 != null) {
                val year2 = y2Opt ?: y1Opt ?: currentYear
                val year1 = y1Opt ?: year2
                val startDay = toEpochDaySafe(year1, month1, d1)
                val endDay = toEpochDaySafe(year2, month2, d2)
                val lo = min(startDay, endDay)
                val hi = max(startDay, endDay)
                val cleaned = normDigits.removeRange(mFull.range).replace("z okresu", "").trim()
                return DateRangeFilter(lo, hi, "$d1.$month1.$year1 – $d2.$month2.$year2", cleaned)
            }
        }

        // Wariant B: cały miesiąc („z maja 2026”, „w maju 2025”)
        val monthOnlyRegex = Regex("(?:z|w|ze)\\s+([a-z]{3,13})\\s*(\\d{4})?(?:\\s*roku)?")
        for (match in monthOnlyRegex.findAll(normDigits)) {
            val mWord = match.groupValues.getOrNull(1).orEmpty()
            val mNum = matchPolishMonthNumber(mWord) ?: continue
            val yr = match.groupValues.getOrNull(2)?.toIntOrNull() ?: currentYear
            val startDay = toEpochDaySafe(yr, mNum, 1)
            val endDay = toEpochDaySafe(yr, mNum, 31)
            val cleaned = normDigits.removeRange(match.range).trim()
            return DateRangeFilter(startDay, endDay, "$mWord $yr", cleaned)
        }

        return null
    }

    private fun matchPolishMonthNumber(word: String): Int? {
        if (word.isBlank()) return null
        for ((num, variants) in polishMonthRoots) {
            if (variants.any { word == it || (it.length >= 4 && word.startsWith(it)) }) return num
        }
        return null
    }

    private fun toEpochDaySafe(year: Int, month1Based: Int, day: Int): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            val safeYear = year.coerceIn(2005, 2040)
            val safeMonth = (month1Based - 1).coerceIn(0, 11)
            set(Calendar.YEAR, safeYear)
            set(Calendar.MONTH, safeMonth)
            val maxDay = getActualMaximum(Calendar.DAY_OF_MONTH)
            set(Calendar.DAY_OF_MONTH, day.coerceIn(1, maxDay))
        }
        return cal.timeInMillis / 86_400_000L
    }

    private fun parseEpisodePubDateToEpochDay(rawPubDate: String): Long? {
        if (rawPubDate.isBlank()) return null
        val low = rawPubDate.lowercase(Locale.ROOT).trim()

        // 1. Format RFC-822 z kanałów RSS (np. "Mon, 12 May 2026 06:00")
        val rfcMatch = Regex("(\\d{1,2})\\s+([a-z]{3})[a-z]*\\s+(\\d{4})").find(low)
        if (rfcMatch != null) {
            val d = rfcMatch.groupValues.getOrNull(1)?.toIntOrNull()
            val mStr = rfcMatch.groupValues.getOrNull(2).orEmpty()
            val y = rfcMatch.groupValues.getOrNull(3)?.toIntOrNull()
            val m = englishRssMonths.get(mStr)
            if (d != null && m != null && y != null) {
                return toEpochDaySafe(y, m, d)
            }
        }

        // 2. Format ISO-8601 (np. "2026-05-12")
        val isoMatch = Regex("(\\d{4})-(\\d{2})-(\\d{2})").find(low)
        if (isoMatch != null) {
            val y = isoMatch.groupValues.getOrNull(1)?.toIntOrNull()
            val m = isoMatch.groupValues.getOrNull(2)?.toIntOrNull()
            val d = isoMatch.groupValues.getOrNull(3)?.toIntOrNull()
            if (y != null && m != null && d != null) {
                return toEpochDaySafe(y, m, d)
            }
        }

        // 3. Format kropkowy (np. "12.05.2026")
        val dotMatch = Regex("(\\d{1,2})\\.(\\d{1,2})\\.(\\d{4})").find(low)
        if (dotMatch != null) {
            val d = dotMatch.groupValues.getOrNull(1)?.toIntOrNull()
            val m = dotMatch.groupValues.getOrNull(2)?.toIntOrNull()
            val y = dotMatch.groupValues.getOrNull(3)?.toIntOrNull()
            if (d != null && m != null && y != null) {
                return toEpochDaySafe(y, m, d)
            }
        }

        return null
    }

    // =========================================================================
    // RAMÓWKA, NASTRÓJ, NAWYKI I DOPASOWANIE ROZMYTE (FUZZY MATCHING)
    // =========================================================================

    private fun buildWhatIsPlayingOutcome(normDigits: String): CommandOutcome {
        if (RadioCommander.isPodcastMode) {
            val pod = RadioCommander.currentPodcastPreset?.name.orEmpty()
            val ep = RadioCommander.currentEpisode?.title.orEmpty()
            val remMin = ((RadioCommander.getDurationMs() - RadioCommander.getPositionMs()).coerceAtLeast(0L) / 60_000L)
            val tail = if (remMin > 0L) " Pozostało około $remMin minut." else ""
            return CommandOutcome("Słuchasz podcastu $pod, odcinek: ${ep.take(68)}.$tail")
        }

        val st = RadioCommander.currentStationTitle
        val rds = RadioCommander.liveRdsTrack.removePrefix("NA ŻYWO:").trim()
        val epgCard = RadioCommander.getCurrentRadioEpgCard()

        if (normDigits.contains("ramowk") || normDigits.contains("jaka audycja") || normDigits.contains("kto prowadzi") || normDigits.contains("co bedzie dalej")) {
            val lines = epgCard.lines()
            val nowLine = lines.firstOrNull { it.contains("TERAZ") }?.substringAfter(":")?.trim().orEmpty()
            val nextLine = lines.firstOrNull { it.contains("NASTĘPNIE") }?.substringAfter(":")?.trim().orEmpty()
            if (nowLine.isNotBlank()) {
                val nextPart = if (nextLine.isNotBlank()) " Następnie: $nextLine." else ""
                return CommandOutcome("Na antenie $st trwa audycja: $nowLine.$nextPart")
            }
        }

        return if (rds.isNotBlank() && !rds.equals(st, ignoreCase = true)) {
            CommandOutcome("Na antenie $st teraz: $rds.")
        } else {
            CommandOutcome("Słuchasz stacji $st na żywo.")
        }
    }

    private suspend fun switchAdjacentPodcastEpisode(normDigits: String): CommandOutcome {
        val pod = RadioCommander.currentPodcastPreset ?: return CommandOutcome("Teraz nie jest włączony żaden podcast.")
        val curEp = RadioCommander.currentEpisode
        val eps = RadioCommander.fetchPodcastEpisodesList(pod, maxCount = 80)
        if (eps.isEmpty()) return CommandOutcome("Brak innych odcinków na liście.")
        val curIdx = if (curEp != null) eps.indexOfFirst { it.audioUrl == curEp.audioUrl } else 0
        val safeCur = if (curIdx < 0) 0 else curIdx

        // W RSS indeks 0 to najnowszy odcinek, wyższe indeksy to starsze odcinki
        val goNewer = normDigits.contains("nowsz")
        val targetIdx = if (goNewer) (safeCur - 1).coerceAtLeast(0) else (safeCur + 1).coerceAtMost(eps.size - 1)
        val chosen = eps.get(targetIdx)
        withContext(Dispatchers.Main) {
            RadioCommander.playPodcastEpisode(pod, chosen, autoResume = true, speakConfirm = false)
        }
        return CommandOutcome("Przełączam na odcinek: ${chosen.title.take(60)}.")
    }

    private suspend fun handleContextNextAlternative(app: Context): CommandOutcome {
        val freshCtx = (SystemClock.elapsedRealtime() - lastContextTimestampMs) <= 180_000L && lastDiscoveryCategoryId.isNotBlank()
        if (freshCtx) {
            lastDiscoveryIndex++
            lastContextTimestampMs = SystemClock.elapsedRealtime()
            if (lastDiscoveryIsPodcast) {
                val list = OnlineCatalogRepository.getPodcastsForCategory(app, lastDiscoveryCategoryId)
                if (list.isNotEmpty()) {
                    val pod = list.get(lastDiscoveryIndex % list.size)
                    val eps = RadioCommander.fetchPodcastEpisodesList(pod, maxCount = 30)
                    if (eps.isNotEmpty()) {
                        unmuteIfMutedByJoi(app)
                        recordHabitPlay(app, "P", pod.name)
                        withContext(Dispatchers.Main) {
                            RadioCommander.playPodcastEpisode(pod, eps.first(), autoResume = true, speakConfirm = false)
                        }
                        return CommandOutcome("Zmieniam na podcast ${pod.name}.")
                    }
                }
            } else {
                val list = OnlineCatalogRepository.getRadiosForCategory(app, lastDiscoveryCategoryId)
                if (list.isNotEmpty()) {
                    val hit = list.get(lastDiscoveryIndex % list.size)
                    return playOnlineRadioHitHelper(app, hit, "Przełączam na ${hit.name}.")
                }
            }
        }

        withContext(Dispatchers.Main) { RadioCommander.nextRadioPreset(speakConfirm = false) }
        return CommandOutcome("Przełączam na ${RadioCommander.currentStationTitle}.")
    }

    private suspend fun playUserHabitTarget(app: Context, normDigits: String): CommandOutcome {
        val preferredKind = when {
            normDigits.contains("podcast") -> "P"
            normDigits.contains("radio") || normDigits.contains("stacj") -> "R"
            else -> null
        }
        val best = findBestHabitTarget(preferredKind)
        if (best != null) {
            val (kind, name) = best
            if (kind == "P") {
                val pod = findBestPodcastFuzzy(app, normalizePl(name), allowOnlineSearch = true)
                if (pod != null) {
                    val eps = RadioCommander.fetchPodcastEpisodesList(pod, maxCount = 30)
                    if (eps.isNotEmpty()) {
                        unmuteIfMutedByJoi(app)
                        recordHabitPlay(app, "P", pod.name)
                        withContext(Dispatchers.Main) {
                            RadioCommander.playPodcastEpisode(pod, eps.first(), autoResume = true, speakConfirm = false)
                        }
                        return CommandOutcome("Włączam Twój ulubiony podcast o tej porze: ${pod.name}.")
                    }
                }
            } else {
                return resolveAndPlayStationOrPodcast(app, normalizePl(name))
            }
        }

        // Fallback do pierwszych pozycji z Ulubionych
        if (preferredKind == "P") {
            val favPod = FavoritesAndRecentsStore.getFavoritePodcastsList(app).firstOrNull() ?: Catalog.podcasts.first()
            val eps = RadioCommander.fetchPodcastEpisodesList(favPod, maxCount = 30)
            if (eps.isNotEmpty()) {
                unmuteIfMutedByJoi(app)
                recordHabitPlay(app, "P", favPod.name)
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastEpisode(favPod, eps.first(), autoResume = true, speakConfirm = false)
                }
                return CommandOutcome("Włączam ulubiony podcast ${favPod.name}.")
            }
        }
        val favRadio = FavoritesAndRecentsStore.getFavoriteRadios(app).firstOrNull()
        if (favRadio != null) {
            return resolveAndPlayStationOrPodcast(app, normalizePl(favRadio.name))
        }
        withContext(Dispatchers.Main) { RadioCommander.playRadioPreset(Catalog.radios.first(), speakConfirm = false) }
        return CommandOutcome("Włączam ${Catalog.radios.first().name}.")
    }

    private suspend fun tryHandleMoodOrGenreDiscovery(app: Context, normDigits: String): CommandOutcome? {
        val isGenericDiscovery = normDigits.contains("cos ") || normDigits.contains("jakies ") ||
            normDigits.contains("jakis ") || normDigits.contains("mam ochote na ") ||
            normDigits.contains("do jazdy") || normDigits.contains("na droge") || normDigits.contains("do snu")

        if (!isGenericDiscovery) return null

        val wantsPodcast = normDigits.contains("podcast") || normDigits.contains("posluchac o ") || normDigits.contains("rozmow")
        if (wantsPodcast) {
            val catId = when {
                normDigits.contains("krymin") || normDigits.contains("zbrodn") -> "p_crime"
                normDigits.contains("nauk") || normDigits.contains("kosmos") || normDigits.contains("technolog") -> "p_science_tech"
                normDigits.contains("histori") || normDigits.contains("wojn") -> "p_history"
                normDigits.contains("swiat") || normDigits.contains("geopolit") || normDigits.contains("polityk") -> "p_geopolitics"
                normDigits.contains("biznes") || normDigits.contains("finans") || normDigits.contains("gospodar") -> "p_business"
                normDigits.contains("motoryzac") || normDigits.contains("sport") || normDigits.contains("podroz") -> "p_moto_sport"
                else -> "p_talks"
            }
            val pods = OnlineCatalogRepository.getPodcastsForCategory(app, catId)
            if (pods.isNotEmpty()) {
                lastDiscoveryCategoryId = catId
                lastDiscoveryIsPodcast = true
                lastDiscoveryIndex = 0
                lastContextTimestampMs = SystemClock.elapsedRealtime()
                val chosen = pods.first()
                val eps = RadioCommander.fetchPodcastEpisodesList(chosen, maxCount = 30)
                if (eps.isNotEmpty()) {
                    unmuteIfMutedByJoi(app)
                    recordHabitPlay(app, "P", chosen.name)
                    withContext(Dispatchers.Main) {
                        RadioCommander.playPodcastEpisode(chosen, eps.first(), autoResume = true, speakConfirm = false)
                    }
                    return CommandOutcome("Polecam podcast ${chosen.name}.")
                }
            }
        } else {
            val catId = when {
                normDigits.contains("spokojn") || normDigits.contains("relaks") || normDigits.contains("chill") || normDigits.contains("jazz") || normDigits.contains("do snu") -> "r_chill_jazz"
                normDigits.contains("rock") || normDigits.contains("gitar") || normDigits.contains("mocn") -> "r_rock"
                normDigits.contains("klasyk") || normDigits.contains("lata 80") || normDigits.contains("lata 90") || normDigits.contains("stare") -> "r_80s90s"
                normDigits.contains("wiadomosc") || normDigits.contains("informacj") || normDigits.contains("publicyst") -> "r_news"
                normDigits.contains("taneczn") || normDigits.contains("energetycz") || normDigits.contains("imprez") || normDigits.contains("do jazdy") -> "r_pop_dance"
                else -> "r_top_pl"
            }
            val stations = OnlineCatalogRepository.getRadiosForCategory(app, catId)
            if (stations.isNotEmpty()) {
                lastDiscoveryCategoryId = catId
                lastDiscoveryIsPodcast = false
                lastDiscoveryIndex = 0
                lastContextTimestampMs = SystemClock.elapsedRealtime()
                val hit = stations.first()
                return playOnlineRadioHitHelper(app, hit, "Włączam klimatyczną stację: ${hit.name}.")
            }
        }
        return null
    }

    private suspend fun resolveAndPlayStationOrPodcast(app: Context, normDigits: String): CommandOutcome {
        val wantsPodcastExplicitly = normDigits.contains("podcast") || normDigits.contains("odcinek") || normDigits.contains("audycj")
        val wantsRadioExplicitly = (normDigits.contains("radio") || normDigits.contains("stacj") || normDigits.contains("fm")) && !normDigits.contains("radio naukowe")
        val episodeNumberMatch = Regex("(?:odcinek|odc|nr|numer)\\s*(\\d{1,4})").find(normDigits)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("\\s+(\\d{2,4})$").find(normDigits)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it != 357 && it != 103 }

        val targetWithoutType = cleanActionVerbsAndTypes(normDigits)
            .replace(Regex("(?:odcinek|odc|nr|numer)\\s*\\d{1,4}"), "")
            .let { base ->
                if (episodeNumberMatch != null && episodeNumberMatch != 357) base.replace(Regex("\\b$episodeNumberMatch\\b"), "").trim()
                else base.trim()
            }
            .ifBlank { normDigits }

        // A. Sprawdzenie podcastów (dokładne + rozmyte Fuzzy Matching Levenshteina)
        if (!wantsRadioExplicitly || wantsPodcastExplicitly || episodeNumberMatch != null) {
            val matchedPod = findBestPodcastFuzzy(app, targetWithoutType, allowOnlineSearch = wantsPodcastExplicitly)
            if (matchedPod != null) {
                val eps = RadioCommander.fetchPodcastEpisodesList(matchedPod, maxCount = 120)
                if (eps.isNotEmpty()) {
                    val chosenEp = if (episodeNumberMatch != null) {
                        val numStr = episodeNumberMatch.toString()
                        eps.firstOrNull {
                            it.title.contains("#$numStr") || (" ${normalizePl(it.title)} ").contains(" $numStr ") || it.title.startsWith(numStr)
                        } ?: eps.getOrNull((episodeNumberMatch - 1).coerceAtLeast(0)) ?: eps.first()
                    } else {
                        eps.first()
                    }
                    unmuteIfMutedByJoi(app)
                    recordHabitPlay(app, "P", matchedPod.name)
                    withContext(Dispatchers.Main) {
                        RadioCommander.playPodcastEpisode(matchedPod, chosenEp, autoResume = true, speakConfirm = false)
                    }
                    return if (episodeNumberMatch != null) {
                        CommandOutcome("Włączam ${matchedPod.name}, ${chosenEp.title.take(55)}.")
                    } else {
                        CommandOutcome("Włączam podcast ${matchedPod.name}.")
                    }
                }
            }
        }

        // B. Sprawdzenie głównych stacji z katalogu (dokładne + rozmyte Fuzzy Matching)
        if (!wantsPodcastExplicitly) {
            val bestPreset = findBestCatalogRadioFuzzy(targetWithoutType, normDigits)
            if (bestPreset != null) {
                unmuteIfMutedByJoi(app)
                recordHabitPlay(app, "R", bestPreset.name)
                withContext(Dispatchers.Main) {
                    RadioCommander.playRadioPreset(bestPreset, speakConfirm = false)
                }
                return CommandOutcome("Przełączam na ${bestPreset.name}.")
            }

            // C. Znane stacje z pamięci podręcznej i Ulubionych (rozmyte dopasowanie)
            val knownRadios = OnlineCatalogRepository.getAllKnownRadiosMerged(app)
            val bestKnown = knownRadios
                .map { it to stationSimilarityScore(targetWithoutType, it.name) }
                .maxByOrNull { it.second }
                ?.takeIf { it.second >= 0.76f }
                ?.first

            if (bestKnown != null) {
                return playOnlineRadioHitHelper(app, bestKnown, "Włączam stację ${bestKnown.name}.")
            }

            // D. Wyszukiwanie na żywo w Radio-Browser PL
            val onlineRadioHits = RadioCommander.searchRadioBrowserStations(targetWithoutType, limit = 6)
            if (onlineRadioHits.isNotEmpty()) {
                val bestRadio = onlineRadioHits.first()
                return playOnlineRadioHitHelper(app, bestRadio, "Włączam stację ${bestRadio.name}.")
            }
        }

        // E. Ostateczny fallback: sprawdzenie w polskich podcastach iTunes PL
        val onlinePods = OnlineCatalogRepository.searchItunesPodcastsOnline(targetWithoutType, limit = 5, strictPolishOnly = true)
        if (onlinePods.isNotEmpty()) {
            val pod = onlinePods.first()
            val eps = RadioCommander.fetchPodcastEpisodesList(pod, maxCount = 35)
            if (eps.isNotEmpty()) {
                unmuteIfMutedByJoi(app)
                recordHabitPlay(app, "P", pod.name)
                withContext(Dispatchers.Main) {
                    RadioCommander.playPodcastEpisode(pod, eps.first(), autoResume = true, speakConfirm = false)
                }
                return CommandOutcome("Włączam podcast ${pod.name}.")
            }
        }

        return CommandOutcome("Nie znalazłam stacji ani podcastu o nazwie $targetWithoutType.")
    }

    private suspend fun playOnlineRadioHitHelper(app: Context, hit: OnlineRadioHit, spokenMsg: String): CommandOutcome {
        val catPreset = Catalog.radios.firstOrNull { normalizePl(it.name) == normalizePl(hit.name) }
        unmuteIfMutedByJoi(app)
        recordHabitPlay(app, "R", hit.name)
        if (catPreset != null) {
            withContext(Dispatchers.Main) {
                RadioCommander.playRadioPreset(catPreset, speakConfirm = false)
            }
            return CommandOutcome(spokenMsg)
        }
        val prepared = RadioCommander.prepareOnlineRadioStateForAuto(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl)
        withContext(Dispatchers.Main) {
            val exo = RadioCommander.ensurePlayer(app)
            exo.setMediaItem(prepared)
            exo.prepare()
            exo.play()
            RadioCommander.notifyUiState(app)
        }
        return CommandOutcome(spokenMsg)
    }

    // =========================================================================
    // NARZĘDZIA NLU: PARSER LICZB, CZASU, KOREKCJA FONETYCZNA I LEVENSHTEIN
    // =========================================================================

    private fun cleanActionVerbsAndTypes(norm: String): String {
        return norm
            .replace(Regex("^(?:prosze\\s+)?(?:przelacz|zmien|wlacz|odtworz|pusc|posluchaj|zagraj|daj|ustaw|znajdz|szukaj|poprosze|chce)(?:\\s+mi|\\s+teraz)?(?:\\s+na)?\\s+"), "")
            .replace(Regex("^(?:podcast|radio|stacje|stacja|kanal|audycje)\\s+"), "")
            .replace("najnowszy odcinek", "")
            .replace("ostatni odcinek", "")
            .trim()
    }

    private fun applyPhoneticCorrections(norm: String): String {
        var s = " $norm "
        for ((wrong, right) in phoneticAliasCorrections) {
            if (s.contains(" $wrong ")) {
                s = s.replace(" $wrong ", " $right ")
            }
        }
        return s.trim().replace(Regex("\\s+"), " ")
    }

    private fun convertPolishNumberWordsInText(norm: String): String {
        if (norm.isBlank()) return norm
        val tokens = norm.split(" ").filter { it.isNotBlank() }
        if (tokens.isEmpty()) return norm
        val out = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val w = tokens.get(i)
            val v1 = polishNumberWords.get(w)
            if (v1 != null) {
                var sum = v1
                var consumed = 1
                while (i + consumed < tokens.size) {
                    val vNext = polishNumberWords.get(tokens.get(i + consumed)) ?: break
                    // Łączenie setek + dziesiątek + jedności (np. "trzysta piecdziesiat siedem" -> 357)
                    if ((sum >= 100 && vNext < 100) || (sum in 20..90 && sum % 10 == 0 && vNext in 1..9)) {
                        sum += vNext
                        consumed++
                    } else {
                        break
                    }
                }
                out.add(sum.toString())
                i += consumed
            } else {
                out.add(w)
                i++
            }
        }
        return out.joinToString(" ")
    }

    private fun parseSpokenDurationMs(normDigits: String, defaultMinutesIfUnitMissing: Long?): Long {
        var totalMs = 0L
        var matchedAnyUnit = false

        if (normDigits.contains("poltorej godziny")) {
            totalMs += 90L * 60_000L
            matchedAnyUnit = true
        } else if (normDigits.contains("pol godziny")) {
            totalMs += 30L * 60_000L
            matchedAnyUnit = true
        }

        if (normDigits.contains("poltorej minuty")) {
            totalMs += 90_000L
            matchedAnyUnit = true
        } else if (normDigits.contains("pol minuty")) {
            totalMs += 30_000L
            matchedAnyUnit = true
        }

        Regex("(\\d{1,3})\\s*(?:godz|h\\b)").findAll(normDigits).forEach { m ->
            m.groupValues.getOrNull(1)?.toLongOrNull()?.let { h ->
                totalMs += h * 3_600_000L
                matchedAnyUnit = true
            }
        }
        if (!matchedAnyUnit && Regex("\\bgodzine\\b").containsMatchIn(normDigits)) {
            totalMs += 3_600_000L
            matchedAnyUnit = true
        }

        Regex("(\\d{1,4})\\s*(?:min|m\\b)").findAll(normDigits).forEach { m ->
            m.groupValues.getOrNull(1)?.toLongOrNull()?.let { mins ->
                totalMs += mins * 60_000L
                matchedAnyUnit = true
            }
        }
        if (totalMs == 0L && Regex("\\bminute\\b").containsMatchIn(normDigits)) {
            totalMs += 60_000L
            matchedAnyUnit = true
        }

        Regex("(\\d{1,4})\\s*(?:sek|s\\b)").findAll(normDigits).forEach { m ->
            m.groupValues.getOrNull(1)?.toLongOrNull()?.let { secs ->
                totalMs += secs * 1000L
                matchedAnyUnit = true
            }
        }

        if (!matchedAnyUnit) {
            val bareNumber = Regex("(\\d{1,3})").find(normDigits)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (bareNumber != null && defaultMinutesIfUnitMissing != null) {
                totalMs = bareNumber * 60_000L
            }
        }
        return totalMs
    }

    private fun formatDurationForSpeech(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(1L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        val parts = ArrayList<String>(3)
        if (h > 0L) parts.add(if (h == 1L) "1 godzinę" else "$h godzin")
        if (m > 0L) parts.add(if (m == 1L) "1 minutę" else "$m minut")
        if (s > 0L && h == 0L) parts.add("$s sekund")
        return parts.joinToString(" i ").ifBlank { "chwilę" }
    }

    private fun findBestPodcastFuzzy(app: Context, queryNorm: String, allowOnlineSearch: Boolean): PodcastPreset? {
        if (queryNorm.length < 2) return null
        val knownPods = OnlineCatalogRepository.getAllKnownPodcastsMerged(app)

        // 1. Dopasowanie dokładne lub zawieranie
        knownPods.firstOrNull { p ->
            val pn = normalizePl(p.name)
            pn == queryNorm || (queryNorm.length >= 4 && (pn.contains(queryNorm) || queryNorm.contains(pn))) ||
                p.keywords.any { k -> k.length >= 4 && (queryNorm.contains(k) || k.contains(queryNorm)) }
        }?.let { return it }

        // 2. Dopasowanie rozmyte (Fuzzy Matching Levenshteina — odporne na przekręcenia SpeechRecognizer)
        val bestScored = knownPods
            .map { p ->
                val baseScore = tokenFuzzySimilarity(queryNorm, normalizePl(p.name))
                val kwScore = p.keywords.maxOfOrNull { k -> tokenFuzzySimilarity(queryNorm, k) } ?: 0f
                p to max(baseScore, kwScore)
            }
            .maxByOrNull { it.second }

        if (bestScored != null && bestScored.second >= 0.74f) {
            return bestScored.first
        }

        if (allowOnlineSearch) {
            return OnlineCatalogRepository.searchItunesPodcastsOnline(queryNorm, limit = 5, strictPolishOnly = true).firstOrNull()
        }
        return null
    }

    private fun findBestCatalogRadioFuzzy(targetWithoutType: String, fullNorm: String): RadioPreset? {
        Catalog.radios.firstOrNull { r ->
            val rn = normalizePl(r.name)
            rn == fullNorm || rn == targetWithoutType || (targetWithoutType.length >= 3 && rn.contains(targetWithoutType)) ||
                r.keywords.any { k -> k.length >= 3 && (fullNorm.contains(k) || targetWithoutType == k) }
        }?.let { return it }

        val best = Catalog.radios
            .map { r ->
                val s1 = stationSimilarityScore(targetWithoutType, r.name)
                val s2 = r.keywords.maxOfOrNull { k -> tokenFuzzySimilarity(targetWithoutType, k) } ?: 0f
                r to max(s1, s2)
            }
            .maxByOrNull { it.second }

        return best?.takeIf { it.second >= 0.75f }?.first
    }

    private fun stationSimilarityScore(queryNorm: String, stationName: String): Float {
        val stFull = normalizePl(stationName)
        val stCore = stFull.removePrefix("radio ").removePrefix("polskie ").trim()
        val qCore = queryNorm.removePrefix("radio ").trim()
        return max(
            tokenFuzzySimilarity(queryNorm, stFull),
            tokenFuzzySimilarity(qCore, stCore)
        )
    }

    private fun phoneticKeyPl(norm: String): String {
        return norm
            .replace("rz", "z")
            .replace("sz", "s")
            .replace("cz", "c")
            .replace("dz", "d")
            .replace("ch", "h")
            .replace("v", "w")
            .replace("x", "ks")
            .replace("y", "i")
    }

    private fun tokenFuzzySimilarity(aRaw: String, bRaw: String): Float {
        val a = phoneticKeyPl(aRaw.trim())
        val b = phoneticKeyPl(bRaw.trim())
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (a == b) return 1.0f
        if (a.length >= 4 && b.contains(a)) return 0.90f
        if (b.length >= 4 && a.contains(b)) return 0.88f

        val fullSim = levenshteinRatio(a, b)
        val aTokens = a.split(" ").filter { it.length >= 3 }
        val bTokens = b.split(" ").filter { it.length >= 3 }
        if (aTokens.isEmpty() || bTokens.isEmpty()) return fullSim

        var sumBest = 0f
        for (at in aTokens) {
            var bestTok = 0f
            for (bt in bTokens) {
                val s = levenshteinRatio(at, bt)
                if (s > bestTok) bestTok = s
            }
            sumBest += bestTok
        }
        val tokenAvg = sumBest / aTokens.size.toFloat()
        return max(fullSim, tokenAvg * 0.96f)
    }

    // Bezpieczna implementacja odległości Levenshteina z jawnymi wywołaniami .get() i .set()
    private fun levenshteinRatio(s1: String, s2: String): Float {
        val len1 = s1.length
        val len2 = s2.length
        val maxLen = max(len1, len2)
        if (maxLen == 0) return 1.0f
        if (abs(len1 - len2) > maxLen / 2 + 2) return 0f

        var prev = IntArray(len2 + 1) { it }
        var curr = IntArray(len2 + 1)

        for (i in 1..len1) {
            curr.set(0, i)
            val c1 = s1.get(i - 1)
            for (j in 1..len2) {
                val cost = if (c1 == s2.get(j - 1)) 0 else 1
                val del = prev.get(j) + 1
                val ins = curr.get(j - 1) + 1
                val sub = prev.get(j - 1) + cost
                curr.set(j, min(min(del, ins), sub))
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }

        val dist = prev.get(len2)
        return (1.0f - (dist.toFloat() / maxLen.toFloat())).coerceIn(0f, 1f)
    }

    // =========================================================================
    // ANIMACJA FALI I AKTUALIZACJE UI
    // =========================================================================

    private fun startSpeakingWaveAnimation() {
        stopSpeakingWaveAnimation()
        var phase = 0
        val task = object : Runnable {
            override fun run() {
                if (!isSpeaking) return
                phase++
                val wave = 0.28f + 0.42f * abs(sin(phase * 0.45f))
                onVisualizerLevel?.invoke(wave.coerceIn(0.15f, 0.92f), true)
                mainHandler.postDelayed(this, 65L)
            }
        }
        speakingWaveRunnable = task
        mainHandler.post(task)
    }

    private fun stopSpeakingWaveAnimation() {
        speakingWaveRunnable?.let { mainHandler.removeCallbacks(it) }
        speakingWaveRunnable = null
    }

    private fun cancelTimersAndWave() {
        listenTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        listenTimeoutRunnable = null
        speechWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        speechWatchdogRunnable = null
        stopSpeakingWaveAnimation()
    }

    private fun destroyRecognizerOnMain() {
        val r = speechRecognizer ?: return
        speechRecognizer = null
        runCatching { r.setRecognitionListener(null) }
        runCatching { r.cancel() }
        runCatching { r.destroy() }
    }

    private fun updateTranscriptUi(txt: String) {
        lastTranscript = txt
        mainHandler.post {
            onTranscriptChanged?.invoke(txt)
            onStateChanged?.invoke()
        }
    }

    private fun updateGuardBanner(txt: String) {
        mainHandler.post {
            RadioCommander.guardStatusText = txt
            RadioCommander.onStateChanged?.invoke()
        }
    }
}
