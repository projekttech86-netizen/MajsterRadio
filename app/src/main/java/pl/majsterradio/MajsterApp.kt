package pl.majsterradio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.min

class MainActivity : Activity() {

    private enum class MainTab {
        RADIO,
        PODCASTS,
        SEARCH
    }

    private sealed class GridTileEntry {
        data class PresetRadio(val preset: RadioPreset) : GridTileEntry()
        data class OnlineRadio(
            val name: String,
            val subtitle: String,
            val streamUrl: String,
            val artworkUrl: String,
            val variants: List<StreamVariant> = emptyList()
        ) : GridTileEntry()
        data class PodcastChannel(val preset: PodcastPreset) : GridTileEntry()
    }

    private sealed class UiRow {
        data class SectionBanner(
            val title: String,
            val subtitle: String = "",
            val showBackToCategories: Boolean = false,
            val podcastForFavToggle: PodcastPreset? = null
        ) : UiRow()

        data class TwoColumnTiles(
            val left: GridTileEntry,
            val right: GridTileEntry?
        ) : UiRow()

        data class EpisodeCard(
            val podcast: PodcastPreset,
            val episode: EpisodeItem,
            val index: Int
        ) : UiRow()

        data class SavedEpisodeCard(
            val saved: SavedProgress
        ) : UiRow()

        data class OfflineEpisodeCard(
            val entry: OfflineEpisodeEntry
        ) : UiRow()

        data class StatusInfo(
            val message: String
        ) : UiRow()
    }

    private data class SavedScrollState(
        val firstVisiblePos: Int,
        val topOffsetPx: Int,
        val cachedRows: List<UiRow>
    )

    companion object {
        private const val REQ_AUDIO_PERM_JOI = 2049
        private const val REQ_AUDIO_PERM_GUARD = 2050
        private const val VOL_DOUBLE_CLICK_WINDOW_MS = 380L
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var contentLoadJob: Job? = null
    private var searchDebounceJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var sleepTimerEndRealtimeMs: Long = 0L

    private var currentUiTheme: K2049UiTheme = K2049UiTheme.CRT_HUD
    private val isClassicTheme: Boolean
        get() = (currentUiTheme == K2049UiTheme.CLASSIC)

    private var activeTab: MainTab = MainTab.RADIO
    private var selectedRadioChipId: String = "r_top_pl"
    private var selectedPodcastChipId: String = "p_top_pl"
    private var openedPodcastChannel: PodcastPreset? = null
    private var currentSearchQuery: String = ""

    // Pamięć dokładnej pozycji przewijania katalogów (powrót dokładnie w to samo miejsce listy)
    private val catalogScrollMemory = HashMap<String, SavedScrollState>()
    private var lastKnownOfflineCount: Int = -1

    private var joiDrawerExpanded: Boolean = false
    private var fullPlayerVisible: Boolean = false
    private var settingsModalVisible: Boolean = false
    private var userDraggingSeekBar: Boolean = false
    private var lastSyncedActiveSignature: String = ""

    // Stan Trybu Nauki Joi (ostatnio rozpoznana fraza do oceny / poprawy)
    private var lastCapturedUserVoicePhrase: String = ""
    private var awaitingLearningFeedback: Boolean = false

    // Obsługa szybkiego dwukliku Vol+ lub Vol- (gdy podłączone słuchawki z mikrofonem)
    private var pendingVolClickKeyCode: Int = 0
    private var lastVolTapUpElapsedMs: Long = 0L
    private var volHoldRepeating: Boolean = false
    private val pendingSingleVolClickRunnable = Runnable {
        val code = pendingVolClickKeyCode
        pendingVolClickKeyCode = 0
        lastVolTapUpElapsedMs = 0L
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            applySingleHardwareVolumeStep(code == KeyEvent.KEYCODE_VOLUME_UP)
        }
    }

    // Widoki głównego ekranu K-2049
    private lateinit var guardToggleBtn: TextView
    private lateinit var topJoiLensBtn: K2049JoiLensButtonView
    private lateinit var settingsGearBtn: K2049GearButtonView

    private lateinit var joiDrawerContainer: LinearLayout
    private lateinit var joiWaveView: K2049VoightKampffWaveView
    private lateinit var joiStatusTv: TextView
    private lateinit var joiLearningBox: LinearLayout
    private lateinit var joiLearningPromptTv: TextView
    private lateinit var joiLearningGoodBtn: TextView
    private lateinit var joiLearningFixBtn: TextView
    private lateinit var joiCommandInput: EditText
    private lateinit var joiMuteVoiceBtn: TextView

    private lateinit var chipsScrollView: HorizontalScrollView
    private lateinit var chipsRowLayout: LinearLayout
    private lateinit var searchBarContainer: LinearLayout
    private lateinit var searchInputEt: EditText

    private lateinit var contentListView: ListView
    private lateinit var rowsAdapter: K2049RowsAdapter

    // Dolny mini-player i zakładki
    private lateinit var miniPlayerCard: LinearLayout
    private lateinit var miniArtIv: ImageView
    private lateinit var miniTitleTv: TextView
    private lateinit var miniSubTv: TextView
    private var miniSpectrumView: K2049MiniSpectrumView? = null
    private lateinit var miniEpisodesBtn: TextView
    private lateinit var miniStarBtn: TextView
    private lateinit var miniPlayPauseBtn: K2049HexPlayButtonView
    private lateinit var miniProgressFill: View
    private lateinit var miniProgressRest: View

    private lateinit var tabRadioBtn: TextView
    private lateinit var tabPodcastsBtn: TextView
    private lateinit var tabSearchBtn: TextView
    private var tabRadioIcon: K2049TabVectorDrawable? = null
    private var tabPodcastsIcon: K2049TabVectorDrawable? = null
    private var tabSearchIcon: K2049TabVectorDrawable? = null

    // Pełnoekranowy odtwarzacz (Overlay)
    private lateinit var fullPlayerOverlay: FrameLayout
    private var fullBackdropDrawable: K2049FullPlayerBackdropDrawable? = null
    private var fullArtReticleDrawable: K2049FullArtReticleDrawable? = null
    private lateinit var fullHeaderTypeTv: TextView
    private lateinit var fullHeaderStationTv: TextView
    private lateinit var fullJoiLensBtn: K2049JoiLensButtonView
    private lateinit var fullStarBtn: TextView
    private lateinit var fullArtIv: ImageView
    private lateinit var fullTitleTv: TextView
    private lateinit var fullSubtitleTv: TextView
    private lateinit var fullPodcastQuickBar: LinearLayout
    private lateinit var fullOpenSeriesBtn: TextView
    private lateinit var fullOfflineToggleBtn: TextView
    private lateinit var fullSeekBar: SeekBar
    private lateinit var fullElapsedTv: TextView
    private lateinit var fullModeBadgeTv: TextView
    private lateinit var fullDurationTv: TextView
    private lateinit var fullQualityOrSpeedBtn: TextView
    private lateinit var fullPrevBtn: K2049TransportStepView
    private lateinit var fullPlayPauseBtn: K2049FullMasterPlayView
    private lateinit var fullNextBtn: K2049TransportStepView
    private lateinit var fullSleepBtn: K2049SleepHudButtonView
    private lateinit var fullDescHeaderTv: TextView
    private lateinit var fullDescBodyTv: TextView

    // Modal ustawień (Motyw + Słuchawki + VoiceID + Tryb Nauki + Auto-play + Offline)
    private lateinit var settingsModalView: K2049SettingsModalView

    private val fallbackBitmapMemCache = object : LruCache<String, Bitmap>(96) {}
    private val localEpisodesRamCache = ConcurrentHashMap<String, List<EpisodeItem>>()
    private var backInvokedCallbackObj: Any? = null
    private var backCallbackRegistered: Boolean = false

    private val offlineStoreListener: () -> Unit = {
        val nowCount = MajsterOfflineStore.getAllEntries(applicationContext).size
        val countChanged = (nowCount != lastKnownOfflineCount)
        lastKnownOfflineCount = nowCount

        if (activeTab == MainTab.PODCASTS && countChanged) {
            rebuildCategoryChips()
        }
        if (activeTab == MainTab.PODCASTS && openedPodcastChannel == null && selectedPodcastChipId == "offline" && countChanged) {
            loadPodcastCategoryContent(resetScroll = false)
        } else {
            refreshVisibleEpisodeCardsLive()
        }
        if (fullPlayerVisible && RadioCommander.isPodcastMode) {
            syncFullPodcastQuickActions()
        }
    }

    private val uiBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncAllPlayerAndHudViews()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        currentUiTheme = K2049ThemePrefs.getTheme(this)
        applySystemBarColors()

        wireJoiSettingsBridge()
        RadioCommander.init(applicationContext)
        JoiAssistant.init(applicationContext)
        lastKnownOfflineCount = MajsterOfflineStore.getAllEntries(applicationContext).size

        setContentView(buildRootLayout())
        setupSystemBackNavigation()
        wireCoreAndJoiCallbacks()
        registerUiBroadcasts()
        MajsterOfflineStore.addListener(offlineStoreListener)

        rebuildCategoryChips()
        updateBottomTabStyles()
        syncAllPlayerAndHudViews()
        loadCurrentTabContent(resetScroll = true)
    }

    override fun onResume() {
        super.onResume()
        setCommanderForegroundFlag(true)
        syncAllPlayerAndHudViews()
        refreshVisibleEpisodeCardsLive()
        syncSystemBackCallbackState()
    }

    override fun onPause() {
        setCommanderForegroundFlag(false)
        mainHandler.removeCallbacks(pendingSingleVolClickRunnable)
        pendingVolClickKeyCode = 0
        lastVolTapUpElapsedMs = 0L
        volHoldRepeating = false
        super.onPause()
    }

    override fun onDestroy() {
        setCommanderForegroundFlag(false)
        mainHandler.removeCallbacks(pendingSingleVolClickRunnable)
        MajsterOfflineStore.removeListener(offlineStoreListener)
        unregisterSystemBackNavigation()
        runCatching { unregisterReceiver(uiBroadcastReceiver) }
        if (OnlineArtworkCache.onArtworkCached != null) {
            OnlineArtworkCache.onArtworkCached = null
        }
        uiScope.cancel()
        super.onDestroy()
    }

    // =========================================================================
    // MOSTEK POMIĘDZY OKNEM USTAWIEŃ A MODUŁEM VOICE ID / TRYBEM NAUKI JOI
    // =========================================================================

    private fun wireJoiSettingsBridge() {
        K2049JoiSettingsBridge.audioRouteInspector = { ctx ->
            inspectAudioRouteViaDetectorOrFallback(ctx)
        }

        K2049JoiSettingsBridge.voiceSamplesCountProvider = { ctx ->
            querySingletonIntMethod(
                className = "pl.majsterradio.JoiVoiceIdManager",
                ctx = ctx,
                keywords = listOf("sample", "enrolled", "count")
            )
        }

        K2049JoiSettingsBridge.recordVoiceSampleHandler = { ctx, sampleIdx, onDone ->
            val wasPlayingBefore = RadioCommander.isPlaying
            if (wasPlayingBefore) {
                RadioCommander.pause(ctx)
            }
            invokeVoiceSampleRecording(ctx, sampleIdx) { ok, msg ->
                mainHandler.post {
                    onDone(ok, msg)
                    syncAllPlayerAndHudViews()
                }
            }
        }

        K2049JoiSettingsBridge.clearVoiceProfileHandler = { ctx ->
            invokeSingletonVoidContextMethod(
                className = "pl.majsterradio.JoiVoiceIdManager",
                ctx = ctx,
                keywords = listOf("clear", "reset", "delete")
            )
            syncAllPlayerAndHudViews()
        }

        K2049JoiSettingsBridge.learnedRulesCountProvider = { ctx ->
            querySingletonIntMethod(
                className = "pl.majsterradio.JoiLearningStore",
                ctx = ctx,
                keywords = listOf("count", "size", "rule", "learned")
            )
        }

        K2049JoiSettingsBridge.clearLearnedRulesHandler = { ctx ->
            invokeSingletonVoidContextMethod(
                className = "pl.majsterradio.JoiLearningStore",
                ctx = ctx,
                keywords = listOf("clear", "reset", "delete")
            )
            awaitingLearningFeedback = false
            syncJoiLearningBar()
        }

        K2049JoiSettingsBridge.onVoiceIdFilterToggled = { _, _ ->
            syncAllPlayerAndHudViews()
        }

        K2049JoiSettingsBridge.onLearningModeToggled = { _, enabled ->
            if (!enabled) awaitingLearningFeedback = false
            syncJoiLearningBar()
            syncAllPlayerAndHudViews()
        }
    }

    private fun inspectAudioRouteViaDetectorOrFallback(ctx: Context): K2049AudioRouteSnapshot {
        runCatching {
            val cls = Class.forName("pl.majsterradio.JoiHeadsetDetector")
            val inst = cls.getField("INSTANCE").get(null)
            val hasMicMethod = cls.methods.firstOrNull { m ->
                m.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    m.returnType == Boolean::class.javaPrimitiveType &&
                    (m.name.contains("Headset", ignoreCase = true) || m.name.contains("Mic", ignoreCase = true))
            }
            val labelMethod = cls.methods.firstOrNull { m ->
                m.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    m.returnType == String::class.java
            }
            val speakerOnlyMethod = cls.methods.firstOrNull { m ->
                m.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    m.returnType == Boolean::class.javaPrimitiveType &&
                    m.name.contains("Speaker", ignoreCase = true)
            }
            if (hasMicMethod != null) {
                val hasMic = (hasMicMethod.invoke(inst, ctx) as? Boolean) ?: false
                val isSpeakerOnly = (speakerOnlyMethod?.invoke(inst, ctx) as? Boolean) ?: false
                val label = (labelMethod?.invoke(inst, ctx) as? String).orEmpty().ifBlank {
                    if (hasMic) "Zestaw słuchawkowy z mikrofonem"
                    else if (isSpeakerOnly) "Głośnik Bluetooth"
                    else "Głośnik wbudowany telefonu"
                }
                return K2049AudioRouteSnapshot(hasMic, isSpeakerOnly, label)
            }
        }
        // Bezpośredni fallback sprzętowy AudioManager
        val prev = K2049JoiSettingsBridge.audioRouteInspector
        K2049JoiSettingsBridge.audioRouteInspector = null
        val snap = K2049JoiSettingsBridge.inspectAudioRoute(ctx)
        K2049JoiSettingsBridge.audioRouteInspector = prev
        return snap
    }

    private fun querySingletonIntMethod(className: String, ctx: Context, keywords: List<String>): Int {
        return try {
            val cls = Class.forName(className)
            val inst = cls.getField("INSTANCE").get(null)
            val method = cls.methods.firstOrNull { m ->
                m.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    (m.returnType == Int::class.javaPrimitiveType || m.returnType == Integer::class.java) &&
                    keywords.any { kw -> m.name.contains(kw, ignoreCase = true) }
            } ?: return 0
            (method.invoke(inst, ctx) as? Number)?.toInt() ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun invokeSingletonVoidContextMethod(className: String, ctx: Context, keywords: List<String>) {
        runCatching {
            val cls = Class.forName(className)
            val inst = cls.getField("INSTANCE").get(null)
            val method = cls.methods.firstOrNull { m ->
                m.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    keywords.any { kw -> m.name.contains(kw, ignoreCase = true) }
            }
            method?.invoke(inst, ctx)
        }
    }

    private fun invokeVoiceSampleRecording(
        ctx: Context,
        sampleIndex: Int,
        onResult: (Boolean, String) -> Unit
    ) {
        try {
            val cls = Class.forName("pl.majsterradio.JoiVoiceIdManager")
            val inst = cls.getField("INSTANCE").get(null)
            val callbackFn2: Function2<Boolean, String, Unit> = { ok, msg -> onResult(ok, msg) }

            val m3 = cls.methods.firstOrNull { m ->
                val p = m.parameterTypes
                p.size == 3 &&
                    Context::class.java.isAssignableFrom(p[0]) &&
                    (p[1] == Int::class.javaPrimitiveType || p[1] == Integer::class.java) &&
                    Function2::class.java.isAssignableFrom(p[2])
            }
            if (m3 != null) {
                m3.invoke(inst, ctx, sampleIndex, callbackFn2)
                return
            }

            val m2 = cls.methods.firstOrNull { m ->
                val p = m.parameterTypes
                p.size == 2 &&
                    Context::class.java.isAssignableFrom(p[0]) &&
                    Function2::class.java.isAssignableFrom(p[1])
            }
            if (m2 != null) {
                m2.invoke(inst, ctx, callbackFn2)
                return
            }

            onResult(false, "Nie znaleziono funkcji kalibracji mikrofonu w JoiVoiceIdManager.")
        } catch (t: Throwable) {
            onResult(false, "Błąd dostępu do modułu VoiceID: ${t.localizedMessage ?: "spróbuj ponownie"}")
        }
    }

    private fun confirmPositiveLearningTurn() {
        runCatching {
            val cls = Class.forName("pl.majsterradio.JoiLearningStore")
            val inst = cls.getField("INSTANCE").get(null)
            val m1 = cls.methods.firstOrNull { m ->
                m.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    (m.name.contains("confirm", ignoreCase = true) ||
                        m.name.contains("positive", ignoreCase = true) ||
                        m.name.contains("good", ignoreCase = true) ||
                        m.name.contains("approve", ignoreCase = true))
            }
            m1?.invoke(inst, applicationContext)
        }
        awaitingLearningFeedback = false
        syncJoiLearningBar()
        Toast.makeText(this, "✓ Zapamiętano — dobra reakcja Joi!", Toast.LENGTH_SHORT).show()
    }

    private fun saveAndExecuteUserCorrection(heardPhrase: String, desiredCommand: String) {
        val cleanHeard = heardPhrase.trim()
        val cleanTarget = desiredCommand.trim()
        if (cleanTarget.isBlank()) return

        var handledByJoiDirectly = false
        runCatching {
            val joiCls = JoiAssistant::class.java
            val m3 = joiCls.methods.firstOrNull { m ->
                m.name == "applyUserCorrectionAndExecute" &&
                    m.parameterTypes.size == 3 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    m.parameterTypes[1] == String::class.java &&
                    m.parameterTypes[2] == String::class.java
            }
            if (m3 != null) {
                m3.invoke(JoiAssistant, applicationContext, cleanHeard, cleanTarget)
                handledByJoiDirectly = true
                return@runCatching
            }
            val m2 = joiCls.methods.firstOrNull { m ->
                m.name == "applyUserCorrectionAndExecute" &&
                    m.parameterTypes.size == 2 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    m.parameterTypes[1] == String::class.java
            }
            if (m2 != null) {
                m2.invoke(JoiAssistant, applicationContext, cleanTarget)
                handledByJoiDirectly = true
            }
        }

        if (!handledByJoiDirectly) {
            if (cleanHeard.length >= 2) {
                runCatching {
                    val cls = Class.forName("pl.majsterradio.JoiLearningStore")
                    val inst = cls.getField("INSTANCE").get(null)
                    val saveMethod = cls.methods.firstOrNull { m ->
                        val p = m.parameterTypes
                        p.size == 3 &&
                            Context::class.java.isAssignableFrom(p[0]) &&
                            p[1] == String::class.java &&
                            p[2] == String::class.java &&
                            !m.name.contains("Turn", ignoreCase = true) &&
                            !m.name.contains("Feedback", ignoreCase = true)
                    }
                    saveMethod?.invoke(inst, applicationContext, cleanHeard, cleanTarget)
                }
                // Zapisz dodatkowo w lokalnym słowniku aliasów NLU jako pewny fallback
                runCatching {
                    val prefs = getSharedPreferences("k2049_joi_brain_v1", Context.MODE_PRIVATE)
                    val obj = runCatching {
                        JSONObject(prefs.getString("aliases_json", "{}").orEmpty())
                    }.getOrDefault(JSONObject())
                    obj.put(normalizePl(cleanHeard), cleanTarget)
                    prefs.edit().putString("aliases_json", obj.toString()).apply()
                }
            }
            JoiAssistant.handleTextCommand(this, cleanTarget)
        }

        awaitingLearningFeedback = false
        syncJoiLearningBar()
        if (settingsModalVisible) {
            settingsModalView.rebuildModalContent(currentUiTheme)
        }
        Toast.makeText(
            this,
            "🧠 Joi nauczyła się: „$cleanHeard” ➔ „$cleanTarget”",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showJoiCorrectionDialog() {
        val initialHeard = readLatestHeardPhrase().ifBlank { lastCapturedUserVoicePhrase }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(18)
            setPadding(pad, dp(12), pad, dp(6))
        }

        val heardLabel = TextView(this).apply {
            text = "1. Co powiedziano do mikrofonu (możesz poprawić):"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val heardInput = EditText(this).apply {
            setText(initialHeard)
            hint = "Np. włącz majchra / trójka / ścisz trochę"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            if (initialHeard.isNotEmpty()) setSelection(initialHeard.length)
        }

        val targetLabel = TextView(this).apply {
            text = "2. Co dokładnie powinna zrobić Joi:"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
        }
        val targetInput = EditText(this).apply {
            hint = "Np. Włącz Radio 357 / Podcast Kryminatorium / Głośność na 40%"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }

        container.addView(heardLabel)
        container.addView(heardInput)
        container.addView(targetLabel)
        container.addView(targetInput)

        AlertDialog.Builder(this)
            .setTitle("Naucz Joi właściwej reakcji")
            .setView(container)
            .setPositiveButton("Zapisz i wykonaj") { d, _ ->
                val h = heardInput.text?.toString()?.trim().orEmpty()
                val t = targetInput.text?.toString()?.trim().orEmpty()
                hideKeyboard(targetInput)
                if (t.isNotBlank()) {
                    saveAndExecuteUserCorrection(h, t)
                }
                d.dismiss()
            }
            .setNegativeButton("Anuluj", null)
            .show()
    }

    private fun readLatestHeardPhrase(): String {
        runCatching {
            val cls = Class.forName("pl.majsterradio.JoiLearningStore")
            val inst = cls.getField("INSTANCE").get(null)
            val m0 = cls.methods.firstOrNull { m ->
                m.parameterTypes.isEmpty() &&
                    m.returnType == String::class.java &&
                    (m.name.contains("Heard", ignoreCase = true) ||
                        m.name.contains("Input", ignoreCase = true) ||
                        m.name.contains("Phrase", ignoreCase = true))
            }
            val fromStore = (m0?.invoke(inst) as? String)?.trim().orEmpty()
            if (fromStore.isNotBlank()) return fromStore
        }
        return lastCapturedUserVoicePhrase
    }

    private fun setCommanderForegroundFlag(inForeground: Boolean) {
        runCatching {
            val f = RadioCommander::class.java.getDeclaredField("isMainUiInForeground")
            f.isAccessible = true
            f.setBoolean(RadioCommander, inForeground)
        }
    }

    private fun markCommanderInternalVolumeChange(untilElapsedMs: Long) {
        runCatching {
            val f = RadioCommander::class.java.getDeclaredField("internalVolumeChangeUntilMs")
            f.isAccessible = true
            f.setLong(RadioCommander, untilElapsedMs)
        }
    }

    private fun hasActiveInternetLocal(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork
        val caps = if (net != null) cm.getNetworkCapabilities(net) else null
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: Throwable) {
        true
    }

    private fun isCurrentEpisodeOfflineLocal(): Boolean {
        if (!RadioCommander.isPodcastMode) return false
        val url = RadioCommander.currentEpisode?.audioUrl.orEmpty()
        return url.isNotBlank() && MajsterOfflineStore.isDownloaded(this, url)
    }

    // =========================================================================
    // ZAPAMIĘTYWANIE I PRZYWRACANIE DOKŁADNEJ POZYCJI PRZEWIJANIA LISTY
    // =========================================================================

    private fun buildCurrentScrollMemoryKey(): String = when (activeTab) {
        MainTab.RADIO -> "RADIO:$selectedRadioChipId"
        MainTab.PODCASTS -> "PODCASTS:$selectedPodcastChipId"
        MainTab.SEARCH -> "SEARCH:${normalizePl(currentSearchQuery)}"
    }

    private fun captureCurrentCatalogScrollState() {
        if (!::contentListView.isInitialized || !::rowsAdapter.isInitialized) return
        if (openedPodcastChannel != null || rowsAdapter.count == 0) return

        val firstPos = contentListView.firstVisiblePosition
        val firstChild = contentListView.getChildAt(0)
        val topOffset = if (firstChild != null) (firstChild.top - contentListView.paddingTop) else 0
        val snapshot = rowsAdapter.snapshotRows()
        if (snapshot.isNotEmpty() && snapshot.firstOrNull() !is UiRow.StatusInfo) {
            catalogScrollMemory[buildCurrentScrollMemoryKey()] = SavedScrollState(
                firstVisiblePos = firstPos,
                topOffsetPx = topOffset,
                cachedRows = snapshot
            )
        }
    }

    private fun closeOpenedPodcastChannelAndRestoreList() {
        if (openedPodcastChannel == null) return
        contentLoadJob?.cancel()
        openedPodcastChannel = null
        syncSystemBackCallbackState()

        val key = buildCurrentScrollMemoryKey()
        val savedState = catalogScrollMemory[key]

        val isDynamicPodcastSubtab = activeTab == MainTab.PODCASTS &&
            (selectedPodcastChipId == "fav" || selectedPodcastChipId == "recent" || selectedPodcastChipId == "offline")

        if (savedState != null && savedState.cachedRows.isNotEmpty() && !isDynamicPodcastSubtab) {
            rowsAdapter.submitRowsAtPosition(
                newRows = savedState.cachedRows,
                scrollIndex = savedState.firstVisiblePos,
                topOffsetPx = savedState.topOffsetPx
            )
            return
        }

        loadCurrentTabContent(resetScroll = false)
        if (savedState != null) {
            contentListView.post {
                val safeIdx = savedState.firstVisiblePos.coerceIn(0, (rowsAdapter.count - 1).coerceAtLeast(0))
                if (rowsAdapter.count > 0) {
                    contentListView.setSelectionFromTop(safeIdx, savedState.topOffsetPx)
                }
            }
        }
    }

    private fun navigateToPodcastEpisodeList(preset: PodcastPreset) {
        OnlineCatalogRepository.registerPodcast(preset)
        if (settingsModalVisible) setSettingsModalVisible(false)
        if (fullPlayerVisible) setFullPlayerVisible(false)
        if (joiDrawerExpanded) setJoiDrawerExpanded(false)

        if (openedPodcastChannel?.name?.equals(preset.name, ignoreCase = true) == true) {
            return
        }

        if (openedPodcastChannel == null) {
            captureCurrentCatalogScrollState()
        }

        if (activeTab == MainTab.RADIO) {
            activeTab = MainTab.PODCASTS
            searchBarContainer.visibility = View.GONE
            chipsScrollView.visibility = View.VISIBLE
            rebuildCategoryChips()
            updateBottomTabStyles()
        }

        openedPodcastChannel = preset
        syncSystemBackCallbackState()
        loadPodcastChannelEpisodes(preset, resetScroll = true)
    }

    private fun openCurrentPlayingPodcastEpisodeList() {
        val pod = RadioCommander.currentPodcastPreset ?: return
        val resolved = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
            context = this,
            podcastName = pod.name,
            fallbackArtworkUrl = pod.artworkUrl.ifBlank { RadioCommander.currentArtworkUrl },
            fallbackRssUrl = pod.feedUrl,
            fallbackItunesId = pod.itunesId
        )
        navigateToPodcastEpisodeList(resolved)
    }

    // =========================================================================
    // WYWOŁANIE JOI SZYBKIM DWUKLIKIEM VOL+ / VOL- (TYLKO NA SŁUCHAWKACH Z MIKROFONEM)
    // =========================================================================

    private fun isVolumeDoubleClickAllowedNow(): Boolean {
        if (RadioCommander.isCarUiMode(this)) return false
        val headsetOnly = K2049ThemePrefs.isDoubleClickHeadsetOnly(this)
        if (!headsetOnly) return true
        return K2049JoiSettingsBridge.inspectAudioRoute(this).hasHeadsetWithMic
    }

    private fun applySingleHardwareVolumeStep(raise: Boolean) {
        markCommanderInternalVolumeChange(SystemClock.elapsedRealtime() + 500L)
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        am?.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI
        )
    }

    private fun triggerJoiFromVolumeDoubleClick() {
        if (JoiAssistant.isSessionActive || JoiAssistant.isListening || JoiAssistant.isSpeaking) {
            JoiAssistant.cancelActiveSession(this)
            if (joiDrawerExpanded) setJoiDrawerExpanded(false)
            return
        }
        if (!fullPlayerVisible && !settingsModalVisible && !joiDrawerExpanded) {
            setJoiDrawerExpanded(true)
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_PERM_JOI)
            return
        }
        JoiAssistant.startVolumeHoldListen(this)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            // Gdy używamy głośnika telefonu lub głośnika Bluetooth bez mikrofonu — natywna głośność 0 ms opóźnienia
            if (!isVolumeDoubleClickAllowedNow()) {
                return super.dispatchKeyEvent(event)
            }

            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) {
                        volHoldRepeating = false
                    } else {
                        if (!volHoldRepeating && pendingVolClickKeyCode != 0) {
                            mainHandler.removeCallbacks(pendingSingleVolClickRunnable)
                            val prevCode = pendingVolClickKeyCode
                            pendingVolClickKeyCode = 0
                            lastVolTapUpElapsedMs = 0L
                            applySingleHardwareVolumeStep(prevCode == KeyEvent.KEYCODE_VOLUME_UP)
                        }
                        volHoldRepeating = true
                        applySingleHardwareVolumeStep(code == KeyEvent.KEYCODE_VOLUME_UP)
                    }
                    return true
                }
                KeyEvent.ACTION_UP -> {
                    if (volHoldRepeating) {
                        volHoldRepeating = false
                        return true
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (pendingVolClickKeyCode == code && (now - lastVolTapUpElapsedMs) <= VOL_DOUBLE_CLICK_WINDOW_MS) {
                        mainHandler.removeCallbacks(pendingSingleVolClickRunnable)
                        pendingVolClickKeyCode = 0
                        lastVolTapUpElapsedMs = 0L
                        runCatching {
                            window?.decorView?.performHapticFeedback(
                                HapticFeedbackConstants.LONG_PRESS,
                                HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                            )
                        }
                        triggerJoiFromVolumeDoubleClick()
                    } else {
                        if (pendingVolClickKeyCode != 0 && pendingVolClickKeyCode != code) {
                            mainHandler.removeCallbacks(pendingSingleVolClickRunnable)
                            applySingleHardwareVolumeStep(pendingVolClickKeyCode == KeyEvent.KEYCODE_VOLUME_UP)
                        }
                        pendingVolClickKeyCode = code
                        lastVolTapUpElapsedMs = now
                        mainHandler.postDelayed(pendingSingleVolClickRunnable, VOL_DOUBLE_CLICK_WINDOW_MS)
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun applySystemBarColors() {
        val barHex = if (isClassicTheme) K2049ClassicPalette.BG_MAIN else "#050911"
        @Suppress("DEPRECATION")
        window.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            statusBarColor = Color.parseColor(barHex)
            navigationBarColor = Color.parseColor(barHex)
        }
    }

    private fun switchUiThemeLive(newTheme: K2049UiTheme) {
        if (currentUiTheme == newTheme) {
            settingsModalView.rebuildModalContent(newTheme)
            return
        }
        K2049ThemePrefs.setTheme(this, newTheme)
        currentUiTheme = newTheme
        lastSyncedActiveSignature = ""

        val savedRows = rowsAdapter.snapshotRows()
        val savedScrollIndex = if (::contentListView.isInitialized) contentListView.firstVisiblePosition else 0
        val firstChild = if (::contentListView.isInitialized) contentListView.getChildAt(0) else null
        val savedTopOffset = if (firstChild != null) (firstChild.top - contentListView.paddingTop) else 0
        val wasJoiOpen = joiDrawerExpanded
        val wasFullOpen = fullPlayerVisible
        val wasSettingsOpen = settingsModalVisible
        val savedQuery = currentSearchQuery

        applySystemBarColors()
        setContentView(buildRootLayout())

        if (activeTab == MainTab.SEARCH) {
            chipsScrollView.visibility = View.GONE
            searchBarContainer.visibility = View.VISIBLE
            if (savedQuery.isNotEmpty()) {
                searchInputEt.setText(savedQuery)
                searchInputEt.setSelection(savedQuery.length)
            }
        } else {
            searchBarContainer.visibility = View.GONE
            chipsScrollView.visibility = View.VISIBLE
            rebuildCategoryChips()
        }

        updateBottomTabStyles()
        setJoiDrawerExpanded(wasJoiOpen)
        setFullPlayerVisible(wasFullOpen)
        setSettingsModalVisible(wasSettingsOpen)

        if (savedRows.isNotEmpty()) {
            rowsAdapter.submitRowsAtPosition(savedRows, savedScrollIndex, savedTopOffset)
        } else {
            loadCurrentTabContent(resetScroll = true)
        }

        syncAllPlayerAndHudViews()
        syncSystemBackCallbackState()
    }

    // =========================================================================
    // OBSŁUGA COFANIA SYSTEMOWEGO (ANDROID 8..16 + GESTY PREDICTIVE BACK)
    // =========================================================================

    private fun canHandleInternalBack(): Boolean {
        if (settingsModalVisible) return true
        if (fullPlayerVisible) return true
        if (joiDrawerExpanded) return true
        if (openedPodcastChannel != null) return true
        if (activeTab != MainTab.RADIO) return true
        return false
    }

    private fun handleInternalBackNavigation(): Boolean {
        if (settingsModalVisible) {
            setSettingsModalVisible(false)
            return true
        }
        if (fullPlayerVisible) {
            setFullPlayerVisible(false)
            return true
        }
        if (joiDrawerExpanded) {
            JoiAssistant.cancelActiveSession(this)
            setJoiDrawerExpanded(false)
            return true
        }
        if (openedPodcastChannel != null) {
            closeOpenedPodcastChannelAndRestoreList()
            return true
        }
        if (activeTab != MainTab.RADIO) {
            switchMainTab(MainTab.RADIO)
            return true
        }
        return false
    }

    private fun setupSystemBackNavigation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback {
                if (!handleInternalBackNavigation()) {
                    unregisterSystemBackNavigation()
                    @Suppress("DEPRECATION")
                    super.onBackPressed()
                }
            }
            backInvokedCallbackObj = cb
            syncSystemBackCallbackState()
        }
    }

    private fun syncSystemBackCallbackState() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = backInvokedCallbackObj as? OnBackInvokedCallback ?: return
            val shouldIntercept = canHandleInternalBack()
            if (shouldIntercept && !backCallbackRegistered) {
                runCatching {
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        cb
                    )
                    backCallbackRegistered = true
                }
            } else if (!shouldIntercept && backCallbackRegistered) {
                runCatching {
                    onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
                    backCallbackRegistered = false
                }
            }
        }
    }

    private fun unregisterSystemBackNavigation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallbackRegistered) {
            val cb = backInvokedCallbackObj as? OnBackInvokedCallback ?: return
            runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) }
            backCallbackRegistered = false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (handleInternalBackNavigation()) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event?.repeatCount == 0) {
            if (handleInternalBackNavigation()) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // =========================================================================
    // BUDOWA INTERFEJSU (OBSŁUGA OBU MOTYWÓW: CRT HUD ORAZ KLASYCZNY)
    // =========================================================================

    private fun buildRootLayout(): View {
        val density = resources.displayMetrics.density
        val classic = isClassicTheme

        val rootFrame = FrameLayout(this).apply {
            background = if (classic) {
                ColorDrawable(Color.parseColor(K2049ClassicPalette.BG_MAIN))
            } else {
                K2049BackdropDrawable(density)
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        mainColumn.addView(buildTopHudHeader())

        joiDrawerContainer = buildJoiDrawerPanel()
        mainColumn.addView(joiDrawerContainer)

        chipsScrollView = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(dp(10), dp(4), dp(10), dp(6))
        }
        chipsRowLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = true
        }
        chipsScrollView.addView(chipsRowLayout)
        mainColumn.addView(
            chipsScrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        searchBarContainer = buildSearchBarPanel()
        mainColumn.addView(searchBarContainer)

        val listViewport = FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
            outlineProvider = ViewOutlineProvider.BOUNDS
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        rowsAdapter = K2049RowsAdapter()
        contentListView = ListView(this).apply {
            adapter = rowsAdapter
            divider = null
            dividerHeight = 0
            selector = ColorDrawable(Color.TRANSPARENT)
            cacheColorHint = Color.TRANSPARENT
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            outlineProvider = ViewOutlineProvider.BOUNDS
            clipToOutline = true
            setPadding(dp(10), dp(4), dp(10), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        listViewport.addView(contentListView)
        mainColumn.addView(listViewport)

        miniPlayerCard = buildMiniPlayerBar()
        mainColumn.addView(miniPlayerCard)

        if (!classic) {
            mainColumn.addView(
                K2049BottomHorizonView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(9)).apply {
                        leftMargin = dp(8)
                        rightMargin = dp(8)
                    }
                }
            )
        }
        mainColumn.addView(buildBottomTabsBar())

        rootFrame.addView(mainColumn)

        fullPlayerOverlay = buildFullPlayerOverlay()
        fullPlayerOverlay.visibility = View.GONE
        rootFrame.addView(fullPlayerOverlay)

        settingsModalView = K2049SettingsModalView(
            context = this,
            currentTheme = currentUiTheme,
            onSelectTheme = { chosen -> switchUiThemeLive(chosen) },
            onClose = { setSettingsModalVisible(false) }
        ).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootFrame.addView(settingsModalView)

        return rootFrame
    }

    private fun buildTopHudHeader(): View {
        val classic = isClassicTheme
        val bar: LinearLayout = if (classic) {
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(8))
            }
        } else {
            K2049TopHeaderFrame(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(11), dp(10), dp(9))
            }
        }

        val accentBar = View(this).apply {
            background = if (classic) {
                K2049ClassicPalette.roundedShape(this@MainActivity, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 4f)
            } else {
                GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        Color.parseColor("#FFD54F"),
                        Color.parseColor(K2049HudPalette.ACCENT_AMBER),
                        Color.parseColor("#E65100")
                    )
                ).apply { cornerRadius = dpF(3f) }
            }
            layoutParams = LinearLayout.LayoutParams(dp(4), dp(30)).apply {
                rightMargin = dp(8)
            }
        }
        bar.addView(accentBar)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
        }
        val mainTitle = TextView(this).apply {
            text = "K-2049 // AUDIO"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.TEXT_PRIMARY else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (classic) 18f else 18.5f)
            typeface = Typeface.create(if (classic) "sans-serif-medium" else "sans-serif-condensed", Typeface.BOLD)
            letterSpacing = if (classic) 0.02f else 0.04f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            if (!classic) {
                setShadowLayer(dpF(8f), 0f, 0f, Color.parseColor("#B0FF9800"))
            }
        }
        val subTitle = TextView(this).apply {
            text = "CRT HUD • HD STREAM"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            letterSpacing = 0.06f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(mainTitle)
        titleCol.addView(subTitle)
        bar.addView(titleCol)

        topJoiLensBtn = K2049JoiLensButtonView(this, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { handleJoiLensClick() }
        }
        bar.addView(topJoiLensBtn)

        guardToggleBtn = TextView(this).apply {
            text = if (classic) "○ TŁO" else "TŁO"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            letterSpacing = if (classic) 0.01f else 0.05f
            gravity = Gravity.CENTER
            setSingleLine(true)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { toggleBackgroundVoiceGuard() }
        }
        bar.addView(guardToggleBtn)

        settingsGearBtn = K2049GearButtonView(this, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener { setSettingsModalVisible(true) }
        }
        bar.addView(settingsGearBtn)

        return bar
    }

    private fun buildJoiDrawerPanel(): LinearLayout {
        val classic = isClassicTheme
        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(10), dp(14), dp(12))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#0B1320",
                    strokeHex = "#1E3A5F",
                    strokeWidthDp = 1f,
                    radiusDp = 16f
                )
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#0D1A2B",
                    fillBottomHex = "#08111D",
                    strokeHex = "#246B8E",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = K2049HudPalette.ACCENT_CYAN,
                    cutDp = 10f,
                    insetDp = 3f,
                    glowStrength = 0.65f
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(10)
                rightMargin = dp(10)
                bottomMargin = dp(6)
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        joiStatusTv = TextView(this).apply {
            text = "JOI GOTOWA • Powiedz „Joi”, na słuchawkach 2× dotknij lub 2× Vol±"
            setTextColor(Color.parseColor(K2049ClassicPalette.ACCENT_CYAN))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        joiMuteVoiceBtn = TextView(this).apply {
            text = "GŁOS WŁ."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#132032",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 12f
                )
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#112236",
                    fillBottomHex = "#0B1726",
                    strokeHex = "#1B3B56",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = K2049HudPalette.ACCENT_CYAN,
                    cutDp = 6f,
                    insetDp = 2f,
                    glowStrength = 0.25f
                )
            }
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setOnClickListener {
                RadioCommander.setVoiceMuted(!RadioCommander.ttsMuted)
                syncAllPlayerAndHudViews()
            }
        }
        val closeDrawerBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setPadding(dp(10), dp(4), dp(6), dp(4))
            setOnClickListener {
                JoiAssistant.cancelActiveSession(this@MainActivity)
                setJoiDrawerExpanded(false)
            }
        }
        headerRow.addView(joiStatusTv)
        headerRow.addView(joiMuteVoiceBtn)
        headerRow.addView(closeDrawerBtn)
        drawer.addView(headerRow)

        joiWaveView = K2049VoightKampffWaveView(this, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                topMargin = dp(6)
                bottomMargin = dp(8)
            }
        }
        drawer.addView(joiWaveView)

        // Panel Trybu Nauki Joi (ocena komendy: ✓ Dobrze / ✕ Źle — popraw Joi)
        joiLearningBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = K2049ClassicPalette.roundedShape(
                this@MainActivity,
                fillHex = "#19150C",
                strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                strokeWidthDp = 1f,
                radiusDp = 12f
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }

        joiLearningPromptTv = TextView(this).apply {
            text = "🧠 TRYB NAUKI AKTYWNY — powiedz komendę i oceń reakcję Joi"
            setTextColor(Color.parseColor("#FFB74D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        joiLearningBox.addView(joiLearningPromptTv)

        val learningBtnsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }

        joiLearningGoodBtn = TextView(this).apply {
            text = "✓ Dobrze"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = K2049ClassicPalette.roundedShape(
                this@MainActivity,
                fillHex = "#0B261A",
                strokeHex = "#22C55E",
                strokeWidthDp = 1f,
                radiusDp = 10f
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { confirmPositiveLearningTurn() }
        }

        joiLearningFixBtn = TextView(this).apply {
            text = "✕ Źle — popraw Joi"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0B0F17"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = K2049ClassicPalette.roundedShape(
                this@MainActivity,
                fillHex = K2049ClassicPalette.ACCENT_AMBER_BRIGHT,
                radiusDp = 10f
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.35f)
            setOnClickListener { showJoiCorrectionDialog() }
        }

        learningBtnsRow.addView(joiLearningGoodBtn)
        learningBtnsRow.addView(joiLearningFixBtn)
        joiLearningBox.addView(learningBtnsRow)
        drawer.addView(joiLearningBox)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        joiCommandInput = EditText(this).apply {
            hint = "Np. Włącz Radio 357 / Górczyk 615..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            setSingleLine(true)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#070C14",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 12f
                )
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#070E18",
                    fillBottomHex = "#060B13",
                    strokeHex = "#1B3B56",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#2980A6",
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.2f
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitTypedJoiCommand()
                    true
                } else false
            }
        }
        val speakNowBtn = TextView(this).apply {
            text = if (classic) "🎤 MÓW" else "MÓW"
            setTextColor(Color.parseColor(if (classic) "#081018" else K2049HudPalette.ACCENT_CYAN))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(this@MainActivity, K2049ClassicPalette.ACCENT_CYAN, radiusDp = 12f)
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#0B2536",
                    fillBottomHex = "#071824",
                    strokeHex = K2049HudPalette.ACCENT_CYAN,
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = K2049HudPalette.ACCENT_CYAN,
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.55f
                )
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { startJoiListeningWithPermissionCheck() }
        }
        val sendCmdBtn = TextView(this).apply {
            text = "WYŚLIJ"
            setTextColor(Color.parseColor(if (classic) "#0B0F17" else K2049HudPalette.ACCENT_AMBER_BRIGHT))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(this@MainActivity, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 12f)
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#291807",
                    fillBottomHex = "#170E05",
                    strokeHex = K2049HudPalette.ACCENT_AMBER,
                    glowHex = K2049HudPalette.ACCENT_AMBER,
                    bracketHex = K2049HudPalette.ACCENT_AMBER_BRIGHT,
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.6f
                )
            }
            setOnClickListener { submitTypedJoiCommand() }
        }
        inputRow.addView(joiCommandInput)
        inputRow.addView(speakNowBtn)
        inputRow.addView(sendCmdBtn)
        drawer.addView(inputRow)

        return drawer
    }

    private fun syncJoiLearningBar() {
        if (!::joiLearningBox.isInitialized) return
        val learningOn = K2049ThemePrefs.isJoiLearningModeEnabled(this)
        if (!learningOn) {
            joiLearningBox.visibility = View.GONE
            return
        }
        joiLearningBox.visibility = View.VISIBLE
        val phrase = readLatestHeardPhrase().ifBlank { lastCapturedUserVoicePhrase }
        if (phrase.isNotBlank() && awaitingLearningFeedback) {
            joiLearningPromptTv.text = "🧠 Usłyszałam: „$phrase” — czy reakcja Joi jest prawidłowa?"
            joiLearningGoodBtn.visibility = View.VISIBLE
        } else if (phrase.isNotBlank()) {
            joiLearningPromptTv.text = "🧠 Ostatnia fraza: „$phrase”"
            joiLearningGoodBtn.visibility = View.GONE
        } else {
            joiLearningPromptTv.text = "🧠 TRYB NAUKI AKTYWNY — powiedz komendę lub kliknij „Popraw Joi”"
            joiLearningGoodBtn.visibility = View.GONE
        }
    }

    private fun buildSearchBarPanel(): LinearLayout {
        val classic = isClassicTheme
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(4), dp(10), dp(6))
        }
        searchInputEt = EditText(this).apply {
            hint = "Szukaj stacji lub polskiego podcastu..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#0D1522",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 14f
                )
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#0B1624",
                    fillBottomHex = "#07101B",
                    strokeHex = "#235475",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = K2049HudPalette.ACCENT_CYAN,
                    cutDp = 8f,
                    insetDp = 2.5f,
                    glowStrength = 0.4f
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString()?.trim().orEmpty()
                    currentSearchQuery = q
                    if (activeTab == MainTab.SEARCH) {
                        openedPodcastChannel = null
                        searchDebounceJob?.cancel()
                        searchDebounceJob = uiScope.launch {
                            delay(280L)
                            loadSearchContent(q, resetScroll = true)
                        }
                    }
                }
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboard(this)
                    openedPodcastChannel = null
                    searchDebounceJob?.cancel()
                    loadSearchContent(text?.toString()?.trim().orEmpty(), resetScroll = true)
                    true
                } else false
            }
        }
        val clearOrSearchBtn = TextView(this).apply {
            text = "SZUKAJ"
            setTextColor(Color.parseColor(if (classic) "#0B0F17" else K2049HudPalette.ACCENT_AMBER_BRIGHT))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            letterSpacing = if (classic) 0.01f else 0.06f
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(this@MainActivity, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 14f)
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#281808",
                    fillBottomHex = "#160D05",
                    strokeHex = K2049HudPalette.ACCENT_AMBER,
                    glowHex = K2049HudPalette.ACCENT_AMBER,
                    bracketHex = K2049HudPalette.ACCENT_AMBER_BRIGHT,
                    cutDp = 8f,
                    insetDp = 2.5f,
                    glowStrength = 0.75f
                )
            }
            if (!classic) {
                setShadowLayer(dpF(6f), 0f, 0f, Color.parseColor("#99FF9800"))
            }
            setOnClickListener {
                hideKeyboard(searchInputEt)
                openedPodcastChannel = null
                searchDebounceJob?.cancel()
                loadSearchContent(searchInputEt.text?.toString()?.trim().orEmpty(), resetScroll = true)
            }
        }
        box.addView(searchInputEt)
        box.addView(clearOrSearchBtn)
        return box
    }

    private fun buildMiniPlayerBar(): LinearLayout {
        val classic = isClassicTheme
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#0E1520",
                    strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                    strokeWidthDp = 1.2f,
                    radiusDp = 18f
                )
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#1B150E",
                    fillBottomHex = "#0D131D",
                    strokeHex = "#FFA726",
                    glowHex = K2049HudPalette.ACCENT_AMBER,
                    bracketHex = "#FFD54F",
                    cutDp = 12f,
                    insetDp = 4f,
                    glowStrength = 1.0f
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(if (classic) 12 else 8)
                rightMargin = dp(if (classic) 12 else 8)
                topMargin = dp(if (classic) 4 else 2)
                bottomMargin = dp(if (classic) 8 else 2)
            }
            setOnClickListener { setFullPlayerVisible(true) }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(9), dp(10), dp(7))
        }

        if (classic) {
            miniArtIv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = K2049ClassicPalette.roundedShape(this@MainActivity, "#1B2638", radiusDp = 10f)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                    rightMargin = dp(11)
                }
            }
            row.addView(miniArtIv)
        } else {
            val artSocket = FrameLayout(this).apply {
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = K2049HudFrameDrawable(
                    density = resources.displayMetrics.density,
                    fillTopColor = Color.parseColor("#0D1826"),
                    fillBottomColor = Color.parseColor("#08101A"),
                    strokeColor = Color.parseColor("#1D4E6B"),
                    glowColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                    bracketColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                    cutDp = 4f,
                    insetDp = 1.5f,
                    glowStrength = 0.55f,
                    outerBrackets = true
                )
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply {
                    rightMargin = dp(10)
                }
            }
            miniArtIv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = K2049ClassicPalette.roundedShape(this@MainActivity, "#162233", radiusDp = 6f)
                clipToOutline = true
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            artSocket.addView(miniArtIv)
            row.addView(artSocket)
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
        }
        miniTitleTv = TextView(this).apply {
            text = "Wybierz stację lub podcast"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (classic) 15f else 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        miniSubTv = TextView(this).apply {
            text = "Gotowy do odbioru HD"
            setTextColor(Color.parseColor(if (classic) K2049ClassicPalette.TEXT_SECONDARY else "#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (classic) 12.5f else 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(miniTitleTv)
        textCol.addView(miniSubTv)

        if (classic) {
            miniSpectrumView = null
        } else {
            val spec = K2049MiniSpectrumView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16)).apply {
                    topMargin = dp(4)
                }
            }
            miniSpectrumView = spec
            textCol.addView(spec)
        }
        row.addView(textCol)

        miniEpisodesBtn = TextView(this).apply {
            text = "☰"
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT))
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(this@MainActivity, "#142234", K2049ClassicPalette.BORDER_SUBTLE, 1f, 10f)
            } else {
                K2049ClassicPalette.roundedShape(this@MainActivity, "#0E2336", "#1E5273", 1f, 8f)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(4)
            }
            setOnClickListener { openCurrentPlayingPodcastEpisodeList() }
        }
        row.addView(miniEpisodesBtn)

        miniStarBtn = TextView(this).apply {
            text = "☆"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            gravity = Gravity.CENTER
            if (!classic) {
                setShadowLayer(dpF(8f), 0f, 0f, Color.parseColor("#B5FF9800"))
            }
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener {
                RadioCommander.toggleCurrentItemFavorite(this@MainActivity)
                if ((activeTab == MainTab.RADIO && selectedRadioChipId == "fav") ||
                    (activeTab == MainTab.PODCASTS && selectedPodcastChipId == "fav" && openedPodcastChannel == null)
                ) {
                    loadCurrentTabContent(resetScroll = false)
                }
                syncAllPlayerAndHudViews()
            }
        }

        miniPlayPauseBtn = K2049HexPlayButtonView(this, classicStyle = classic).apply {
            val dim = dp(if (classic) 44 else 48)
            layoutParams = LinearLayout.LayoutParams(dim, dim)
            setOnClickListener {
                RadioCommander.togglePlayPause(this@MainActivity)
            }
        }

        if (classic) {
            row.addView(miniStarBtn)
            row.addView(miniPlayPauseBtn)
        } else {
            row.addView(miniPlayPauseBtn)
            row.addView(miniStarBtn)
        }
        wrapper.addView(row)

        val progressTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor(if (classic) "#1D283A" else "#1A2638"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(if (classic) 3 else 2)
            ).apply {
                leftMargin = dp(if (classic) 12 else 16)
                rightMargin = dp(if (classic) 12 else 16)
                bottomMargin = dp(if (classic) 2 else 6)
            }
        }
        miniProgressFill = View(this).apply {
            setBackgroundColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f)
        }
        miniProgressRest = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 100f)
        }
        progressTrack.addView(miniProgressFill)
        progressTrack.addView(miniProgressRest)
        wrapper.addView(progressTrack)

        return wrapper
    }

    private fun buildBottomTabsBar(): View {
        val classic = isClassicTheme
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(if (classic) 12 else 8), dp(2), dp(if (classic) 12 else 8), dp(10))
        }

        if (classic) {
            tabRadioIcon = null
            tabPodcastsIcon = null
            tabSearchIcon = null

            fun createClassicTab(label: String, tab: MainTab): TextView = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setSingleLine(true)
                setPadding(dp(8), dp(11), dp(8), dp(11))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(4)
                }
                setOnClickListener { switchMainTab(tab) }
            }

            tabRadioBtn = createClassicTab("RADIO", MainTab.RADIO)
            tabPodcastsBtn = createClassicTab("PODCASTY", MainTab.PODCASTS)
            tabSearchBtn = createClassicTab("🔍 SZUKAJ", MainTab.SEARCH)
        } else {
            val density = resources.displayMetrics.density
            val rIcon = K2049TabVectorDrawable(K2049TabVectorDrawable.KIND_RADIO, density)
            val pIcon = K2049TabVectorDrawable(K2049TabVectorDrawable.KIND_PODCAST, density)
            val sIcon = K2049TabVectorDrawable(K2049TabVectorDrawable.KIND_SEARCH, density)
            tabRadioIcon = rIcon
            tabPodcastsIcon = pIcon
            tabSearchIcon = sIcon

            fun createHudTab(label: String, icon: K2049TabVectorDrawable, tab: MainTab): TextView = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                letterSpacing = 0.06f
                gravity = Gravity.CENTER
                setSingleLine(true)
                compoundDrawablePadding = dp(6)
                setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
                setPadding(dp(10), dp(11), dp(10), dp(11))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(3)
                    rightMargin = dp(3)
                }
                setOnClickListener { switchMainTab(tab) }
            }

            tabRadioBtn = createHudTab("RADIO", rIcon, MainTab.RADIO)
            tabPodcastsBtn = createHudTab("PODCASTY", pIcon, MainTab.PODCASTS)
            tabSearchBtn = createHudTab("SZUKAJ", sIcon, MainTab.SEARCH)
        }

        bar.addView(tabRadioBtn)
        bar.addView(tabPodcastsBtn)
        bar.addView(tabSearchBtn)
        return bar
    }

    private fun buildFullPlayerOverlay(): FrameLayout {
        val classic = isClassicTheme
        val density = resources.displayMetrics.density

        val overlay = FrameLayout(this).apply {
            if (classic) {
                fullBackdropDrawable = null
                setBackgroundColor(Color.parseColor(K2049ClassicPalette.BG_MAIN))
            } else {
                val bd = K2049FullPlayerBackdropDrawable(density, classicStyle = false)
                fullBackdropDrawable = bd
                background = bd
            }
            isClickable = true
            isFocusable = true
        }

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(18), dp(12), dp(18), dp(26))
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(if (classic) 18 else 14)
            }
        }

        val collapseBtn = K2049ChevronCollapseView(this, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            setOnClickListener { setFullPlayerVisible(false) }
        }

        val headerCenter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(6)
                rightMargin = dp(6)
            }
            setOnClickListener {
                if (RadioCommander.isPodcastMode) {
                    openCurrentPlayingPodcastEpisodeList()
                }
            }
        }
        fullHeaderTypeTv = TextView(this).apply {
            text = "STACJA RADIOWA NA ŻYWO"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.07f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        fullHeaderStationTv = TextView(this).apply {
            text = "Radio"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        headerCenter.addView(fullHeaderTypeTv)
        headerCenter.addView(fullHeaderStationTv)

        fullJoiLensBtn = K2049JoiLensButtonView(this, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                rightMargin = dp(6)
            }
            setOnClickListener {
                setFullPlayerVisible(false)
                handleJoiLensClick()
            }
        }

        fullStarBtn = TextView(this).apply {
            text = "☆"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            if (!classic) {
                setShadowLayer(dpF(9f), 0f, 0f, Color.parseColor("#B5FF9800"))
            }
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener {
                RadioCommander.toggleCurrentItemFavorite(this@MainActivity)
                syncAllPlayerAndHudViews()
            }
        }

        topBar.addView(collapseBtn)
        topBar.addView(headerCenter)
        topBar.addView(fullJoiLensBtn)
        topBar.addView(fullStarBtn)
        col.addView(topBar)

        val artSize = (resources.displayMetrics.widthPixels * 0.72f).toInt().coerceIn(dp(210), dp(296))
        if (classic) {
            fullArtReticleDrawable = null
            fullArtIv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#131D2B",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 24f
                )
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(artSize, artSize).apply {
                    bottomMargin = dp(20)
                }
            }
            col.addView(fullArtIv)
        } else {
            val reticle = K2049FullArtReticleDrawable(density, classicStyle = false)
            fullArtReticleDrawable = reticle
            val framePad = dp(11)
            val artReticleBox = FrameLayout(this).apply {
                setPadding(framePad, framePad, framePad, framePad)
                background = reticle
                layoutParams = LinearLayout.LayoutParams(artSize + framePad * 2, artSize + framePad * 2).apply {
                    bottomMargin = dp(16)
                }
            }
            fullArtIv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = K2049ClassicPalette.roundedShape(this@MainActivity, "#111C2B", radiusDp = 18f)
                clipToOutline = true
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            artReticleBox.addView(fullArtIv)
            col.addView(artReticleBox)
        }

        fullTitleTv = TextView(this).apply {
            text = "Terminal K-2049"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(4)
            }
        }
        fullSubtitleTv = TextView(this).apply {
            text = "Polska • Na żywo"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            setOnClickListener {
                if (RadioCommander.isPodcastMode) {
                    openCurrentPlayingPodcastEpisodeList()
                }
            }
        }
        col.addView(fullTitleTv)
        col.addView(fullSubtitleTv)

        fullPodcastQuickBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
        }

        fullOpenSeriesBtn = TextView(this).apply {
            text = "☰ SPIS ODCINKÓW SERII"
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            setTextColor(Color.parseColor(if (classic) "#0B0F17" else K2049HudPalette.ACCENT_AMBER_BRIGHT))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(this@MainActivity, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 14f)
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#261708",
                    fillBottomHex = "#140C05",
                    strokeHex = "#FFA726",
                    glowHex = K2049HudPalette.ACCENT_AMBER,
                    bracketHex = "#FFD54F",
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.65f
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { openCurrentPlayingPodcastEpisodeList() }
        }

        fullOfflineToggleBtn = TextView(this).apply {
            text = "⬇ POBIERZ OFFLINE"
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            setTextColor(Color.parseColor(K2049ClassicPalette.ACCENT_CYAN))
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(this@MainActivity, "#0E1A2A", K2049ClassicPalette.BORDER_SUBTLE, 1f, 14f)
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#0B1D2E",
                    fillBottomHex = "#07121E",
                    strokeHex = "#1E5273",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#38BDF8",
                    cutDp = 7f,
                    insetDp = 2f,
                    glowStrength = 0.45f
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val pod = RadioCommander.currentPodcastPreset ?: return@setOnClickListener
                val ep = RadioCommander.currentEpisode ?: return@setOnClickListener
                handleEpisodeOfflineActionClick(pod, ep)
            }
        }

        fullPodcastQuickBar.addView(fullOpenSeriesBtn)
        fullPodcastQuickBar.addView(fullOfflineToggleBtn)
        col.addView(fullPodcastQuickBar)

        if (!classic) {
            col.addView(
                K2049TimelinePulseDecorView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)).apply {
                        bottomMargin = dp(2)
                    }
                }
            )
        }

        fullSeekBar = SeekBar(this).apply {
            max = 1000
            progress = 1000
            if (!classic) {
                applyHudSeekBarStyling(this)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && RadioCommander.isPodcastMode) {
                        val dur = RadioCommander.getDurationMs()
                        if (dur > 0L) {
                            val pos = (dur * progress) / 1000L
                            fullElapsedTv.text = formatClockMs(pos)
                        }
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    userDraggingSeekBar = true
                }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    userDraggingSeekBar = false
                    if (RadioCommander.isPodcastMode && seekBar != null) {
                        val dur = RadioCommander.getDurationMs()
                        if (dur > 0L) {
                            RadioCommander.seekToMs((dur * seekBar.progress) / 1000L)
                        }
                    }
                }
            })
        }
        col.addView(fullSeekBar)

        val timelineLabelsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(20)
            }
        }
        fullElapsedTv = TextView(this).apply {
            text = "0:00"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fullModeBadgeTv = TextView(this).apply {
            text = "● NA ŻYWO"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            if (!classic) {
                setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#99FF9800"))
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.7f)
        }
        fullDurationTv = TextView(this).apply {
            text = "LIVE"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        timelineLabelsRow.addView(fullElapsedTv)
        timelineLabelsRow.addView(fullModeBadgeTv)
        timelineLabelsRow.addView(fullDurationTv)
        col.addView(timelineLabelsRow)

        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(24)
            }
        }

        fullQualityOrSpeedBtn = TextView(this).apply {
            text = "128k MP3"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#0E1726",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 18f
                )
            } else {
                K2049HudPalette.frame(
                    this@MainActivity,
                    fillTopHex = "#0B1726",
                    fillBottomHex = "#07101B",
                    strokeHex = "#1E5273",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#38BDF8",
                    cutDp = 8f,
                    insetDp = 2f,
                    glowStrength = 0.4f
                )
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f)
            setOnClickListener { handleQualityOrSpeedClick() }
        }

        fullPrevBtn = K2049TransportStepView(this, isNext = false, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener {
                if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(-15_000L)
                else RadioCommander.prevRadioPreset(speakConfirm = false)
            }
        }

        val masterSize = dp(if (classic) 72 else 78)
        fullPlayPauseBtn = K2049FullMasterPlayView(this, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(masterSize, masterSize).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener { RadioCommander.togglePlayPause(this@MainActivity) }
        }

        fullNextBtn = K2049TransportStepView(this, isNext = true, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener {
                if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(30_000L)
                else RadioCommander.nextRadioPreset(speakConfirm = false)
            }
        }

        fullSleepBtn = K2049SleepHudButtonView(this, classicStyle = classic).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                dp(if (classic) 40 else 50),
                0.95f
            )
            setOnClickListener { showSleepTimerDialog() }
        }

        controlsRow.addView(fullQualityOrSpeedBtn)
        controlsRow.addView(fullPrevBtn)
        controlsRow.addView(fullPlayPauseBtn)
        controlsRow.addView(fullNextBtn)
        controlsRow.addView(fullSleepBtn)
        col.addView(controlsRow)

        val infoCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#0D1420",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 18f
                )
            } else {
                K2049DualCornerEpgDrawable(density)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        fullDescHeaderTv = TextView(this).apply {
            text = if (classic) "RAMÓWKA STACJI (EPG) // NA ANTENIE" else "[ RAMÓWKA STACJI (EPG) // NA ANTENIE ]"
            setTextColor(
                Color.parseColor(
                    if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                )
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
            letterSpacing = 0.04f
            if (!classic) {
                setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#99FF9800"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }
        fullDescBodyTv = TextView(this).apply {
            text = "Wybierz stację, aby zobaczyć aktualną audycję i ramówkę."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setLineSpacing(dp(3).toFloat(), 1.08f)
        }
        infoCard.addView(fullDescHeaderTv)
        infoCard.addView(fullDescBodyTv)
        col.addView(infoCard)

        scroll.addView(col)
        overlay.addView(scroll)
        return overlay
    }

    private fun applyHudSeekBarStyling(seekBar: SeekBar) {
        val density = resources.displayMetrics.density
        val trackHeight = (3.5f * density).toInt().coerceAtLeast(2)

        val bgTrack = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 4f * density
            setColor(Color.parseColor("#172C40"))
            setSize(-1, trackHeight)
        }
        val fgShape = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor("#00DCEB"), Color.parseColor("#7DD3FC"))
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 4f * density
            setSize(-1, trackHeight)
        }
        val progressClip = ClipDrawable(fgShape, Gravity.START, ClipDrawable.HORIZONTAL)
        val layers = LayerDrawable(arrayOf(bgTrack, progressClip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
        seekBar.progressDrawable = layers
        seekBar.splitTrack = false
        seekBar.thumb = HudGlowingSeekThumbDrawable(density)
    }

    // =========================================================================
    // PRZEŁĄCZANIE ZAKŁADEK I KATEGORII (Z ZACHOWANIEM POZYCJI LISTY)
    // =========================================================================

    private fun switchMainTab(newTab: MainTab) {
        if (activeTab == newTab) {
            if (openedPodcastChannel != null) {
                closeOpenedPodcastChannelAndRestoreList()
            } else {
                loadCurrentTabContent(resetScroll = true)
            }
            return
        }

        if (openedPodcastChannel == null) {
            captureCurrentCatalogScrollState()
        } else {
            openedPodcastChannel = null
        }

        activeTab = newTab

        if (newTab == MainTab.SEARCH) {
            chipsScrollView.visibility = View.GONE
            searchBarContainer.visibility = View.VISIBLE
        } else {
            searchBarContainer.visibility = View.GONE
            chipsScrollView.visibility = View.VISIBLE
            hideKeyboard(searchInputEt)
            rebuildCategoryChips()
        }

        updateBottomTabStyles()
        syncSystemBackCallbackState()

        val savedState = catalogScrollMemory[buildCurrentScrollMemoryKey()]
        val isDynamicPodcastSubtab = newTab == MainTab.PODCASTS &&
            (selectedPodcastChipId == "fav" || selectedPodcastChipId == "recent" || selectedPodcastChipId == "offline")

        if (savedState != null && savedState.cachedRows.isNotEmpty() && !isDynamicPodcastSubtab) {
            rowsAdapter.submitRowsAtPosition(
                newRows = savedState.cachedRows,
                scrollIndex = savedState.firstVisiblePos,
                topOffsetPx = savedState.topOffsetPx
            )
        } else {
            loadCurrentTabContent(resetScroll = true)
        }
    }

    private fun updateBottomTabStyles() {
        val classic = isClassicTheme
        if (classic) {
            fun styleClassic(btn: TextView, selected: Boolean) {
                if (selected) {
                    btn.background = K2049ClassicPalette.roundedShape(
                        this,
                        fillHex = "#121A26",
                        strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                        strokeWidthDp = 1.4f,
                        radiusDp = 14f
                    )
                    btn.setTextColor(Color.parseColor(K2049ClassicPalette.ACCENT_AMBER_BRIGHT))
                } else {
                    btn.background = K2049ClassicPalette.roundedShape(
                        this,
                        fillHex = "#0B111B",
                        strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                        strokeWidthDp = 1f,
                        radiusDp = 14f
                    )
                    btn.setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
                }
            }
            styleClassic(tabRadioBtn, activeTab == MainTab.RADIO)
            styleClassic(tabPodcastsBtn, activeTab == MainTab.PODCASTS)
            styleClassic(tabSearchBtn, activeTab == MainTab.SEARCH)
            return
        }

        val density = resources.displayMetrics.density
        fun styleHud(btn: TextView, icon: K2049TabVectorDrawable?, selected: Boolean) {
            if (selected) {
                btn.background = K2049HudFrameDrawable(
                    density = density,
                    fillTopColor = Color.parseColor("#241608"),
                    fillBottomColor = Color.parseColor("#130D06"),
                    strokeColor = Color.parseColor("#FFA726"),
                    glowColor = Color.parseColor(K2049HudPalette.ACCENT_AMBER),
                    bracketColor = Color.parseColor("#FFD54F"),
                    cutDp = 8f,
                    insetDp = 3f,
                    glowStrength = 0.9f,
                    showSideSparks = true
                )
                btn.setTextColor(Color.parseColor(K2049HudPalette.ACCENT_AMBER_BRIGHT))
                btn.setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#AAFF9800"))
                icon?.setTintHex(K2049HudPalette.ACCENT_AMBER_BRIGHT, glowing = true)
            } else {
                btn.background = K2049HudPalette.frame(
                    this,
                    fillTopHex = "#0A1522",
                    fillBottomHex = "#070E18",
                    strokeHex = "#1A4563",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#28A8C4",
                    cutDp = 8f,
                    insetDp = 3f,
                    glowStrength = 0.3f
                )
                btn.setTextColor(Color.parseColor(K2049HudPalette.ACCENT_CYAN_SOFT))
                btn.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                icon?.setTintHex(K2049HudPalette.ACCENT_CYAN_SOFT, glowing = false)
            }
        }
        styleHud(tabRadioBtn, tabRadioIcon, activeTab == MainTab.RADIO)
        styleHud(tabPodcastsBtn, tabPodcastsIcon, activeTab == MainTab.PODCASTS)
        styleHud(tabSearchBtn, tabSearchIcon, activeTab == MainTab.SEARCH)
    }

    private fun rebuildCategoryChips() {
        val classic = isClassicTheme
        val density = resources.displayMetrics.density
        chipsRowLayout.removeAllViews()

        data class ChipSpec(val id: String, val label: String)

        val specs = mutableListOf<ChipSpec>()
        val selectedId = if (activeTab == MainTab.RADIO) {
            specs.add(ChipSpec("fav", if (classic) "★ Ulubione" else "★ ULUBIONE"))
            specs.add(ChipSpec("recent", if (classic) "↺ Ostatnio" else "↺ OSTATNIE"))
            OnlineCatalogRepository.radioCategories.forEach { cat ->
                val title = if (classic) cat.title else cat.title.uppercase(Locale.forLanguageTag("pl-PL"))
                specs.add(ChipSpec(cat.id, title))
            }
            selectedRadioChipId
        } else {
            val offlineCount = MajsterOfflineStore.getAllEntries(this).size
            val offlineLabel = if (offlineCount > 0) {
                if (classic) "⬇ Offline ($offlineCount)" else "⬇ OFFLINE ($offlineCount)"
            } else {
                if (classic) "⬇ Offline" else "⬇ OFFLINE"
            }
            specs.add(ChipSpec("fav", if (classic) "★ Ulubione" else "★ ULUBIONE"))
            specs.add(ChipSpec("offline", offlineLabel))
            specs.add(ChipSpec("recent", if (classic) "↺ Ostatnio" else "↺ OSTATNIE"))
            OnlineCatalogRepository.podcastCategories.forEach { cat ->
                val title = if (classic) cat.title else cat.title.uppercase(Locale.forLanguageTag("pl-PL"))
                specs.add(ChipSpec(cat.id, title))
            }
            selectedPodcastChipId
        }

        var activeChipView: View? = null

        for (spec in specs) {
            val isSelected = (spec.id == selectedId)
            val chipTv = TextView(this).apply {
                text = spec.label
                setSingleLine(true)
                if (classic) {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setPadding(dp(16), dp(9), dp(16), dp(9))
                    if (isSelected) {
                        setTextColor(Color.parseColor("#0B0F17"))
                        background = K2049ClassicPalette.roundedShape(
                            this@MainActivity,
                            fillHex = K2049ClassicPalette.ACCENT_AMBER,
                            radiusDp = 20f
                        )
                    } else {
                        setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
                        background = K2049ClassicPalette.roundedShape(
                            this@MainActivity,
                            fillHex = "#0D1420",
                            strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                            strokeWidthDp = 1f,
                            radiusDp = 20f
                        )
                    }
                } else {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.create("sans-serif-condensed", if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                    letterSpacing = 0.05f
                    setPadding(dp(14), dp(9), dp(14), dp(9))
                    if (isSelected) {
                        setTextColor(Color.parseColor(K2049HudPalette.ACCENT_AMBER_BRIGHT))
                        setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#B0FF9800"))
                        background = K2049HudFrameDrawable(
                            density = density,
                            fillTopColor = Color.parseColor("#251708"),
                            fillBottomColor = Color.parseColor("#140D05"),
                            strokeColor = Color.parseColor("#FFA726"),
                            glowColor = Color.parseColor(K2049HudPalette.ACCENT_AMBER),
                            bracketColor = Color.parseColor("#FFD54F"),
                            cutDp = 6f,
                            insetDp = 3f,
                            glowStrength = 0.85f,
                            outerBrackets = true
                        )
                    } else {
                        setTextColor(Color.parseColor("#CBD5E1"))
                        background = K2049HudPalette.frame(
                            this@MainActivity,
                            fillTopHex = "#0A1421",
                            fillBottomHex = "#070E18",
                            strokeHex = "#1B3B56",
                            glowHex = K2049HudPalette.ACCENT_CYAN,
                            bracketHex = "#246B8E",
                            cutDp = 6f,
                            insetDp = 3f,
                            glowStrength = 0.2f
                        )
                    }
                }

                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = dp(if (classic) 8 else 6)
                }
                setOnClickListener {
                    if (openedPodcastChannel == null) {
                        captureCurrentCatalogScrollState()
                    }
                    if (activeTab == MainTab.RADIO) {
                        selectedRadioChipId = spec.id
                    } else {
                        selectedPodcastChipId = spec.id
                        openedPodcastChannel = null
                    }
                    rebuildCategoryChips()
                    syncSystemBackCallbackState()

                    val targetMemKey = buildCurrentScrollMemoryKey()
                    val mem = catalogScrollMemory[targetMemKey]
                    val isDynamic = activeTab == MainTab.PODCASTS &&
                        (spec.id == "fav" || spec.id == "recent" || spec.id == "offline")
                    if (mem != null && mem.cachedRows.isNotEmpty() && !isDynamic) {
                        rowsAdapter.submitRowsAtPosition(mem.cachedRows, mem.firstVisiblePos, mem.topOffsetPx)
                    } else {
                        loadCurrentTabContent(resetScroll = true)
                    }
                }
            }
            if (isSelected) activeChipView = chipTv
            chipsRowLayout.addView(chipTv)
        }

        chipsRowLayout.requestLayout()
        activeChipView?.let { target ->
            chipsScrollView.post {
                val scrollX = (target.left - (chipsScrollView.width / 3)).coerceAtLeast(0)
                chipsScrollView.smoothScrollTo(scrollX, 0)
            }
        }
    }

    private fun loadCurrentTabContent(resetScroll: Boolean) {
        contentLoadJob?.cancel()
        when (activeTab) {
            MainTab.RADIO -> loadRadioTabContent(resetScroll)
            MainTab.PODCASTS -> {
                val channel = openedPodcastChannel
                if (channel != null) {
                    loadPodcastChannelEpisodes(channel, resetScroll)
                } else {
                    loadPodcastCategoryContent(resetScroll)
                }
            }
            MainTab.SEARCH -> loadSearchContent(currentSearchQuery, resetScroll)
        }
    }

    private fun loadRadioTabContent(resetScroll: Boolean) {
        val chipId = selectedRadioChipId
        if (chipId == "fav") {
            val favs = FavoritesAndRecentsStore.getFavoriteRadios(this)
            val entries = favs.map { item ->
                val catPreset = Catalog.radios.firstOrNull { it.name.equals(item.name, ignoreCase = true) }
                if (catPreset != null) GridTileEntry.PresetRadio(catPreset)
                else GridTileEntry.OnlineRadio(item.name, item.subtitle, item.streamUrl, item.artworkUrl)
            }
            OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, favs.map { it.artworkUrl })
            submitGridTileEntries(entries, emptyMessage = "Brak ulubionych stacji. Kliknij ★ przy odtwarzanej stacji.", resetScroll = resetScroll)
            return
        }

        if (chipId == "recent") {
            val recents = FavoritesAndRecentsStore.getRecentRadios(this)
            val entries = recents.map { item ->
                val catPreset = Catalog.radios.firstOrNull { it.name.equals(item.name, ignoreCase = true) }
                if (catPreset != null) GridTileEntry.PresetRadio(catPreset)
                else GridTileEntry.OnlineRadio(item.name, item.subtitle, item.streamUrl, item.artworkUrl)
            }
            OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, recents.map { it.artworkUrl })
            submitGridTileEntries(entries, emptyMessage = "Brak ostatnio słuchanych stacji.", resetScroll = resetScroll)
            return
        }

        rowsAdapter.submitRows(listOf(UiRow.StatusInfo("Ładowanie polskich stacji radiowych...")), resetScroll = true)

        contentLoadJob = uiScope.launch {
            val stations = OnlineCatalogRepository.getRadiosForCategory(applicationContext, chipId)
            val entries = stations.map { hit ->
                val catPreset = Catalog.radios.firstOrNull { normalizePl(it.name) == normalizePl(hit.name) }
                if (catPreset != null) {
                    GridTileEntry.PresetRadio(catPreset)
                } else {
                    GridTileEntry.OnlineRadio(hit.name, hit.subtitle, hit.streamUrl, hit.artworkUrl, hit.variants)
                }
            }
            OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, stations.map { it.artworkUrl })
            submitGridTileEntries(entries, emptyMessage = "Nie udało się pobrać stacji w tej kategorii.", resetScroll = resetScroll)
        }
    }

    private fun loadPodcastCategoryContent(resetScroll: Boolean) {
        val chipId = selectedPodcastChipId
        if (chipId == "fav") {
            val favs = FavoritesAndRecentsStore.getFavoritePodcastsList(this)
            OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, favs.map { it.artworkUrl })
            val entries = favs.map { GridTileEntry.PodcastChannel(it) }
            submitGridTileEntries(entries, emptyMessage = "Brak ulubionych podcastów. Kliknij ★ na kanale lub odtwarzaczu.", resetScroll = resetScroll)
            return
        }

        if (chipId == "offline") {
            val offlineList = MajsterOfflineStore.getAllEntries(this)
            if (offlineList.isEmpty()) {
                rowsAdapter.submitRows(
                    listOf(
                        UiRow.SectionBanner(
                            title = "Tryb Offline • Bez internetu",
                            subtitle = "Pobierz wybrane odcinki przyciskiem „+ Offline” na liście odcinków"
                        ),
                        UiRow.StatusInfo("Brak pobranych odcinków na dysku. Wejdź w dowolny podcast i kliknij „+ Offline” przy odcinku, aby słuchać bez zasięgu.")
                    ),
                    resetScroll = resetScroll
                )
            } else {
                val totalBytes = MajsterOfflineStore.getTotalStorageBytes(this)
                val rows = ArrayList<UiRow>(offlineList.size + 1)
                rows.add(
                    UiRow.SectionBanner(
                        title = "Dostępne Offline (${offlineList.size})",
                        subtitle = "Zajęte miejsce: ${MajsterOfflineStore.formatSizeMb(totalBytes)} • Działa bez zasięgu sieci"
                    )
                )
                offlineList.forEach { entry -> rows.add(UiRow.OfflineEpisodeCard(entry)) }
                rowsAdapter.submitRows(rows, resetScroll = resetScroll)
            }
            return
        }

        if (chipId == "recent") {
            val savedList = PodcastHistoryStore.getAll(this)
            if (savedList.isEmpty()) {
                rowsAdapter.submitRows(
                    listOf(UiRow.StatusInfo("Brak rozpoczętych odcinków. Wybierz kategorię powyżej, aby posłuchać podcastu.")),
                    resetScroll = resetScroll
                )
            } else {
                OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, savedList.map { it.artworkUrl })
                val rows = ArrayList<UiRow>(savedList.size + 1)
                rows.add(
                    UiRow.SectionBanner(
                        title = "Historia odsłuchu (${savedList.size})",
                        subtitle = "Kliknij „☰ Odcinki” przy pozycji, aby wejść w pełny spis podcastu"
                    )
                )
                savedList.forEach { rows.add(UiRow.SavedEpisodeCard(it)) }
                rowsAdapter.submitRows(rows, resetScroll = resetScroll)
            }
            return
        }

        rowsAdapter.submitRows(listOf(UiRow.StatusInfo("Ładowanie polskich podcastów z kategorii...")), resetScroll = true)

        contentLoadJob = uiScope.launch {
            val channels = OnlineCatalogRepository.getPodcastsForCategory(applicationContext, chipId)
            OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, channels.map { it.artworkUrl })
            val entries = channels.map { GridTileEntry.PodcastChannel(it) }
            submitGridTileEntries(entries, emptyMessage = "Brak podcastów w tej kategorii.", resetScroll = resetScroll)
        }
    }

    private fun openPodcastChannel(preset: PodcastPreset) {
        navigateToPodcastEpisodeList(preset)
    }

    private fun getInstantCachedEpisodesLocal(preset: PodcastPreset): List<EpisodeItem> {
        val key = normalizePl(preset.name)
        if (key.isBlank()) return emptyList()
        localEpisodesRamCache.get(key)?.takeIf { it.isNotEmpty() }?.let { return it }

        return try {
            val raw = getSharedPreferences("k2049_rss_episodes_cache_v2", Context.MODE_PRIVATE).getString("eps_$key", null)
                ?: getSharedPreferences("majster_ep_ui_cache_v1", Context.MODE_PRIVATE).getString("eps_$key", null)
                ?: return MajsterOfflineStore.getEntriesForPodcast(this, preset.name).map { it.toEpisodeItem() }
            val arr = JSONArray(raw)
            val out = ArrayList<EpisodeItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val u = o.optString("u")
                if (u.startsWith("http")) {
                    out.add(
                        EpisodeItem(
                            title = o.optString("t", "Odcinek #${i + 1}"),
                            audioUrl = u,
                            pubDate = o.optString("p", ""),
                            durationLabel = o.optString("dl", ""),
                            description = o.optString("desc", ""),
                            durationMs = o.optLong("dm", 0L),
                            artworkUrl = o.optString("art", "")
                        )
                    )
                }
            }
            if (out.isNotEmpty()) {
                localEpisodesRamCache.put(key, out)
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveInstantCachedEpisodesLocal(preset: PodcastPreset, list: List<EpisodeItem>) {
        val key = normalizePl(preset.name)
        if (key.isBlank() || list.isEmpty()) return
        localEpisodesRamCache.put(key, list)
        runCatching {
            val arr = JSONArray()
            list.take(60).forEach { ep: EpisodeItem ->
                arr.put(
                    JSONObject().apply {
                        put("t", ep.title)
                        put("u", ep.audioUrl)
                        put("p", ep.pubDate)
                        put("dl", ep.durationLabel)
                        put("desc", ep.description.take(1800))
                        put("dm", ep.durationMs)
                        put("art", ep.artworkUrl)
                    }
                )
            }
            getSharedPreferences("majster_ep_ui_cache_v1", Context.MODE_PRIVATE)
                .edit()
                .putString("eps_$key", arr.toString())
                .putLong("ts_$key", System.currentTimeMillis())
                .apply()
        }
    }

    private fun loadPodcastChannelEpisodes(preset: PodcastPreset, resetScroll: Boolean) {
        val offlineForPod = MajsterOfflineStore.getEntriesForPodcast(this, preset.name).size
        val subWithOffline = if (offlineForPod > 0) {
            "⬇ $offlineForPod offline • ${preset.subtitle}"
        } else {
            preset.subtitle
        }

        val banner = UiRow.SectionBanner(
            title = preset.name,
            subtitle = subWithOffline,
            showBackToCategories = true,
            podcastForFavToggle = preset
        )

        val cachedEps: List<EpisodeItem> = getInstantCachedEpisodesLocal(preset)
        if (cachedEps.isNotEmpty()) {
            val instantRows = ArrayList<UiRow>(cachedEps.size + 1)
            instantRows.add(banner)
            cachedEps.forEachIndexed { idx: Int, ep: EpisodeItem ->
                instantRows.add(UiRow.EpisodeCard(preset, ep, idx))
            }
            rowsAdapter.submitRows(instantRows, resetScroll = resetScroll)
            if (hasActiveInternetLocal()) {
                OnlineArtworkCache.prefetchUrlsInBackground(
                    applicationContext,
                    listOf(preset.artworkUrl) + cachedEps.take(35).map { it.artworkUrl }
                )
            }
        } else {
            rowsAdapter.submitRows(
                listOf(banner, UiRow.StatusInfo("Pobieranie listy odcinków ${preset.name}...")),
                resetScroll = true
            )
        }

        contentLoadJob = uiScope.launch {
            val freshEps = withContext(Dispatchers.IO) {
                RadioCommander.fetchPodcastEpisodesList(preset, maxCount = 65)
            }
            if (openedPodcastChannel?.name != preset.name) return@launch

            if (freshEps.isNotEmpty()) {
                saveInstantCachedEpisodesLocal(preset, freshEps)
                if (hasActiveInternetLocal()) {
                    OnlineArtworkCache.prefetchUrlsInBackground(
                        applicationContext,
                        listOf(preset.artworkUrl) + freshEps.take(40).map { it.artworkUrl }
                    )
                }
                if (cachedEps.isEmpty() || freshEps.first().audioUrl != cachedEps.first().audioUrl || freshEps.size != cachedEps.size) {
                    val nowOffline = MajsterOfflineStore.getEntriesForPodcast(this@MainActivity, preset.name).size
                    val countSub = buildString {
                        append("${freshEps.size} odcinków")
                        if (nowOffline > 0) append(" • ⬇ $nowOffline offline")
                        if (preset.subtitle.isNotBlank()) append(" • ${preset.subtitle}")
                    }
                    val updatedRows = ArrayList<UiRow>(freshEps.size + 1)
                    updatedRows.add(
                        UiRow.SectionBanner(
                            title = preset.name,
                            subtitle = countSub,
                            showBackToCategories = true,
                            podcastForFavToggle = preset
                        )
                    )
                    freshEps.forEachIndexed { idx: Int, ep: EpisodeItem ->
                        updatedRows.add(UiRow.EpisodeCard(preset, ep, idx))
                    }
                    rowsAdapter.submitRows(updatedRows, resetScroll = cachedEps.isEmpty())
                }
            } else if (cachedEps.isEmpty()) {
                rowsAdapter.submitRows(
                    listOf(banner, UiRow.StatusInfo("Brak połączenia z siecią i brak zapisanych odcinków Offline dla „${preset.name}”.")),
                    resetScroll = false
                )
            }
        }
    }

    private fun loadSearchContent(rawQuery: String, resetScroll: Boolean) {
        val opened = openedPodcastChannel
        if (opened != null) {
            loadPodcastChannelEpisodes(opened, resetScroll)
            return
        }

        val q = rawQuery.trim()
        if (q.length < 2) {
            val starterEntries = Catalog.radios.take(6).map { GridTileEntry.PresetRadio(it) } +
                Catalog.podcasts.take(6).map { GridTileEntry.PodcastChannel(it) }
            val rows = mutableListOf<UiRow>(
                UiRow.SectionBanner("Wyszukiwarka K-2049", "Wpisz nazwę polskiej stacji lub podcastu powyżej")
            )
            rows.addAll(pairIntoTwoColumns(starterEntries))
            rowsAdapter.submitRows(rows, resetScroll = resetScroll)
            return
        }

        rowsAdapter.submitRows(listOf(UiRow.StatusInfo("Szukam „$q” w polskich stacjach i podcastach...")), resetScroll = true)

        contentLoadJob = uiScope.launch {
            val norm = normalizePl(q)

            val localRadios = Catalog.radios.filter { r ->
                normalizePl(r.name).contains(norm) || r.keywords.any { it.contains(norm) }
            }
            val onlineRadios = withContext(Dispatchers.IO) {
                RadioCommander.searchRadioBrowserStations(q, limit = 14)
            }
            val localPods = Catalog.podcasts.filter { p ->
                normalizePl(p.name).contains(norm) || p.keywords.any { it.contains(norm) }
            }
            val onlinePods = withContext(Dispatchers.IO) {
                OnlineCatalogRepository.searchItunesPodcastsOnline(q, limit = 16, strictPolishOnly = true)
            }

            val radioEntries = mutableListOf<GridTileEntry>()
            val seenR = HashSet<String>()
            localRadios.forEach { r ->
                if (seenR.add(normalizePl(r.name))) radioEntries.add(GridTileEntry.PresetRadio(r))
            }
            onlineRadios.forEach { h ->
                if (seenR.add(normalizePl(h.name))) {
                    radioEntries.add(GridTileEntry.OnlineRadio(h.name, h.subtitle, h.streamUrl, h.artworkUrl, h.variants))
                }
            }

            val podEntries = mutableListOf<GridTileEntry>()
            val seenP = HashSet<String>()
            localPods.forEach { p ->
                if (seenP.add(normalizePl(p.name))) podEntries.add(GridTileEntry.PodcastChannel(p))
            }
            onlinePods.forEach { p ->
                if (seenP.add(normalizePl(p.name))) podEntries.add(GridTileEntry.PodcastChannel(p))
            }

            OnlineArtworkCache.prefetchUrlsInBackground(
                applicationContext,
                onlineRadios.map { it.artworkUrl } + onlinePods.map { it.artworkUrl }
            )

            val outRows = mutableListOf<UiRow>()
            if (radioEntries.isNotEmpty()) {
                outRows.add(UiRow.SectionBanner("Stacje Radiowe (${radioEntries.size})", "Kliknij kafelek, aby uruchomić na żywo"))
                outRows.addAll(pairIntoTwoColumns(radioEntries))
            }
            if (podEntries.isNotEmpty()) {
                outRows.add(UiRow.SectionBanner("Polskie Podcasty (${podEntries.size})", "Kliknij kafelek, aby zobaczyć spis odcinków"))
                outRows.addAll(pairIntoTwoColumns(podEntries))
            }
            if (outRows.isEmpty()) {
                outRows.add(UiRow.StatusInfo("Brak wyników dla zapytania „$q”."))
            }
            rowsAdapter.submitRows(outRows, resetScroll = resetScroll)
        }
    }

    private fun submitGridTileEntries(entries: List<GridTileEntry>, emptyMessage: String, resetScroll: Boolean) {
        if (entries.isEmpty()) {
            rowsAdapter.submitRows(listOf(UiRow.StatusInfo(emptyMessage)), resetScroll = resetScroll)
        } else {
            rowsAdapter.submitRows(pairIntoTwoColumns(entries), resetScroll = resetScroll)
        }
    }

    private fun pairIntoTwoColumns(entries: List<GridTileEntry>): List<UiRow> {
        val out = ArrayList<UiRow>((entries.size + 1) / 2)
        var i = 0
        while (i < entries.size) {
            val left = entries.get(i)
            val right = entries.getOrNull(i + 1)
            out.add(UiRow.TwoColumnTiles(left, right))
            i += 2
        }
        return out
    }

    // =========================================================================
    // AKCJE OFFLINE I OZNACZANIA ODCINKA JAKO ODSŁUCHANY (✓ UKOŃCZONO)
    // =========================================================================

    private fun handleEpisodeOfflineActionClick(podcast: PodcastPreset, ep: EpisodeItem) {
        val url = ep.audioUrl.trim()
        if (url.isBlank()) return

        when {
            MajsterOfflineStore.isDownloading(url) -> {
                MajsterOfflineStore.cancelDownload(this, url)
                Toast.makeText(this, "Anulowano pobieranie odcinka.", Toast.LENGTH_SHORT).show()
                refreshVisibleEpisodeCardsLive()
            }
            MajsterOfflineStore.isDownloaded(this, url) -> {
                val entry = MajsterOfflineStore.getEntry(this, url)
                val sizeStr = if (entry != null) " (${MajsterOfflineStore.formatSizeMb(entry.fileSizeBytes)})" else ""
                AlertDialog.Builder(this)
                    .setTitle("Odcinek dostępny Offline$sizeStr")
                    .setMessage("Czy chcesz usunąć pobrany plik z pamięci telefonu?\n\n„${ep.title}”")
                    .setPositiveButton("Usuń z Offline") { d, _ ->
                        MajsterOfflineStore.deleteEpisode(this, url)
                        Toast.makeText(this, "Usunięto plik Offline.", Toast.LENGTH_SHORT).show()
                        d.dismiss()
                    }
                    .setNegativeButton("Zostaw", null)
                    .show()
            }
            else -> {
                OnlineCatalogRepository.registerPodcast(podcast)
                val epWithArt = if (ep.artworkUrl.isNotBlank()) ep else ep.copy(artworkUrl = podcast.artworkUrl)
                MajsterOfflineStore.startDownload(
                    this,
                    podcast.name,
                    epWithArt,
                    podcast.artworkUrl,
                    podcast.accentHex
                )
                Toast.makeText(this, "Pobieram do pamięci Offline: ${ep.title.take(42)}...", Toast.LENGTH_SHORT).show()
                refreshVisibleEpisodeCardsLive()
            }
        }
    }

    private fun toggleEpisodeCompletedManual(podcast: PodcastPreset, ep: EpisodeItem) {
        val currentlyDone = PodcastHistoryStore.isEpisodeCompleted(this, ep.audioUrl, ep.title)
        if (currentlyDone) {
            PodcastHistoryStore.markEpisodeUnplayed(this, ep.audioUrl, ep.title)
            Toast.makeText(this, "Oznaczono jako nieodsłuchany", Toast.LENGTH_SHORT).show()
        } else {
            PodcastHistoryStore.markEpisodeCompleted(
                context = this,
                podcastName = podcast.name,
                ep = ep,
                accentHex = podcast.accentHex,
                fallbackArtworkUrl = podcast.artworkUrl
            )
            Toast.makeText(this, "Oznaczono jako ukończony ✓", Toast.LENGTH_SHORT).show()
        }

        if (activeTab == MainTab.PODCASTS && openedPodcastChannel == null && selectedPodcastChipId == "recent") {
            loadPodcastCategoryContent(resetScroll = false)
        } else {
            refreshVisibleEpisodeCardsLive()
        }
    }

    private fun refreshVisibleEpisodeCardsLive() {
        if (!::contentListView.isInitialized) return
        for (i in 0 until contentListView.childCount) {
            val child = contentListView.getChildAt(i) ?: continue
            val holder = child.tag as? EpisodeRowHolder ?: continue
            val boundPod = holder.boundPodcast ?: continue
            val boundEp = holder.boundEpisode ?: continue
            updateEpisodeHolderDynamicState(holder, boundPod, boundEp, holder.boundSavedOverride)
        }
    }

    private fun updateEpisodeHolderDynamicState(
        holder: EpisodeRowHolder,
        podcast: PodcastPreset,
        ep: EpisodeItem,
        savedOverride: SavedProgress?
    ) {
        val classic = isClassicTheme
        val isCurrentEp = RadioCommander.isPodcastMode &&
            RadioCommander.currentEpisode?.audioUrl == ep.audioUrl

        holder.innerCard.background = if (isCurrentEp) holder.activeBg else holder.idleBg
        holder.playBtn.setPlayingEpisodeState(isCurrentEp && RadioCommander.isPlaying, isCurrentEp)

        val livePosMs = if (isCurrentEp) RadioCommander.getPositionMs() else -1L
        val liveDurMs = if (isCurrentEp) RadioCommander.getDurationMs() else -1L

        val stored = PodcastHistoryStore.getForEpisode(this, ep.audioUrl, ep.title) ?: savedOverride
        val effPosMs = if (livePosMs > 0L) livePosMs else (stored?.positionMs ?: 0L)
        val effDurMs = when {
            liveDurMs > 0L -> liveDurMs
            (stored?.durationMs ?: 0L) > 0L -> stored!!.durationMs
            else -> ep.durationMs
        }

        val isCompleted = (stored?.isCompleted == true && !isCurrentEp) ||
            PodcastHistoryStore.isPositionConsideredCompleted(effPosMs, effDurMs)

        val progressFraction = when {
            isCompleted -> 1f
            effDurMs > 0L && effPosMs > 0L -> (effPosMs.toFloat() / effDurMs.toFloat()).coerceIn(0f, 1f)
            effPosMs > 15_000L -> 0.08f
            else -> 0f
        }

        val isDownloaded = MajsterOfflineStore.isDownloaded(this, ep.audioUrl)
        val isDownloading = MajsterOfflineStore.isDownloading(ep.audioUrl)
        val dlPct = MajsterOfflineStore.getDownloadProgress(ep.audioUrl) ?: 0
        val offlineEntry = if (isDownloaded) MajsterOfflineStore.getEntry(this, ep.audioUrl) else null

        val sb = SpannableStringBuilder()
        if (ep.pubDate.isNotBlank()) {
            sb.append(formatShortPubDate(ep.pubDate))
        }

        when {
            isCompleted -> {
                if (sb.isNotEmpty()) sb.append(" • ")
                val startDone = sb.length
                sb.append("Ukończono ✓")
                sb.setSpan(
                    ForegroundColorSpan(Color.parseColor("#4ADE80")),
                    startDone,
                    sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            effPosMs >= 5_000L -> {
                if (sb.isNotEmpty()) sb.append(" • ")
                val remMs = (effDurMs - effPosMs).coerceAtLeast(0L)
                val startRem = sb.length
                if (effDurMs > 0L && remMs > 0L) {
                    sb.append(PodcastHistoryStore.formatRemainingTimePl(remMs))
                } else {
                    sb.append("wznów od ${(effPosMs / 60_000L).coerceAtLeast(1L)} min")
                }
                sb.setSpan(
                    ForegroundColorSpan(Color.parseColor(if (classic) "#F8FAFC" else "#E2E8F0")),
                    startRem,
                    sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            ep.durationLabel.isNotBlank() -> {
                if (sb.isNotEmpty()) sb.append(" • ")
                sb.append(ep.durationLabel)
            }
        }

        if (isDownloaded && offlineEntry != null) {
            if (sb.isNotEmpty()) sb.append(" • ")
            val startOff = sb.length
            sb.append("⬇ ${MajsterOfflineStore.formatSizeMb(offlineEntry.fileSizeBytes)}")
            sb.setSpan(
                ForegroundColorSpan(Color.parseColor("#38BDF8")),
                startOff,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        if (sb.isEmpty()) sb.append("Podcast • Polska")
        holder.metaTv.text = sb

        if (!isCompleted && progressFraction > 0.005f) {
            holder.progressBar.visibility = View.VISIBLE
            holder.progressBar.setProgressFraction(
                fraction = progressFraction,
                accentColor = Color.parseColor(if (isCurrentEp) "#FFB74D" else "#F8FAFC")
            )
        } else {
            holder.progressBar.visibility = View.GONE
        }

        holder.offlineBtn.bindState(
            downloaded = isDownloaded,
            downloading = isDownloading,
            progressPct = dlPct,
            classic = classic
        )

        if (isCompleted) {
            holder.markPlayedBtn.text = "✓ Odsłuchane"
            holder.markPlayedBtn.setTextColor(Color.parseColor("#4ADE80"))
            holder.markPlayedBtn.background = K2049ClassicPalette.roundedShape(
                this,
                fillHex = "#0B261A",
                strokeHex = "#22C55E",
                strokeWidthDp = 1f,
                radiusDp = 12f
            )
        } else {
            holder.markPlayedBtn.text = "✓ Oznacz"
            holder.markPlayedBtn.setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
            holder.markPlayedBtn.background = K2049ClassicPalette.roundedShape(
                this,
                fillHex = if (classic) "#0D1522" else "#0A1523",
                strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                strokeWidthDp = 1f,
                radiusDp = 12f
            )
        }
    }

    private fun formatShortPubDate(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val noDayName = trimmed.substringAfter(", ", trimmed)
        val tokens = noDayName.split(Regex("\\s+")).filter { it.isNotBlank() }
        return if (tokens.size >= 3 && tokens[0].all { it.isDigit() }) {
            "${tokens[0]} ${tokens[1]} ${tokens[2]}"
        } else {
            trimmed.take(16)
        }
    }

    // =========================================================================
    // ADAPTER Z VIEWHOLDEREM (0 MS ODŚWIEŻANIA + PRZYWRACANIE POZYCJI LISTY)
    // =========================================================================

    private fun isEntryCurrentlyActive(entry: GridTileEntry): Boolean {
        return when (entry) {
            is GridTileEntry.PresetRadio -> !RadioCommander.isPodcastMode &&
                RadioCommander.currentStationTitle.equals(entry.preset.name, ignoreCase = true)
            is GridTileEntry.OnlineRadio -> !RadioCommander.isPodcastMode &&
                RadioCommander.currentStationTitle.equals(entry.name, ignoreCase = true)
            is GridTileEntry.PodcastChannel -> RadioCommander.isPodcastMode &&
                (RadioCommander.currentPodcastPreset?.name ?: RadioCommander.currentStationTitle)
                    .equals(entry.preset.name, ignoreCase = true)
        }
    }

    private inner class K2049RowsAdapter : BaseAdapter() {
        private val rows = ArrayList<UiRow>()

        fun snapshotRows(): List<UiRow> = ArrayList(rows)

        fun submitRows(newRows: List<UiRow>, resetScroll: Boolean) {
            val applyUpdate = {
                rows.clear()
                rows.addAll(newRows)
                notifyDataSetChanged()
                if (resetScroll && rows.isNotEmpty()) {
                    contentListView.setSelection(0)
                }
                contentListView.invalidateViews()
                contentListView.requestLayout()
                contentListView.postInvalidateOnAnimation()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) applyUpdate()
            else mainHandler.post { applyUpdate() }
        }

        fun submitRowsAtPosition(newRows: List<UiRow>, scrollIndex: Int, topOffsetPx: Int) {
            val applyUpdate = {
                rows.clear()
                rows.addAll(newRows)
                notifyDataSetChanged()
                if (rows.isNotEmpty()) {
                    val safeIndex = scrollIndex.coerceIn(0, rows.size - 1)
                    contentListView.setSelectionFromTop(safeIndex, topOffsetPx)
                    contentListView.post {
                        if (rows.isNotEmpty()) {
                            contentListView.setSelectionFromTop(
                                safeIndex.coerceIn(0, rows.size - 1),
                                topOffsetPx
                            )
                        }
                    }
                }
                contentListView.invalidateViews()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) applyUpdate()
            else mainHandler.post { applyUpdate() }
        }

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): UiRow = rows.get(position)
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 4

        override fun getItemViewType(position: Int): Int = when (rows.get(position)) {
            is UiRow.TwoColumnTiles -> 0
            is UiRow.EpisodeCard, is UiRow.SavedEpisodeCard, is UiRow.OfflineEpisodeCard -> 1
            is UiRow.SectionBanner -> 2
            is UiRow.StatusInfo -> 3
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            return when (val item = rows.get(position)) {
                is UiRow.TwoColumnTiles -> bindTwoColumnRow(item, convertView)
                is UiRow.EpisodeCard -> bindEpisodeRow(
                    podcast = item.podcast,
                    ep = item.episode,
                    savedProgress = null,
                    offlineEntry = null,
                    showSeriesJumpBtn = false,
                    convertView = convertView
                )
                is UiRow.SavedEpisodeCard -> {
                    val s = item.saved
                    val offEntry = MajsterOfflineStore.getEntry(this@MainActivity, s.audioUrl)
                    val pod = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
                        context = this@MainActivity,
                        podcastName = s.podcastName,
                        fallbackArtworkUrl = s.artworkUrl.ifBlank { offEntry?.artworkUrl.orEmpty() },
                        fallbackRssUrl = offEntry?.rssUrl.orEmpty(),
                        fallbackItunesId = offEntry?.itunesId.orEmpty()
                    )
                    val ep = offEntry?.toEpisodeItem() ?: EpisodeItem(
                        title = s.episodeTitle,
                        audioUrl = s.audioUrl,
                        pubDate = "Ostatnio słuchane",
                        durationLabel = if (s.durationMs > 0L) "${s.durationMs / 60_000L} min" else "",
                        description = "",
                        durationMs = s.durationMs,
                        artworkUrl = s.artworkUrl
                    )
                    bindEpisodeRow(
                        podcast = pod,
                        ep = ep,
                        savedProgress = s,
                        offlineEntry = offEntry,
                        showSeriesJumpBtn = true,
                        convertView = convertView
                    )
                }
                is UiRow.OfflineEpisodeCard -> {
                    val e = item.entry
                    val pod = OnlineCatalogRepository.resolveOrBuildPodcastPreset(
                        context = this@MainActivity,
                        podcastName = e.podcastName,
                        fallbackArtworkUrl = e.artworkUrl,
                        fallbackRssUrl = e.rssUrl,
                        fallbackItunesId = e.itunesId
                    )
                    bindEpisodeRow(
                        podcast = pod,
                        ep = e.toEpisodeItem(),
                        savedProgress = null,
                        offlineEntry = e,
                        showSeriesJumpBtn = true,
                        convertView = convertView
                    )
                }
                is UiRow.SectionBanner -> bindBannerRow(item, convertView)
                is UiRow.StatusInfo -> bindStatusRow(item, convertView)
            }
        }

        private fun bindTwoColumnRow(row: UiRow.TwoColumnTiles, convertView: View?): View {
            val holder: TwoTileHolder
            val root: LinearLayout
            if (convertView != null && convertView.tag is TwoTileHolder) {
                root = convertView as LinearLayout
                holder = convertView.tag as TwoTileHolder
            } else {
                root = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                val leftCard = createCompactTileCard()
                val rightCard = createCompactTileCard()
                leftCard.root.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(4)
                }
                rightCard.root.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(4)
                }
                root.addView(leftCard.root)
                root.addView(rightCard.root)
                holder = TwoTileHolder(leftCard, rightCard)
                root.tag = holder
            }

            populateCompactTile(holder.left, row.left)
            if (row.right != null) {
                holder.right.root.visibility = View.VISIBLE
                populateCompactTile(holder.right, row.right)
            } else {
                holder.right.root.visibility = View.INVISIBLE
                holder.right.root.setOnClickListener(null)
            }
            return root
        }

        private fun createCompactTileCard(): SingleTileRefs {
            val classic = isClassicTheme
            val density = resources.displayMetrics.density

            val idleDrawable: Drawable = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = K2049ClassicPalette.BG_CARD,
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 16f
                )
            } else {
                K2049HudFrameDrawable(
                    density = density,
                    fillTopColor = Color.parseColor("#0D1A2B"),
                    fillBottomColor = Color.parseColor("#08101C"),
                    strokeColor = Color.parseColor("#1B4463"),
                    glowColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                    bracketColor = Color.parseColor("#24C4DC"),
                    cutDp = 9f,
                    insetDp = 2.5f,
                    glowStrength = 0.45f,
                    showPlusCrosshair = true
                )
            }

            val activeDrawable: Drawable = if (classic) {
                K2049ClassicPalette.roundedShape(
                    this@MainActivity,
                    fillHex = "#182130",
                    strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                    strokeWidthDp = 1.4f,
                    radiusDp = 16f
                )
            } else {
                K2049HudFrameDrawable(
                    density = density,
                    fillTopColor = Color.parseColor("#21170B"),
                    fillBottomColor = Color.parseColor("#0E131D"),
                    strokeColor = Color.parseColor("#FFA726"),
                    glowColor = Color.parseColor(K2049HudPalette.ACCENT_AMBER),
                    bracketColor = Color.parseColor("#FFD54F"),
                    cutDp = 9f,
                    insetDp = 2.5f,
                    glowStrength = 0.85f,
                    showPlusCrosshair = true
                )
            }

            val card = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(if (classic) 10 else 9))
                background = idleDrawable
                minimumHeight = dp(if (classic) 76 else 80)
            }

            val iv: ImageView
            if (classic) {
                iv = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = K2049ClassicPalette.roundedShape(this@MainActivity, "#1A2436", radiusDp = 12f)
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(dp(54), dp(54)).apply {
                        rightMargin = dp(10)
                    }
                }
                card.addView(iv)
            } else {
                val artBox = FrameLayout(this@MainActivity).apply {
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                    background = K2049ClassicPalette.roundedShape(
                        this@MainActivity,
                        fillHex = "#122438",
                        strokeHex = "#226085",
                        strokeWidthDp = 1f,
                        radiusDp = 11f
                    )
                    layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply {
                        rightMargin = dp(9)
                    }
                }
                iv = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = K2049ClassicPalette.roundedShape(this@MainActivity, "#152234", radiusDp = 9f)
                    clipToOutline = true
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                artBox.addView(iv)
                card.addView(artBox)
            }

            val textCol = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleTv = TextView(this@MainActivity).apply {
                setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (classic) 14.5f else 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                if (!classic) setPadding(0, 0, dp(8), 0)
            }
            val subTv = TextView(this@MainActivity).apply {
                setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (classic) 11.5f else 10.8f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(2)
                }
            }

            val badgeRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                visibility = if (classic) View.GONE else View.VISIBLE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(4)
                }
            }
            val signalBarsView = K2049MiniSignalBarsView(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(12), dp(9)).apply {
                    rightMargin = dp(5)
                }
            }
            val badgeTv = TextView(this@MainActivity).apply {
                text = "● LIVE"
                setTextColor(Color.parseColor(K2049HudPalette.ACCENT_AMBER_BRIGHT))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                letterSpacing = 0.06f
                setSingleLine(true)
            }
            badgeRow.addView(signalBarsView)
            badgeRow.addView(badgeTv)

            textCol.addView(titleTv)
            textCol.addView(subTv)
            textCol.addView(badgeRow)
            card.addView(textCol)

            return SingleTileRefs(card, iv, titleTv, subTv, signalBarsView, badgeTv, idleDrawable, activeDrawable)
        }

        private fun populateCompactTile(refs: SingleTileRefs, entry: GridTileEntry) {
            val classic = isClassicTheme
            val isActive = isEntryCurrentlyActive(entry)
            refs.root.background = if (isActive) refs.activeBg else refs.idleBg

            when (entry) {
                is GridTileEntry.PresetRadio -> {
                    val r = entry.preset
                    refs.titleTv.text = r.name
                    refs.subTv.text = r.subtitle
                    refs.subTv.setTextColor(Color.parseColor(if (classic) "#64748B" else "#94A3B8"))
                    refs.signalBarsView.visibility = View.GONE
                    refs.badgeTv.text = if (isActive && RadioCommander.isPlaying) "● ON AIR" else "● LIVE"
                    bindArtworkFast(refs.artIv, r.artworkUrl, "R_${r.name}") {
                        CarArtGenerator.getRadioLogoBytes(r)
                    }
                    refs.root.setOnClickListener {
                        RadioCommander.playRadioPreset(r, speakConfirm = false)
                    }
                }
                is GridTileEntry.OnlineRadio -> {
                    refs.titleTv.text = entry.name
                    refs.subTv.text = entry.subtitle.ifBlank { if (classic) "Polska • Live" else "Polska • 128 KBPS" }
                    refs.subTv.setTextColor(Color.parseColor(if (classic) "#64748B" else "#94A3B8"))
                    refs.signalBarsView.visibility = View.GONE
                    refs.badgeTv.text = if (isActive && RadioCommander.isPlaying) "● ON AIR" else "● LIVE"
                    bindArtworkFast(refs.artIv, entry.artworkUrl, "OR_${entry.name}") {
                        CarArtGenerator.getOnlineStationFallbackBytes(entry.name)
                    }
                    refs.root.setOnClickListener {
                        playOnlineStationDirectly(entry)
                    }
                }
                is GridTileEntry.PodcastChannel -> {
                    val p = entry.preset
                    val offCount = MajsterOfflineStore.getEntriesForPodcast(this@MainActivity, p.name).size
                    refs.titleTv.text = p.name
                    refs.subTv.text = if (offCount > 0) "⬇ $offCount offline • ${p.subtitle}" else p.subtitle
                    refs.subTv.setTextColor(
                        Color.parseColor(
                            if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                        )
                    )
                    refs.signalBarsView.visibility = View.VISIBLE
                    refs.badgeTv.text = if (offCount > 0) "⬇ OFFLINE" else "● ODCINKI"
                    bindArtworkFast(refs.artIv, p.artworkUrl, "P_${p.name}") {
                        CarArtGenerator.getPodcastLogoBytes(p)
                    }
                    refs.root.setOnClickListener {
                        openPodcastChannel(p)
                    }
                }
            }
        }

        private fun bindEpisodeRow(
            podcast: PodcastPreset,
            ep: EpisodeItem,
            savedProgress: SavedProgress?,
            offlineEntry: OfflineEpisodeEntry?,
            showSeriesJumpBtn: Boolean,
            convertView: View?
        ): View {
            val classic = isClassicTheme
            val density = resources.displayMetrics.density
            val holder: EpisodeRowHolder
            val card: LinearLayout
            if (convertView != null && convertView.tag is EpisodeRowHolder) {
                card = convertView as LinearLayout
                holder = convertView.tag as EpisodeRowHolder
            } else {
                val outer = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(5), 0, dp(5))
                }
                val innerIdleBg: Drawable = if (classic) {
                    K2049ClassicPalette.roundedShape(
                        this@MainActivity,
                        fillHex = K2049ClassicPalette.BG_CARD,
                        strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                        strokeWidthDp = 1f,
                        radiusDp = 18f
                    )
                } else {
                    K2049HudFrameDrawable(
                        density = density,
                        fillTopColor = Color.parseColor("#0C1828"),
                        fillBottomColor = Color.parseColor("#08101C"),
                        strokeColor = Color.parseColor("#1B4463"),
                        glowColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                        bracketColor = Color.parseColor("#24C4DC"),
                        cutDp = 11f,
                        insetDp = 3f,
                        glowStrength = 0.45f,
                        showPlusCrosshair = true
                    )
                }
                val innerActiveBg: Drawable = if (classic) {
                    K2049ClassicPalette.roundedShape(
                        this@MainActivity,
                        fillHex = "#182232",
                        strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                        strokeWidthDp = 1.4f,
                        radiusDp = 18f
                    )
                } else {
                    K2049HudFrameDrawable(
                        density = density,
                        fillTopColor = Color.parseColor("#1F160B"),
                        fillBottomColor = Color.parseColor("#0C121D"),
                        strokeColor = Color.parseColor("#FFA726"),
                        glowColor = Color.parseColor(K2049HudPalette.ACCENT_AMBER),
                        bracketColor = Color.parseColor("#FFD54F"),
                        cutDp = 11f,
                        insetDp = 3f,
                        glowStrength = 0.8f,
                        showPlusCrosshair = true
                    )
                }

                val inner = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(14), dp(14), dp(12))
                    background = innerIdleBg
                }

                val topRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                }

                val artIv: ImageView
                if (classic) {
                    artIv = ImageView(this@MainActivity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = K2049ClassicPalette.roundedShape(this@MainActivity, "#1A2536", radiusDp = 12f)
                        clipToOutline = true
                        layoutParams = LinearLayout.LayoutParams(dp(74), dp(74)).apply {
                            rightMargin = dp(12)
                        }
                    }
                    topRow.addView(artIv)
                } else {
                    val artSocket = FrameLayout(this@MainActivity).apply {
                        setPadding(dp(3), dp(3), dp(3), dp(3))
                        background = K2049HudFrameDrawable(
                            density = density,
                            fillTopColor = Color.parseColor("#0E1A2A"),
                            fillBottomColor = Color.parseColor("#09111D"),
                            strokeColor = Color.parseColor("#246B8E"),
                            glowColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                            bracketColor = Color.parseColor(K2049HudPalette.ACCENT_CYAN),
                            cutDp = 5f,
                            insetDp = 1.5f,
                            glowStrength = 0.35f,
                            outerBrackets = true
                        )
                        layoutParams = LinearLayout.LayoutParams(dp(74), dp(74)).apply {
                            rightMargin = dp(12)
                        }
                    }
                    artIv = ImageView(this@MainActivity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = K2049ClassicPalette.roundedShape(this@MainActivity, "#162336", radiusDp = 8f)
                        clipToOutline = true
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                    artSocket.addView(artIv)
                    topRow.addView(artSocket)
                }

                val titleCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val epTitleTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.8f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    if (!classic) setPadding(0, 0, dp(8), 0)
                }
                val showTv = TextView(this@MainActivity).apply {
                    setTextColor(
                        Color.parseColor(
                            if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                        )
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(3)
                    }
                }
                titleCol.addView(epTitleTv)
                titleCol.addView(showTv)
                topRow.addView(titleCol)
                inner.addView(topRow)

                val descTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor(if (classic) K2049ClassicPalette.TEXT_SECONDARY else "#CBD5E1"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(dp(2).toFloat(), 1.05f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(9)
                    }
                }
                inner.addView(descTv)

                val statusProgressRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(9)
                        bottomMargin = dp(8)
                    }
                }
                val metaTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor("#94A3B8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                val progressBar = EpisodeInlineProgressView(this@MainActivity).apply {
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(dp(84), dp(8)).apply {
                        leftMargin = dp(9)
                    }
                }
                statusProgressRow.addView(metaTv)
                statusProgressRow.addView(progressBar)
                inner.addView(statusProgressRow)

                val actionsRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val offlineBtn = EpisodeOfflineBadgeView(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(30)
                    ).apply {
                        rightMargin = dp(6)
                    }
                }

                val markPlayedBtn = TextView(this@MainActivity).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setSingleLine(true)
                    setPadding(dp(9), dp(5), dp(9), dp(5))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        rightMargin = dp(6)
                    }
                }

                val seriesBtn = TextView(this@MainActivity).apply {
                    text = "☰ Odcinki"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.create(if (classic) "sans-serif" else "sans-serif-condensed", Typeface.BOLD)
                    setTextColor(Color.parseColor(K2049HudPalette.ACCENT_AMBER_BRIGHT))
                    gravity = Gravity.CENTER
                    setSingleLine(true)
                    setPadding(dp(9), dp(5), dp(9), dp(5))
                    background = K2049ClassicPalette.roundedShape(
                        this@MainActivity,
                        fillHex = "#241709",
                        strokeHex = K2049ClassicPalette.ACCENT_AMBER,
                        strokeWidthDp = 1f,
                        radiusDp = 12f
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }

                val spacer = View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                }

                val playBtn = K2049EpisodePlayButtonView(this@MainActivity, classicStyle = classic).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                }

                actionsRow.addView(offlineBtn)
                actionsRow.addView(markPlayedBtn)
                actionsRow.addView(seriesBtn)
                actionsRow.addView(spacer)
                actionsRow.addView(playBtn)
                inner.addView(actionsRow)

                outer.addView(inner)
                card = outer
                holder = EpisodeRowHolder(
                    innerCard = inner,
                    artIv = artIv,
                    showTv = showTv,
                    epTitleTv = epTitleTv,
                    descTv = descTv,
                    metaTv = metaTv,
                    progressBar = progressBar,
                    offlineBtn = offlineBtn,
                    markPlayedBtn = markPlayedBtn,
                    seriesBtn = seriesBtn,
                    playBtn = playBtn,
                    idleBg = innerIdleBg,
                    activeBg = innerActiveBg
                )
                outer.tag = holder
            }

            holder.boundPodcast = podcast
            holder.boundEpisode = ep
            holder.boundSavedOverride = savedProgress

            holder.showTv.text = if (showSeriesJumpBtn) "${podcast.name} ›" else podcast.name
            holder.epTitleTv.text = ep.title
            if (ep.description.isNotBlank()) {
                holder.descTv.text = ep.description
                holder.descTv.visibility = View.VISIBLE
            } else {
                holder.descTv.visibility = View.GONE
            }

            holder.seriesBtn.visibility = if (showSeriesJumpBtn) View.VISIBLE else View.GONE
            holder.seriesBtn.setOnClickListener {
                navigateToPodcastEpisodeList(podcast)
            }
            holder.showTv.setOnClickListener {
                if (openedPodcastChannel?.name?.equals(podcast.name, ignoreCase = true) != true) {
                    navigateToPodcastEpisodeList(podcast)
                }
            }

            holder.offlineBtn.setOnClickListener {
                handleEpisodeOfflineActionClick(podcast, ep)
            }
            holder.markPlayedBtn.setOnClickListener {
                toggleEpisodeCompletedManual(podcast, ep)
            }

            updateEpisodeHolderDynamicState(holder, podcast, ep, savedProgress)

            val artUrl = ep.artworkUrl.ifBlank { podcast.artworkUrl }
            bindArtworkFast(holder.artIv, artUrl, "EP_${podcast.name}") {
                CarArtGenerator.getPodcastLogoBytes(podcast)
            }

            val playClick = View.OnClickListener {
                val isCurrentEpNow = RadioCommander.isPodcastMode &&
                    RadioCommander.currentEpisode?.audioUrl == ep.audioUrl
                when {
                    isCurrentEpNow -> RadioCommander.togglePlayPause(this@MainActivity)
                    offlineEntry != null -> RadioCommander.playPodcastEpisode(
                        podcast,
                        offlineEntry.toEpisodeItem(),
                        autoResume = true,
                        speakConfirm = false
                    )
                    savedProgress != null -> RadioCommander.resumeSavedPodcast(savedProgress, speakConfirm = false)
                    else -> RadioCommander.playPodcastEpisode(podcast, ep, autoResume = true, speakConfirm = false)
                }
            }
            holder.playBtn.setOnClickListener(playClick)
            holder.innerCard.setOnClickListener(playClick)
            holder.innerCard.setOnLongClickListener {
                toggleEpisodeCompletedManual(podcast, ep)
                true
            }

            return card
        }

        private fun bindBannerRow(banner: UiRow.SectionBanner, convertView: View?): View {
            val classic = isClassicTheme
            val box = (convertView as? LinearLayout)?.takeIf { it.tag == "BANNER_ROW" }
                ?: LinearLayout(this@MainActivity).apply {
                    tag = "BANNER_ROW"
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = if (classic) {
                        K2049ClassicPalette.roundedShape(
                            this@MainActivity,
                            fillHex = "#0E1726",
                            strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                            strokeWidthDp = 1f,
                            radiusDp = 14f
                        )
                    } else {
                        K2049HudPalette.frame(
                            this@MainActivity,
                            fillTopHex = "#0D1A2B",
                            fillBottomHex = "#08111D",
                            strokeHex = "#1E4D6E",
                            glowHex = K2049HudPalette.ACCENT_CYAN,
                            bracketHex = K2049HudPalette.ACCENT_CYAN,
                            cutDp = 9f,
                            insetDp = 3f,
                            glowStrength = 0.5f
                        )
                    }
                }
            box.removeAllViews()

            if (banner.showBackToCategories) {
                val backBtn = TextView(this@MainActivity).apply {
                    text = "← Wróć"
                    setTextColor(
                        Color.parseColor(
                            if (classic) "#0B0F17" else K2049HudPalette.ACCENT_AMBER_BRIGHT
                        )
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    if (!classic) {
                        setShadowLayer(dpF(6f), 0f, 0f, Color.parseColor("#99FF9800"))
                    }
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    background = if (classic) {
                        K2049ClassicPalette.roundedShape(this@MainActivity, K2049ClassicPalette.ACCENT_AMBER, radiusDp = 12f)
                    } else {
                        K2049HudPalette.frame(
                            this@MainActivity,
                            fillTopHex = "#291807",
                            fillBottomHex = "#150D05",
                            strokeHex = "#FFA726",
                            glowHex = K2049HudPalette.ACCENT_AMBER,
                            bracketHex = "#FFD54F",
                            cutDp = 7f,
                            insetDp = 2f,
                            glowStrength = 0.7f
                        )
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        rightMargin = dp(10)
                    }
                    setOnClickListener {
                        closeOpenedPodcastChannelAndRestoreList()
                    }
                }
                box.addView(backBtn)
            }

            val col = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(this@MainActivity).apply {
                text = banner.title
                setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (banner.subtitle.isNotBlank()) {
                col.addView(TextView(this@MainActivity).apply {
                    text = banner.subtitle
                    setTextColor(
                        Color.parseColor(
                            if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                        )
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            box.addView(col)

            banner.podcastForFavToggle?.let { pod ->
                val isFav = FavoritesAndRecentsStore.isPodcastFavorite(this@MainActivity, pod.name)
                val favBtn = TextView(this@MainActivity).apply {
                    text = if (isFav) "★" else "☆"
                    setTextColor(
                        Color.parseColor(
                            if (classic) K2049ClassicPalette.ACCENT_AMBER else K2049HudPalette.ACCENT_AMBER_BRIGHT
                        )
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                    if (!classic) {
                        setShadowLayer(dpF(8f), 0f, 0f, Color.parseColor("#B0FF9800"))
                    }
                    setPadding(dp(10), dp(2), dp(6), dp(2))
                    setOnClickListener {
                        val nowFav = FavoritesAndRecentsStore.toggleFavoritePodcast(this@MainActivity, pod)
                        text = if (nowFav) "★" else "☆"
                        syncAllPlayerAndHudViews()
                    }
                }
                box.addView(favBtn)
            }

            return box
        }

        private fun bindStatusRow(status: UiRow.StatusInfo, convertView: View?): View {
            val classic = isClassicTheme
            val tv = (convertView as? TextView)?.takeIf { it.tag == "STATUS_ROW" }
                ?: TextView(this@MainActivity).apply {
                    tag = "STATUS_ROW"
                    setTextColor(
                        Color.parseColor(
                            if (classic) K2049ClassicPalette.TEXT_SECONDARY else K2049HudPalette.ACCENT_CYAN_SOFT
                        )
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    gravity = Gravity.CENTER
                    setPadding(dp(20), dp(36), dp(20), dp(36))
                }
            tv.text = status.message
            return tv
        }
    }

    private class SingleTileRefs(
        val root: LinearLayout,
        val artIv: ImageView,
        val titleTv: TextView,
        val subTv: TextView,
        val signalBarsView: View,
        val badgeTv: TextView,
        val idleBg: Drawable,
        val activeBg: Drawable
    )

    private class TwoTileHolder(
        val left: SingleTileRefs,
        val right: SingleTileRefs
    )

    private class EpisodeRowHolder(
        val innerCard: LinearLayout,
        val artIv: ImageView,
        val showTv: TextView,
        val epTitleTv: TextView,
        val descTv: TextView,
        val metaTv: TextView,
        val progressBar: EpisodeInlineProgressView,
        val offlineBtn: EpisodeOfflineBadgeView,
        val markPlayedBtn: TextView,
        val seriesBtn: TextView,
        val playBtn: K2049EpisodePlayButtonView,
        val idleBg: Drawable,
        val activeBg: Drawable,
        var boundPodcast: PodcastPreset? = null,
        var boundEpisode: EpisodeItem? = null,
        var boundSavedOverride: SavedProgress? = null
    )

    // =========================================================================
    // TRWAŁE BINDOWANIE OKŁADEK (0 MS Z DYSKU / RAM + AKTUALIZACJA NA ŻYWO)
    // =========================================================================

    private fun bindArtworkFast(
        imageView: ImageView,
        artUrl: String,
        fallbackKey: String,
        fallbackBytesProvider: () -> ByteArray
    ) {
        val cleanUrl = artUrl.trim()
        imageView.tag = cleanUrl

        if (cleanUrl.startsWith("http")) {
            val instantBmp = OnlineArtworkCache.getInstantBitmap(applicationContext, cleanUrl)
            if (instantBmp != null && !instantBmp.isRecycled) {
                imageView.setImageBitmap(instantBmp)
                return
            }
        }

        val fallbackBmp = getOrDecodeFallbackBitmap(fallbackKey, fallbackBytesProvider)
        if (fallbackBmp != null) {
            imageView.setImageBitmap(fallbackBmp)
        } else {
            imageView.setImageDrawable(ColorDrawable(Color.parseColor("#1E293B")))
        }

        if (cleanUrl.startsWith("http") && hasActiveInternetLocal()) {
            uiScope.launch(Dispatchers.IO) {
                OnlineArtworkCache.fetchAndCacheBytes(applicationContext, cleanUrl, 300)
                val loaded = OnlineArtworkCache.getInstantBitmap(applicationContext, cleanUrl)
                if (loaded != null && !loaded.isRecycled) {
                    withContext(Dispatchers.Main) {
                        if (imageView.tag == cleanUrl) {
                            imageView.setImageBitmap(loaded)
                        }
                    }
                }
            }
        }
    }

    private fun getOrDecodeFallbackBitmap(key: String, provider: () -> ByteArray): Bitmap? {
        fallbackBitmapMemCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        return runCatching {
            val bytes = provider()
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { bmp ->
                fallbackBitmapMemCache.put(key, bmp)
            }
        }.getOrNull()
    }

    private fun refreshVisibleArtworkForUrl(readyUrl: String) {
        if (readyUrl.isBlank()) return
        val bmp = OnlineArtworkCache.getInstantBitmap(applicationContext, readyUrl) ?: return
        if (bmp.isRecycled) return

        if (miniArtIv.tag == readyUrl) miniArtIv.setImageBitmap(bmp)
        if (fullArtIv.tag == readyUrl) fullArtIv.setImageBitmap(bmp)

        for (i in 0 until contentListView.childCount) {
            val child = contentListView.getChildAt(i) ?: continue
            updateMatchingImageViewsInTree(child, readyUrl, bmp)
        }
    }

    private fun updateMatchingImageViewsInTree(view: View, url: String, bmp: Bitmap) {
        if (view is ImageView && view.tag == url) {
            view.setImageBitmap(bmp)
            return
        }
        if (view is ViewGroup) {
            for (idx in 0 until view.childCount) {
                view.getChildAt(idx)?.let { updateMatchingImageViewsInTree(it, url, bmp) }
            }
        }
    }

    private fun playOnlineStationDirectly(entry: GridTileEntry.OnlineRadio) {
        uiScope.launch {
            val item = RadioCommander.prepareOnlineRadioStateForAuto(
                entry.name,
                entry.subtitle,
                entry.streamUrl,
                entry.artworkUrl
            )
            val exo = RadioCommander.ensurePlayer(applicationContext)
            exo.setMediaItem(item)
            exo.prepare()
            exo.play()
            RadioCommander.notifyUiState(applicationContext)
        }
    }

    // =========================================================================
    // SYNCHRONIZACJA ODTWARZACZA, EPG, OFFLINE, AUTO-PLAY I ASYSTENTKI JOI
    // =========================================================================

    private fun wireCoreAndJoiCallbacks() {
        RadioCommander.onStateChanged = {
            syncAllPlayerAndHudViews()
        }
        RadioCommander.onProgressTick = { _, _ ->
            updateTimelineOnly()
            refreshVisibleEpisodeCardsLive()
        }
        OnlineArtworkCache.onArtworkCached = { readyUrl ->
            refreshVisibleArtworkForUrl(readyUrl)
        }

        JoiAssistant.onStateChanged = {
            syncJoiHudState()
        }
        JoiAssistant.onTranscriptChanged = { txt ->
            joiStatusTv.text = txt
            captureUserPhraseFromTranscriptIfNeeded(txt)
            syncJoiLearningBar()
        }
        JoiAssistant.onVisualizerLevel = { level, speaking ->
            joiWaveView.pushLevel(level, speaking)
            topJoiLensBtn.setActivityLevel(level, JoiAssistant.isListening || speaking)
            fullJoiLensBtn.setActivityLevel(level, JoiAssistant.isListening || speaking)
        }
        JoiAssistant.onAutoCloseDrawerRequested = {
            // W Trybie Nauki zostawiamy szufladę otwartą, aby użytkownik mógł kliknąć ✓ Dobrze / ✕ Popraw Joi
            if (joiDrawerExpanded && !K2049ThemePrefs.isJoiLearningModeEnabled(this)) {
                setJoiDrawerExpanded(false)
            } else {
                syncJoiLearningBar()
            }
        }
    }

    private fun captureUserPhraseFromTranscriptIfNeeded(rawTxt: String) {
        val t = rawTxt.trim()
        when {
            t.startsWith("„") && t.endsWith("”") && t.length > 3 -> {
                val inner = t.substring(1, t.length - 1).trim()
                if (inner.length >= 2 && !JoiAssistant.isListening) {
                    lastCapturedUserVoicePhrase = inner
                    awaitingLearningFeedback = true
                }
            }
            t.startsWith("Ty: „") && t.endsWith("”") -> {
                val inner = t.removePrefix("Ty: „").removeSuffix("”").trim()
                if (inner.length >= 2) {
                    lastCapturedUserVoicePhrase = inner
                    awaitingLearningFeedback = true
                }
            }
        }
    }

    private fun registerUiBroadcasts() {
        val filter = IntentFilter().apply {
            addAction(RadioCommander.ACTION_UI_UPDATE)
            addAction("pl.majsterradio.VOICE_GUARD_CHANGED")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(uiBroadcastReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(uiBroadcastReceiver, filter)
        }
    }

    private fun syncFullPodcastQuickActions() {
        if (!RadioCommander.isPodcastMode) {
            fullPodcastQuickBar.visibility = View.GONE
            return
        }
        fullPodcastQuickBar.visibility = View.VISIBLE
        val ep = RadioCommander.currentEpisode
        val url = ep?.audioUrl.orEmpty()
        val downloaded = url.isNotBlank() && MajsterOfflineStore.isDownloaded(this, url)
        val downloading = url.isNotBlank() && MajsterOfflineStore.isDownloading(url)
        val pct = MajsterOfflineStore.getDownloadProgress(url) ?: 0

        when {
            downloading -> {
                fullOfflineToggleBtn.text = "⬇ POBIERANIE $pct%"
                fullOfflineToggleBtn.setTextColor(Color.parseColor("#FFB74D"))
            }
            downloaded -> {
                fullOfflineToggleBtn.text = "✓ W PAMIĘCI OFFLINE"
                fullOfflineToggleBtn.setTextColor(Color.parseColor("#4ADE80"))
            }
            else -> {
                fullOfflineToggleBtn.text = "⬇ POBIERZ OFFLINE"
                fullOfflineToggleBtn.setTextColor(Color.parseColor(K2049ClassicPalette.ACCENT_CYAN))
            }
        }
    }

    private fun syncAllPlayerAndHudViews() {
        val classic = isClassicTheme
        syncJoiHudState()

        val guardActive = VoiceGuardService.guardEnabled
        if (classic) {
            if (guardActive) {
                guardToggleBtn.text = "● TŁO"
                guardToggleBtn.setTextColor(Color.parseColor("#081018"))
                guardToggleBtn.background = K2049ClassicPalette.roundedShape(
                    this,
                    fillHex = K2049ClassicPalette.ACCENT_CYAN,
                    radiusDp = 20f
                )
            } else {
                guardToggleBtn.text = "○ TŁO"
                guardToggleBtn.setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_SECONDARY))
                guardToggleBtn.background = K2049ClassicPalette.roundedShape(
                    this,
                    fillHex = "#0E1623",
                    strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                    strokeWidthDp = 1f,
                    radiusDp = 20f
                )
            }
        } else {
            if (guardActive) {
                guardToggleBtn.text = "● TŁO"
                guardToggleBtn.setTextColor(Color.parseColor("#E0F7FA"))
                guardToggleBtn.setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#B500DCEB"))
                guardToggleBtn.background = K2049HudPalette.frame(
                    this,
                    fillTopHex = "#0E364A",
                    fillBottomHex = "#082130",
                    strokeHex = "#00F0FF",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = "#A5F3FC",
                    cutDp = 7f,
                    insetDp = 2.5f,
                    glowStrength = 0.9f
                )
            } else {
                guardToggleBtn.text = "TŁO"
                guardToggleBtn.setTextColor(Color.parseColor(K2049HudPalette.ACCENT_CYAN_SOFT))
                guardToggleBtn.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                guardToggleBtn.background = K2049HudPalette.frame(
                    this,
                    fillTopHex = "#0A1826",
                    fillBottomHex = "#07111C",
                    strokeHex = "#1E6082",
                    glowHex = K2049HudPalette.ACCENT_CYAN,
                    bracketHex = K2049HudPalette.ACCENT_CYAN,
                    cutDp = 7f,
                    insetDp = 2.5f,
                    glowStrength = 0.45f
                )
            }
        }

        val isPlaying = RadioCommander.isPlaying
        miniPlayPauseBtn.setPlayingState(isPlaying)
        miniSpectrumView?.setPlaybackActive(isPlaying && !fullPlayerVisible)
        fullPlayPauseBtn.setPlayingState(isPlaying)

        val isFav = RadioCommander.isCurrentItemFavorite(this)
        miniStarBtn.text = if (isFav) "★" else "☆"
        fullStarBtn.text = if (isFav) "★" else "☆"

        val podcastMode = RadioCommander.isPodcastMode
        miniEpisodesBtn.visibility = if (podcastMode) View.VISIBLE else View.GONE
        fullBackdropDrawable?.setPodcastMode(podcastMode)
        fullArtReticleDrawable?.setPodcastMode(podcastMode)
        fullPrevBtn.setPodcastMode(podcastMode)
        fullNextBtn.setPodcastMode(podcastMode)
        syncFullPodcastQuickActions()

        val artUrl = RadioCommander.currentArtworkUrl

        if (podcastMode) {
            val pod = RadioCommander.currentPodcastPreset
            val ep = RadioCommander.currentEpisode
            val podName = pod?.name ?: RadioCommander.currentStationTitle
            val epTitle = ep?.title ?: RadioCommander.statusDetail
            val isOfflineNow = isCurrentEpisodeOfflineLocal()
            val autoNextOn = K2049ThemePrefs.isAutoPlayNextEpisodeEnabled(this)

            miniTitleTv.text = epTitle
            val remMs = (RadioCommander.getDurationMs() - RadioCommander.getPositionMs()).coerceAtLeast(0L)
            miniSubTv.text = buildString {
                if (isOfflineNow) append("⬇ ")
                append(podName)
                if (remMs >= 60_000L) append(" • ${PodcastHistoryStore.formatRemainingTimePl(remMs)}")
            }

            fullHeaderTypeTv.text = if (isOfflineNow) "ODTWARZANIE OFFLINE • KLIKNIJ PO ODCINKI" else "PODCAST • KLIKNIJ PO SPIS ODCINKÓW"
            fullHeaderStationTv.text = "$podName ›"
            fullTitleTv.text = epTitle
            fullSubtitleTv.text = "$podName ›"

            fullSeekBar.isEnabled = true
            fullModeBadgeTv.text = buildString {
                append(if (isOfflineNow) "⬇ OFFLINE" else "ODCINEK")
                if (autoNextOn) append(" • AUTO-KOLEJNY")
            }

            val spd = String.format(Locale.US, "%.2fx", RadioCommander.playbackSpeed)
                .replace(".00x", ".0×")
                .replace("25x", "25×")
                .replace("50x", "5×")
                .replace("75x", "75×")
                .replace(".0x", ".0×")
            fullQualityOrSpeedBtn.text = spd

            fullDescHeaderTv.text = "OPIS ODCINKA"
            fullDescBodyTv.text = ep?.description?.takeIf { it.isNotBlank() }
                ?: "Brak dodatkowego opisu tekstowego w kanale RSS dla tego odcinka."

            val fallbackKey = "POD_PLAYER_$podName"
            bindArtworkFast(miniArtIv, artUrl, fallbackKey) {
                if (pod != null) CarArtGenerator.getPodcastLogoBytes(pod)
                else CarArtGenerator.getOnlineStationFallbackBytes(podName)
            }
            bindArtworkFast(fullArtIv, artUrl, fallbackKey) {
                if (pod != null) CarArtGenerator.getPodcastLogoBytes(pod)
                else CarArtGenerator.getOnlineStationFallbackBytes(podName)
            }
        } else {
            val stTitle = RadioCommander.currentStationTitle
            val stSub = RadioCommander.currentStationSubtitle

            miniTitleTv.text = stTitle
            miniSubTv.text = RadioCommander.liveRdsTrack.ifBlank { stSub }

            fullHeaderTypeTv.text = "STACJA RADIOWA NA ŻYWO"
            fullHeaderStationTv.text = stTitle
            fullTitleTv.text = stTitle
            fullSubtitleTv.text = stSub

            fullSeekBar.isEnabled = false
            fullSeekBar.progress = if (classic) 1000 else 0
            fullModeBadgeTv.text = "● NA ŻYWO"

            val qCount = RadioCommander.getAvailableQualitiesForCurrentRadio().size
            val qLabel = RadioCommander.getActiveStreamQualityLabel()
            fullQualityOrSpeedBtn.text = if (qCount > 1) "$qLabel ▾" else qLabel

            fullDescHeaderTv.text = if (classic) {
                "RAMÓWKA STACJI (EPG) // NA ANTENIE"
            } else {
                "[ RAMÓWKA STACJI (EPG) // NA ANTENIE ]"
            }
            fullDescBodyTv.text = RadioCommander.getCurrentRadioEpgCard()

            val presetMatch = Catalog.radios.firstOrNull { it.name.equals(stTitle, ignoreCase = true) }
            val fallbackKey = "RAD_PLAYER_$stTitle"
            bindArtworkFast(miniArtIv, artUrl, fallbackKey) {
                if (presetMatch != null) CarArtGenerator.getRadioLogoBytes(presetMatch)
                else CarArtGenerator.getOnlineStationFallbackBytes(stTitle)
            }
            bindArtworkFast(fullArtIv, artUrl, fallbackKey) {
                if (presetMatch != null) CarArtGenerator.getRadioLogoBytes(presetMatch)
                else CarArtGenerator.getOnlineStationFallbackBytes(stTitle)
            }
        }

        val activeSig = "${RadioCommander.isPodcastMode}|${RadioCommander.isPlaying}|${RadioCommander.currentStationTitle}|${RadioCommander.currentEpisode?.audioUrl.orEmpty()}"
        if (activeSig != lastSyncedActiveSignature) {
            lastSyncedActiveSignature = activeSig
            if (rowsAdapter.count > 0) {
                rowsAdapter.notifyDataSetChanged()
            }
        }

        updateSleepButtonLabel()
        updateTimelineOnly()
    }

    private fun updateTimelineOnly() {
        if (RadioCommander.isPodcastMode) {
            val pos = RadioCommander.getPositionMs()
            val dur = RadioCommander.getDurationMs()
            fullElapsedTv.text = formatClockMs(pos)
            fullDurationTv.text = if (dur > 0L) formatClockMs(dur) else "--:--"

            val pct = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
            if (!userDraggingSeekBar) {
                fullSeekBar.progress = pct
            }
            val fillWeight = (pct / 10f).coerceIn(0f, 100f)
            (miniProgressFill.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.weight = fillWeight
                miniProgressFill.layoutParams = lp
            }
            (miniProgressRest.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.weight = (100f - fillWeight).coerceAtLeast(0f)
                miniProgressRest.layoutParams = lp
            }

            val podName = RadioCommander.currentPodcastPreset?.name ?: RadioCommander.currentStationTitle
            val remMs = (dur - pos).coerceAtLeast(0L)
            val offPrefix = if (isCurrentEpisodeOfflineLocal()) "⬇ " else ""
            miniSubTv.text = if (dur > 0L && remMs >= 60_000L) {
                "$offPrefix$podName • ${PodcastHistoryStore.formatRemainingTimePl(remMs)}"
            } else {
                "$offPrefix$podName"
            }
        } else {
            val posSec = (RadioCommander.getPositionMs() / 1000L).coerceAtLeast(0L)
            fullElapsedTv.text = String.format(Locale.US, "%d:%02d", posSec / 60L, posSec % 60L)
            fullDurationTv.text = if (isClassicTheme) "LIVE" else ""
            (miniProgressFill.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.weight = if (RadioCommander.isPlaying) 100f else 0f
                miniProgressFill.layoutParams = lp
            }
            (miniProgressRest.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.weight = if (RadioCommander.isPlaying) 0f else 100f
                miniProgressRest.layoutParams = lp
            }
        }
    }

    private fun syncJoiHudState() {
        val active = JoiAssistant.isListening || JoiAssistant.isSpeaking
        topJoiLensBtn.setActiveState(active)
        fullJoiLensBtn.setActiveState(active)
        joiMuteVoiceBtn.text = if (RadioCommander.ttsMuted) "GŁOS WYŁ." else "GŁOS WŁ."
        joiMuteVoiceBtn.setTextColor(
            if (RadioCommander.ttsMuted) Color.parseColor(K2049HudPalette.ACCENT_AMBER_BRIGHT)
            else Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY)
        )
        if (JoiAssistant.lastTranscript.isNotBlank()) {
            joiStatusTv.text = JoiAssistant.lastTranscript
        } else if (VoiceGuardService.guardEnabled) {
            joiStatusTv.text = RadioCommander.guardStatusText
        }
        syncJoiLearningBar()
    }

    // =========================================================================
    // DIALOGI: JAKOŚĆ STRUMIENIA, PRĘDKOŚĆ PODCASTU, WYŁĄCZNIK SNU, JOI, TŁO
    // =========================================================================

    private fun handleQualityOrSpeedClick() {
        if (RadioCommander.isPodcastMode) {
            val speeds = floatArrayOf(0.8f, 1.0f, 1.15f, 1.25f, 1.5f, 1.75f, 2.0f)
            val labels: Array<CharSequence> = Array(speeds.size) { idx ->
                val s = speeds.get(idx)
                val mark = if (abs(RadioCommander.playbackSpeed - s) < 0.04f) "✓ " else "   "
                "${mark}${s}×"
            }
            AlertDialog.Builder(this)
                .setTitle("Prędkość odtwarzania podcastu")
                .setItems(labels) { dialog: DialogInterface, which: Int ->
                    RadioCommander.setPlaybackSpeed(speeds.get(which))
                    syncAllPlayerAndHudViews()
                    dialog.dismiss()
                }
                .show()
        } else {
            val variants = RadioCommander.getAvailableQualitiesForCurrentRadio()
            if (variants.size <= 1) {
                val badge = RadioCommander.cycleStreamQuality()
                Toast.makeText(this, "Strumień: $badge (sprawdzam alternatywne jakości...)", Toast.LENGTH_SHORT).show()
                return
            }
            val activeLabel = RadioCommander.getActiveStreamQualityLabel()
            val labels: Array<CharSequence> = Array(variants.size) { idx ->
                val v = variants.get(idx)
                val mark = if (v.label == activeLabel) "✓ " else "   "
                "${mark}${v.label}"
            }
            AlertDialog.Builder(this)
                .setTitle("Wybierz jakość strumienia (${RadioCommander.currentStationTitle})")
                .setItems(labels) { dialog: DialogInterface, which: Int ->
                    val chosen = RadioCommander.selectStreamQuality(which)
                    Toast.makeText(this, "Jakość: $chosen", Toast.LENGTH_SHORT).show()
                    syncAllPlayerAndHudViews()
                    dialog.dismiss()
                }
                .show()
        }
    }

    private fun showSleepTimerDialog() {
        val minutesOptions = intArrayOf(0, 15, 30, 45, 60, 90)
        val labels: Array<CharSequence> = arrayOf(
            "Wyłącz wyłącznik snu",
            "Za 15 minut",
            "Za 30 minut",
            "Za 45 minut",
            "Za 60 minut",
            "Za 90 minut"
        )
        AlertDialog.Builder(this)
            .setTitle("Wyłącznik snu")
            .setItems(labels) { dialog: DialogInterface, which: Int ->
                val mins = minutesOptions.get(which)
                sleepTimerJob?.cancel()
                if (mins <= 0) {
                    sleepTimerEndRealtimeMs = 0L
                    updateSleepButtonLabel()
                } else {
                    sleepTimerEndRealtimeMs = System.currentTimeMillis() + mins * 60_000L
                    updateSleepButtonLabel()
                    sleepTimerJob = uiScope.launch {
                        while (System.currentTimeMillis() < sleepTimerEndRealtimeMs) {
                            updateSleepButtonLabel()
                            delay(15_000L)
                        }
                        sleepTimerEndRealtimeMs = 0L
                        RadioCommander.pause(this@MainActivity)
                        updateSleepButtonLabel()
                    }
                }
                dialog.dismiss()
            }
            .show()
    }

    private fun updateSleepButtonLabel() {
        val remMs = sleepTimerEndRealtimeMs - System.currentTimeMillis()
        val mins = if (remMs > 30_000L) (remMs / 60_000L).coerceAtLeast(1L) else 0L
        fullSleepBtn.setRemainingMinutes(mins)
    }

    private fun handleJoiLensClick() {
        if (!joiDrawerExpanded) {
            setJoiDrawerExpanded(true)
            startJoiListeningWithPermissionCheck()
            return
        }
        if (JoiAssistant.isListening || JoiAssistant.isSpeaking) {
            JoiAssistant.cancelActiveSession(this)
            setJoiDrawerExpanded(false)
        } else {
            startJoiListeningWithPermissionCheck()
        }
    }

    private fun setJoiDrawerExpanded(expanded: Boolean) {
        joiDrawerExpanded = expanded
        joiDrawerContainer.visibility = if (expanded) View.VISIBLE else View.GONE
        if (expanded) syncJoiLearningBar() else hideKeyboard(joiCommandInput)
        syncSystemBackCallbackState()
    }

    private fun setFullPlayerVisible(visible: Boolean) {
        fullPlayerVisible = visible
        fullPlayerOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        miniSpectrumView?.setPlaybackActive(RadioCommander.isPlaying && !visible)
        if (visible) syncAllPlayerAndHudViews()
        syncSystemBackCallbackState()
    }

    private fun setSettingsModalVisible(visible: Boolean) {
        settingsModalVisible = visible
        if (visible) {
            settingsModalView.rebuildModalContent(currentUiTheme)
            settingsModalView.visibility = View.VISIBLE
        } else {
            settingsModalView.visibility = View.GONE
            syncJoiLearningBar()
            syncAllPlayerAndHudViews()
        }
        syncSystemBackCallbackState()
    }

    private fun submitTypedJoiCommand() {
        val raw = joiCommandInput.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) return
        joiCommandInput.setText("")
        hideKeyboard(joiCommandInput)
        lastCapturedUserVoicePhrase = raw
        awaitingLearningFeedback = true
        JoiAssistant.handleTextCommand(this, raw)
    }

    private fun startJoiListeningWithPermissionCheck() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_PERM_JOI)
            return
        }
        val closeAfter = !K2049ThemePrefs.isJoiLearningModeEnabled(this)
        JoiAssistant.startManualListen(this, closeAfter)
    }

    private fun toggleBackgroundVoiceGuard() {
        if (VoiceGuardService.guardEnabled) {
            stopService(Intent(this, VoiceGuardService::class.java))
            VoiceGuardService.guardEnabled = false
            syncAllPlayerAndHudViews()
            return
        }

        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_AUDIO_PERM_GUARD)
            return
        }
        startGuardForegroundServiceCompat()
    }

    private fun startGuardForegroundServiceCompat() {
        val intent = Intent(this, VoiceGuardService::class.java)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
        }
        mainHandler.postDelayed({ syncAllPlayerAndHudViews() }, 250L)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val audioGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!audioGranted) {
            Toast.makeText(this, "Wymagane uprawnienie mikrofonu dla asystentki Joi.", Toast.LENGTH_SHORT).show()
            return
        }
        if (requestCode == REQ_AUDIO_PERM_JOI) {
            JoiAssistant.startVolumeHoldListen(this)
        } else if (requestCode == REQ_AUDIO_PERM_GUARD) {
            startGuardForegroundServiceCompat()
        }
    }

    private fun dp(value: Int): Int = K2049ClassicPalette.dp(this, value)
    private fun dpF(value: Float): Float = K2049ClassicPalette.dpF(this, value)

    private fun formatClockMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun hideKeyboard(view: View) {
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    // =========================================================================
    // KOMPONENTY WIZUALNE KART ODCINKÓW (PASEK POSTĘPU + PRZYCISK OFFLINE)
    // =========================================================================

    private class EpisodeInlineProgressView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val trackRect = RectF()
        private val fillRect = RectF()
        private var fraction: Float = 0f

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#334155")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#F8FAFC")
        }

        fun setProgressFraction(fraction: Float, accentColor: Int) {
            val clamped = fraction.coerceIn(0f, 1f)
            if (abs(this.fraction - clamped) > 0.004f || fillPaint.color != accentColor) {
                this.fraction = clamped
                fillPaint.color = accentColor
                postInvalidateOnAnimation()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 4f || h <= 2f) return

            val barH = (3.4f * density).coerceAtMost(h)
            val top = (h - barH) * 0.5f
            val r = barH * 0.5f
            trackRect.set(0f, top, w, top + barH)
            canvas.drawRoundRect(trackRect, r, r, trackPaint)

            if (fraction > 0.005f) {
                val fillW = (w * fraction).coerceIn(barH, w)
                fillRect.set(0f, top, fillW, top + barH)
                canvas.drawRoundRect(fillRect, r, r, fillPaint)
            }
        }
    }

    private class EpisodeOfflineBadgeView(context: Context) : LinearLayout(context) {
        private val labelTv: TextView
        private var lastSignature: String = ""

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            val padH = K2049ClassicPalette.dp(context, 10)
            val padV = K2049ClassicPalette.dp(context, 5)
            setPadding(padH, padV, padH, padV)

            labelTv = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                setSingleLine(true)
            }
            addView(labelTv)
        }

        fun bindState(downloaded: Boolean, downloading: Boolean, progressPct: Int, classic: Boolean) {
            val sig = "$downloaded|$downloading|$progressPct|$classic"
            if (sig == lastSignature) return
            lastSignature = sig

            when {
                downloading -> {
                    labelTv.text = "⬇ ${progressPct.coerceIn(0, 99)}%"
                    labelTv.setTextColor(Color.parseColor("#FFB74D"))
                    background = K2049ClassicPalette.roundedShape(
                        context,
                        fillHex = "#261808",
                        strokeHex = "#FFA726",
                        strokeWidthDp = 1f,
                        radiusDp = 12f
                    )
                }
                downloaded -> {
                    labelTv.text = "✓ Offline"
                    labelTv.setTextColor(Color.parseColor("#38BDF8"))
                    background = K2049ClassicPalette.roundedShape(
                        context,
                        fillHex = "#0B2436",
                        strokeHex = "#00DCEB",
                        strokeWidthDp = 1f,
                        radiusDp = 12f
                    )
                }
                else -> {
                    labelTv.text = "+ Offline"
                    labelTv.setTextColor(Color.parseColor("#CBD5E1"))
                    background = K2049ClassicPalette.roundedShape(
                        context,
                        fillHex = if (classic) "#0D1522" else "#0A1523",
                        strokeHex = K2049ClassicPalette.BORDER_SUBTLE,
                        strokeWidthDp = 1f,
                        radiusDp = 12f
                    )
                }
            }
        }
    }

    private class HudGlowingSeekThumbDrawable(density: Float) : Drawable() {
        private val sizePx = (18f * density).toInt().coerceAtLeast(12)
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#4400DCEB")
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#7DD3FC")
        }

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = min(b.width(), b.height()) * 0.5f
            canvas.drawCircle(cx, cy, r, haloPaint)
            canvas.drawCircle(cx, cy, r * 0.58f, corePaint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
