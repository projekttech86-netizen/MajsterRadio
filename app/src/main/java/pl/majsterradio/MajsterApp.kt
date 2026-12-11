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
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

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

        data class StatusInfo(
            val message: String
        ) : UiRow()
    }

    companion object {
        private const val REQ_AUDIO_PERM_JOI = 2049
        private const val REQ_AUDIO_PERM_GUARD = 2050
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

    private var joiDrawerExpanded: Boolean = false
    private var fullPlayerVisible: Boolean = false
    private var settingsModalVisible: Boolean = false
    private var userDraggingSeekBar: Boolean = false
    private var lastSyncedActiveSignature: String = ""

    // Widoki głównego ekranu K-2049
    private lateinit var guardToggleBtn: TextView
    private lateinit var topJoiLensBtn: K2049JoiLensButtonView
    private lateinit var settingsGearBtn: K2049GearButtonView

    private lateinit var joiDrawerContainer: LinearLayout
    private lateinit var joiWaveView: K2049VoightKampffWaveView
    private lateinit var joiStatusTv: TextView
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
    private var miniSpectrumView: HudMiniSpectrumView? = null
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
    private var fullBackdropDrawable: HudFullPlayerBackdropDrawable? = null
    private var fullArtReticleDrawable: HudArtReticleDrawable? = null
    private lateinit var fullHeaderTypeTv: TextView
    private lateinit var fullHeaderStationTv: TextView
    private lateinit var fullJoiLensBtn: K2049JoiLensButtonView
    private lateinit var fullStarBtn: TextView
    private lateinit var fullArtIv: ImageView
    private lateinit var fullTitleTv: TextView
    private lateinit var fullSubtitleTv: TextView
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

    // Modal ustawień (Motyw CRT HUD / Klasyczny)
    private lateinit var settingsModalView: K2049SettingsModalView

    private val fallbackBitmapMemCache = object : LruCache<String, Bitmap>(96) {}
    private val localEpisodesRamCache = ConcurrentHashMap<String, List<EpisodeItem>>()
    private var backInvokedCallbackObj: Any? = null
    private var backCallbackRegistered: Boolean = false

    private val uiBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncAllPlayerAndHudViews()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        currentUiTheme = K2049ThemePrefs.getTheme(this)
        applySystemBarColors()

        RadioCommander.init(applicationContext)
        JoiAssistant.init(applicationContext)

        setContentView(buildRootLayout())
        setupSystemBackNavigation()
        wireCoreAndJoiCallbacks()
        registerUiBroadcasts()

        rebuildCategoryChips()
        updateBottomTabStyles()
        syncAllPlayerAndHudViews()
        loadCurrentTabContent(resetScroll = true)
    }

    override fun onResume() {
        super.onResume()
        syncAllPlayerAndHudViews()
        syncSystemBackCallbackState()
    }

    override fun onDestroy() {
        unregisterSystemBackNavigation()
        runCatching { unregisterReceiver(uiBroadcastReceiver) }
        if (OnlineArtworkCache.onArtworkCached != null) {
            OnlineArtworkCache.onArtworkCached = null
        }
        uiScope.cancel()
        super.onDestroy()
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
            rowsAdapter.submitRows(savedRows, resetScroll = false)
            contentListView.post {
                if (savedScrollIndex in 0 until rowsAdapter.count) {
                    contentListView.setSelection(savedScrollIndex)
                }
            }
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
            openedPodcastChannel = null
            syncSystemBackCallbackState()
            loadCurrentTabContent(resetScroll = true)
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
                HudMainBackdropDrawable(density)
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

        // 1. Górny pasek nagłówka K-2049 // AUDIO + Soczewka Joi + TŁO + Koło zębate Ustawień
        mainColumn.addView(buildTopHudHeader())

        // 2. Rozwijana szufladka asystentki Joi z oscyloskopem Voight-Kampff
        joiDrawerContainer = buildJoiDrawerPanel()
        mainColumn.addView(joiDrawerContainer)

        // 3. Pasek poziomych pigułek kategorii (Radio / Podcasty)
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

        // 4. Pasek wyszukiwania (widoczny na zakładce SZUKAJ)
        searchBarContainer = buildSearchBarPanel()
        mainColumn.addView(searchBarContainer)

        // 5. Sztywno przycięty viewport listy (zapobiega nachodzeniu kafelków na górę i mini-player!)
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

        // 6. Dolny Mini-Player
        miniPlayerCard = buildMiniPlayerBar()
        mainColumn.addView(miniPlayerCard)

        // 7. Linia horyzontu (w CRT HUD) + Dolny pasek 3 zakładek (RADIO | PODCASTY | SZUKAJ)
        if (!classic) {
            mainColumn.addView(
                HudBottomHorizonView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(9)).apply {
                        leftMargin = dp(8)
                        rightMargin = dp(8)
                    }
                }
            )
        }
        mainColumn.addView(buildBottomTabsBar())

        rootFrame.addView(mainColumn)

        // 8. Pełnoekranowy odtwarzacz (EPG + Jakość Strumienia / Podcast Player)
        fullPlayerOverlay = buildFullPlayerOverlay()
        fullPlayerOverlay.visibility = View.GONE
        rootFrame.addView(fullPlayerOverlay)

        // 9. Warstwa Ustawień (wybór motywu CRT HUD / Klasyczny)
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
            HudTopHeaderHost(this).apply {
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
            text = "JOI GOTOWA • Powiedz lub wpisz rozkaz"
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
                background = HudAccentFrameDrawable(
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
            val spec = HudMiniSpectrumView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16)).apply {
                    topMargin = dp(4)
                }
            }
            miniSpectrumView = spec
            textCol.addView(spec)
        }
        row.addView(textCol)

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
                    (activeTab == MainTab.PODCASTS && selectedPodcastChipId == "fav")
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
                val bd = HudFullPlayerBackdropDrawable(density)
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

        // Górny pasek pełnego odtwarzacza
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

        // Duża okładka (z celownikiem HUD w trybie CRT HUD)
        val artSize = (resources.displayMetrics.widthPixels * 0.72f).toInt().coerceIn(dp(220), dp(306))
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
                    bottomMargin = dp(22)
                }
            }
            col.addView(fullArtIv)
        } else {
            val reticle = HudArtReticleDrawable(density)
            fullArtReticleDrawable = reticle
            val framePad = dp(11)
            val artReticleBox = FrameLayout(this).apply {
                setPadding(framePad, framePad, framePad, framePad)
                background = reticle
                layoutParams = LinearLayout.LayoutParams(artSize + framePad * 2, artSize + framePad * 2).apply {
                    bottomMargin = dp(18)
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

        // Tytuł i podtytuł
        fullTitleTv = TextView(this).apply {
            text = "Terminal K-2049"
            setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5)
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
                bottomMargin = dp(if (classic) 16 else 10)
            }
        }
        col.addView(fullTitleTv)
        col.addView(fullSubtitleTv)

        if (!classic) {
            col.addView(
                HudTimelinePulseDecorView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)).apply {
                        bottomMargin = dp(2)
                    }
                }
            )
        }

        // Oś czasu SeekBar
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            if (!classic) {
                setShadowLayer(dpF(7f), 0f, 0f, Color.parseColor("#99FF9800"))
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f)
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

        // Wiersz kontrolek odtwarzacza (Jakość/Prędkość | Prev | Master Play | Next | Sen)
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

        // Dolna karta EPG / Opis Odcinka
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
                HudDualCornerEpgDrawable(density)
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
    // PRZEŁĄCZANIE ZAKŁADEK I KATEGORII (ODŚWIEŻANIE 0 MS BEZ SCROLLOWANIA)
    // =========================================================================

    private fun switchMainTab(newTab: MainTab) {
        if (activeTab == newTab && openedPodcastChannel == null) {
            loadCurrentTabContent(resetScroll = true)
            return
        }
        activeTab = newTab
        if (newTab != MainTab.PODCASTS) {
            openedPodcastChannel = null
        }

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
        loadCurrentTabContent(resetScroll = true)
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
                btn.background = HudAccentFrameDrawable(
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
            specs.add(ChipSpec("fav", if (classic) "★ Ulubione" else "★ ULUBIONE"))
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
                        background = HudAccentFrameDrawable(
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
                    if (activeTab == MainTab.RADIO) {
                        selectedRadioChipId = spec.id
                    } else {
                        selectedPodcastChipId = spec.id
                        openedPodcastChannel = null
                    }
                    rebuildCategoryChips()
                    syncSystemBackCallbackState()
                    loadCurrentTabContent(resetScroll = true)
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

        if (chipId == "recent") {
            val savedList = PodcastHistoryStore.getAll(this)
            if (savedList.isEmpty()) {
                rowsAdapter.submitRows(
                    listOf(UiRow.StatusInfo("Brak rozpoczętych odcinków. Wybierz kategorię powyżej, aby posłuchać podcastu.")),
                    resetScroll = resetScroll
                )
            } else {
                OnlineArtworkCache.prefetchUrlsInBackground(applicationContext, savedList.map { it.artworkUrl })
                val rows = savedList.map { UiRow.SavedEpisodeCard(it) }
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
        OnlineCatalogRepository.registerPodcast(preset)
        if (activeTab != MainTab.PODCASTS && activeTab != MainTab.SEARCH) {
            activeTab = MainTab.PODCASTS
            updateBottomTabStyles()
        }
        openedPodcastChannel = preset
        syncSystemBackCallbackState()
        loadPodcastChannelEpisodes(preset, resetScroll = true)
    }

    private fun getInstantCachedEpisodesLocal(preset: PodcastPreset): List<EpisodeItem> {
        val key = normalizePl(preset.name)
        if (key.isBlank()) return emptyList()
        localEpisodesRamCache.get(key)?.takeIf { it.isNotEmpty() }?.let { return it }

        return try {
            val raw = getSharedPreferences("k2049_rss_episodes_cache_v2", Context.MODE_PRIVATE).getString("eps_$key", null)
                ?: getSharedPreferences("majster_ep_ui_cache_v1", Context.MODE_PRIVATE).getString("eps_$key", null)
                ?: return emptyList()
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
            list.take(50).forEach { ep: EpisodeItem ->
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
        val banner = UiRow.SectionBanner(
            title = preset.name,
            subtitle = preset.subtitle,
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
            OnlineArtworkCache.prefetchUrlsInBackground(
                applicationContext,
                listOf(preset.artworkUrl) + cachedEps.take(35).map { it.artworkUrl }
            )
        } else {
            rowsAdapter.submitRows(
                listOf(banner, UiRow.StatusInfo("Pobieranie listy odcinków ${preset.name}...")),
                resetScroll = true
            )
        }

        contentLoadJob = uiScope.launch {
            val freshEps = withContext(Dispatchers.IO) {
                RadioCommander.fetchPodcastEpisodesList(preset, maxCount = 60)
            }
            if (openedPodcastChannel?.name != preset.name) return@launch

            if (freshEps.isNotEmpty()) {
                saveInstantCachedEpisodesLocal(preset, freshEps)
                OnlineArtworkCache.prefetchUrlsInBackground(
                    applicationContext,
                    listOf(preset.artworkUrl) + freshEps.take(40).map { it.artworkUrl }
                )
                if (cachedEps.isEmpty() || freshEps.first().audioUrl != cachedEps.first().audioUrl || freshEps.size != cachedEps.size) {
                    val updatedRows = ArrayList<UiRow>(freshEps.size + 1)
                    updatedRows.add(
                        UiRow.SectionBanner(
                            title = preset.name,
                            subtitle = "${freshEps.size} odcinków • ${preset.subtitle}",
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
                    listOf(banner, UiRow.StatusInfo("Nie udało się pobrać kanału RSS (${preset.name}). Sprawdź połączenie z siecią.")),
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
                outRows.add(UiRow.SectionBanner("Polskie Podcasty (${podEntries.size})", "Kliknij kafelek, aby zobaczyć odcinki"))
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
    // ADAPTER Z VIEWHOLDEREM (0 MS ODŚWIEŻANIA W OBU MOTYWACH)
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

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): UiRow = rows.get(position)
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 4

        override fun getItemViewType(position: Int): Int = when (rows.get(position)) {
            is UiRow.TwoColumnTiles -> 0
            is UiRow.EpisodeCard, is UiRow.SavedEpisodeCard -> 1
            is UiRow.SectionBanner -> 2
            is UiRow.StatusInfo -> 3
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            return when (val item = rows.get(position)) {
                is UiRow.TwoColumnTiles -> bindTwoColumnRow(item, convertView)
                is UiRow.EpisodeCard -> bindEpisodeRow(item.podcast, item.episode, savedProgress = null, convertView = convertView)
                is UiRow.SavedEpisodeCard -> {
                    val s = item.saved
                    val pod = OnlineCatalogRepository.findPodcastByName(this@MainActivity, s.podcastName)
                        ?: OnlineCatalogRepository.buildDynamicPodcastPreset(s.podcastName, "Wznów odcinek", "", s.artworkUrl)
                    val ep = EpisodeItem(
                        title = s.episodeTitle,
                        audioUrl = s.audioUrl,
                        pubDate = "Ostatnio słuchane",
                        durationLabel = if (s.durationMs > 0L) "${s.durationMs / 60_000L} min" else "",
                        description = "Zapisana pozycja: od ${(s.positionMs / 60_000L).coerceAtLeast(1L)} minuty.",
                        durationMs = s.durationMs,
                        artworkUrl = s.artworkUrl
                    )
                    bindEpisodeRow(pod, ep, savedProgress = s, convertView = convertView)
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
                HudAccentFrameDrawable(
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
                HudAccentFrameDrawable(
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
            val signalBarsView = HudMiniSignalBarsView(this@MainActivity).apply {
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
                    refs.titleTv.text = p.name
                    refs.subTv.text = p.subtitle
                    refs.subTv.setTextColor(
                        Color.parseColor(
                            if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                        )
                    )
                    refs.signalBarsView.visibility = View.VISIBLE
                    refs.badgeTv.text = "● AUDIO"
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
                    HudAccentFrameDrawable(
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
                    HudAccentFrameDrawable(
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
                        background = HudAccentFrameDrawable(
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
                val showTv = TextView(this@MainActivity).apply {
                    setTextColor(
                        Color.parseColor(
                            if (classic) K2049ClassicPalette.ACCENT_CYAN else K2049HudPalette.ACCENT_CYAN_SOFT
                        )
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    if (!classic) setPadding(0, 0, dp(10), 0)
                }
                val epTitleTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor(K2049ClassicPalette.TEXT_PRIMARY))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(2)
                    }
                }
                titleCol.addView(showTv)
                titleCol.addView(epTitleTv)
                topRow.addView(titleCol)
                inner.addView(topRow)

                val descTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor(if (classic) K2049ClassicPalette.TEXT_SECONDARY else "#CBD5E1"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(dp(2).toFloat(), 1.06f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(10)
                        bottomMargin = dp(10)
                    }
                }
                inner.addView(descTv)

                val bottomRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val metaTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor(if (classic) "#CBD5E1" else "#94A3B8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val playBtn = K2049EpisodePlayButtonView(this@MainActivity, classicStyle = classic).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                }
                bottomRow.addView(metaTv)
                bottomRow.addView(playBtn)
                inner.addView(bottomRow)

                outer.addView(inner)
                card = outer
                holder = EpisodeRowHolder(inner, artIv, showTv, epTitleTv, descTv, metaTv, playBtn, innerIdleBg, innerActiveBg)
                card.tag = holder
            }

            val isCurrentEp = RadioCommander.isPodcastMode &&
                RadioCommander.currentEpisode?.audioUrl == ep.audioUrl
            holder.innerCard.background = if (isCurrentEp) holder.activeBg else holder.idleBg
            holder.playBtn.setPlayingEpisodeState(isCurrentEp && RadioCommander.isPlaying, isCurrentEp)

            holder.showTv.text = podcast.name
            holder.epTitleTv.text = ep.title
            holder.descTv.text = ep.description.ifBlank { "Odcinek kanału ${podcast.name}." }
            holder.descTv.visibility = View.VISIBLE

            val saved = savedProgress ?: PodcastHistoryStore.getForUrl(this@MainActivity, ep.audioUrl)
            holder.metaTv.text = buildString {
                if (saved != null && saved.positionMs > 10_000L) {
                    append("↺ od ${saved.positionMs / 60_000L} min • ")
                }
                if (ep.pubDate.isNotBlank()) append(ep.pubDate.take(16))
                if (ep.durationLabel.isNotBlank()) {
                    if (isNotEmpty()) append(" • ")
                    append(ep.durationLabel)
                }
            }.ifBlank { "Podcast • Polska" }

            val artUrl = ep.artworkUrl.ifBlank { podcast.artworkUrl }
            bindArtworkFast(holder.artIv, artUrl, "EP_${podcast.name}") {
                CarArtGenerator.getPodcastLogoBytes(podcast)
            }

            val playClick = View.OnClickListener {
                if (isCurrentEp) {
                    RadioCommander.togglePlayPause(this@MainActivity)
                } else if (savedProgress != null) {
                    RadioCommander.resumeSavedPodcast(savedProgress, speakConfirm = false)
                } else {
                    RadioCommander.playPodcastEpisode(podcast, ep, autoResume = true, speakConfirm = false)
                }
            }
            holder.playBtn.setOnClickListener(playClick)
            holder.innerCard.setOnClickListener(playClick)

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
                    text = "← Kategorie"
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
                        openedPodcastChannel = null
                        syncSystemBackCallbackState()
                        loadCurrentTabContent(resetScroll = true)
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
        val playBtn: K2049EpisodePlayButtonView,
        val idleBg: Drawable,
        val activeBg: Drawable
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

        if (cleanUrl.startsWith("http")) {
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
    // SYNCHRONIZACJA ODTWARZACZA, EPG, JAKOŚCI STRUMIENIA I ASYSTENTKI JOI
    // =========================================================================

    private fun wireCoreAndJoiCallbacks() {
        RadioCommander.onStateChanged = {
            syncAllPlayerAndHudViews()
        }
        RadioCommander.onProgressTick = { _, _ ->
            updateTimelineOnly()
        }
        OnlineArtworkCache.onArtworkCached = { readyUrl ->
            refreshVisibleArtworkForUrl(readyUrl)
        }

        JoiAssistant.onStateChanged = {
            syncJoiHudState()
        }
        JoiAssistant.onTranscriptChanged = { txt ->
            joiStatusTv.text = txt
        }
        JoiAssistant.onVisualizerLevel = { level, speaking ->
            joiWaveView.pushLevel(level, speaking)
            topJoiLensBtn.setActivityLevel(level, JoiAssistant.isListening || speaking)
            fullJoiLensBtn.setActivityLevel(level, JoiAssistant.isListening || speaking)
        }
        JoiAssistant.onAutoCloseDrawerRequested = {
            if (joiDrawerExpanded) {
                setJoiDrawerExpanded(false)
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
        fullBackdropDrawable?.setPodcastMode(podcastMode)
        fullArtReticleDrawable?.setPodcastMode(podcastMode)
        fullPrevBtn.setPodcastMode(podcastMode)
        fullNextBtn.setPodcastMode(podcastMode)

        val artUrl = RadioCommander.currentArtworkUrl

        if (podcastMode) {
            val pod = RadioCommander.currentPodcastPreset
            val ep = RadioCommander.currentEpisode
            val podName = pod?.name ?: RadioCommander.currentStationTitle
            val epTitle = ep?.title ?: RadioCommander.statusDetail

            miniTitleTv.text = epTitle
            val remMin = ((RadioCommander.getDurationMs() - RadioCommander.getPositionMs()).coerceAtLeast(0L) / 60_000L)
            miniSubTv.text = if (remMin > 0L) "$podName • pozostało $remMin min" else podName

            fullHeaderTypeTv.text = "ODTWARZANIE Z PODCASTU"
            fullHeaderStationTv.text = podName
            fullTitleTv.text = epTitle
            fullSubtitleTv.text = podName

            fullSeekBar.isEnabled = true
            fullModeBadgeTv.text = "Odcinek podcastu"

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
            val remMin = ((dur - pos).coerceAtLeast(0L) / 60_000L)
            miniSubTv.text = if (dur > 0L && remMin > 0L) "$podName • pozostało $remMin min" else podName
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
        if (!expanded) hideKeyboard(joiCommandInput)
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
        }
        syncSystemBackCallbackState()
    }

    private fun submitTypedJoiCommand() {
        val raw = joiCommandInput.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) return
        joiCommandInput.setText("")
        hideKeyboard(joiCommandInput)
        JoiAssistant.handleTextCommand(this, raw)
    }

    private fun startJoiListeningWithPermissionCheck() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_PERM_JOI)
            return
        }
        JoiAssistant.startManualListen(this)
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
            JoiAssistant.startManualListen(this)
        } else if (requestCode == REQ_AUDIO_PERM_GUARD) {
            startGuardForegroundServiceCompat()
        }
    }

    // =========================================================================
    // WEWNĘTRZNE WARSTWY WEKTOROWE EKRANU I PEŁNEGO ODTWARZACZA CRT HUD
    // =========================================================================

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

    private class HudMainBackdropDrawable(private val density: Float) : Drawable() {
        private val basePaint = Paint()
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0D1E30")
            strokeWidth = 1f
            style = Paint.Style.STROKE
        }
        private val topCyanGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val topAmberGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bottomAmberGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            val w = bounds.width().toFloat().coerceAtLeast(1f)
            val h = bounds.height().toFloat().coerceAtLeast(1f)

            basePaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(
                    Color.parseColor("#07111D"),
                    Color.parseColor("#050911"),
                    Color.parseColor("#070D17")
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            topCyanGlowPaint.shader = RadialGradient(
                w * 0.64f, h * 0.07f, w * 0.55f,
                intArrayOf(Color.parseColor("#2400DCEB"), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
            topAmberGlowPaint.shader = RadialGradient(
                w * 0.22f, h * 0.08f, w * 0.48f,
                intArrayOf(Color.parseColor("#1AFF9800"), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
            bottomAmberGlowPaint.shader = RadialGradient(
                w * 0.50f, h * 0.85f, w * 0.68f,
                intArrayOf(Color.parseColor("#24FF9800"), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return

            canvas.drawRect(b, basePaint)
            val step = (28f * density).coerceAtLeast(16f)
            var x = step * 0.5f
            while (x < w) {
                canvas.drawLine(x, 0f, x, h, gridPaint)
                x += step
            }
            var y = step * 0.5f
            while (y < h) {
                canvas.drawLine(0f, y, w, y, gridPaint)
                y += step
            }
            canvas.drawRect(b, topCyanGlowPaint)
            canvas.drawRect(b, topAmberGlowPaint)
            canvas.drawRect(b, bottomAmberGlowPaint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    private class HudFullPlayerBackdropDrawable(private val density: Float) : Drawable() {
        private val basePaint = Paint()
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0C1C2D")
            strokeWidth = 1f
            style = Paint.Style.STROKE
        }
        private val centerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bottomGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var podcastMode: Boolean = false

        fun setPodcastMode(podcast: Boolean) {
            if (podcastMode != podcast) {
                podcastMode = podcast
                rebuildCenterGlow(bounds)
                invalidateSelf()
            }
        }

        private fun rebuildCenterGlow(bounds: Rect) {
            val w = bounds.width().toFloat().coerceAtLeast(1f)
            val h = bounds.height().toFloat().coerceAtLeast(1f)
            val glowHex = if (podcastMode) "#2600DCEB" else "#28FF9800"
            centerGlowPaint.shader = RadialGradient(
                w * 0.5f, h * 0.30f, w * 0.65f,
                intArrayOf(Color.parseColor(glowHex), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            val w = bounds.width().toFloat().coerceAtLeast(1f)
            val h = bounds.height().toFloat().coerceAtLeast(1f)
            basePaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(Color.parseColor("#06101B"), Color.parseColor("#040810"), Color.parseColor("#060D17")),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            bottomGlowPaint.shader = RadialGradient(
                w * 0.5f, h * 0.88f, w * 0.60f,
                intArrayOf(Color.parseColor("#1800DCEB"), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
            rebuildCenterGlow(bounds)
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return

            canvas.drawRect(b, basePaint)
            val step = (28f * density).coerceAtLeast(16f)
            var x = step * 0.5f
            while (x < w) {
                canvas.drawLine(x, 0f, x, h, gridPaint)
                x += step
            }
            var y = step * 0.5f
            while (y < h) {
                canvas.drawLine(0f, y, w, y, gridPaint)
                y += step
            }
            canvas.drawRect(b, centerGlowPaint)
            canvas.drawRect(b, bottomGlowPaint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    private class HudArtReticleDrawable(private val density: Float) : Drawable() {
        private val octPath = Path()
        private val cornerPath = Path()
        private val crossPath = Path()

        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.MITER
            strokeWidth = 7.5f * density
        }
        private val midGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.MITER
            strokeWidth = 3.6f * density
        }
        private val thinLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.15f * density
            color = Color.parseColor("#2A6F94")
        }
        private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.SQUARE
            strokeJoin = Paint.Join.MITER
            strokeWidth = 3.0f * density
        }
        private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.15f * density
            color = Color.parseColor("#7594A3B8")
        }

        private var podcastMode: Boolean = false

        init {
            applyModeColors()
        }

        fun setPodcastMode(podcast: Boolean) {
            if (podcastMode != podcast) {
                podcastMode = podcast
                applyModeColors()
                invalidateSelf()
            }
        }

        private fun applyModeColors() {
            if (podcastMode) {
                haloPaint.color = Color.parseColor("#3000DCEB")
                midGlowPaint.color = Color.parseColor("#5800DCEB")
                cornerPaint.color = Color.parseColor("#38BDF8")
                thinLinePaint.color = Color.parseColor("#246B8E")
            } else {
                haloPaint.color = Color.parseColor("#34FF9800")
                midGlowPaint.color = Color.parseColor("#66FFA726")
                cornerPaint.color = Color.parseColor("#FFB74D")
                thinLinePaint.color = Color.parseColor("#2A7296")
            }
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            val inset = 4.5f * density
            val l = bounds.left + inset
            val t = bounds.top + inset
            val r = bounds.right - inset
            val b = bounds.bottom - inset
            val w = (r - l).coerceAtLeast(1f)
            val h = (b - t).coerceAtLeast(1f)
            val cut = min(22f * density, min(w, h) * 0.14f)
            val arm = min(26f * density, min(w, h) * 0.16f)

            octPath.reset()
            octPath.moveTo(l + cut, t)
            octPath.lineTo(r - cut, t)
            octPath.lineTo(r, t + cut)
            octPath.lineTo(r, b - cut)
            octPath.lineTo(r - cut, b)
            octPath.lineTo(l + cut, b)
            octPath.lineTo(l, b - cut)
            octPath.lineTo(l, t + cut)
            octPath.close()

            cornerPath.reset()
            cornerPath.moveTo(l, t + cut + arm)
            cornerPath.lineTo(l, t + cut)
            cornerPath.lineTo(l + cut, t)
            cornerPath.lineTo(l + cut + arm, t)

            cornerPath.moveTo(r - cut - arm, t)
            cornerPath.lineTo(r - cut, t)
            cornerPath.lineTo(r, t + cut)
            cornerPath.lineTo(r, t + cut + arm)

            cornerPath.moveTo(r, b - cut - arm)
            cornerPath.lineTo(r, b - cut)
            cornerPath.lineTo(r - cut, b)
            cornerPath.lineTo(r - cut - arm, b)

            cornerPath.moveTo(l + cut + arm, b)
            cornerPath.lineTo(l + cut, b)
            cornerPath.lineTo(l, b - cut)
            cornerPath.lineTo(l, b - cut - arm)

            crossPath.reset()
            val cr = 4f * density
            val mx = (l + r) * 0.5f
            val my = (t + b) * 0.5f
            fun addCross(cx: Float, cy: Float) {
                crossPath.moveTo(cx - cr, cy)
                crossPath.lineTo(cx + cr, cy)
                crossPath.moveTo(cx, cy - cr)
                crossPath.lineTo(cx, cy + cr)
            }
            addCross(mx, t + 6f * density)
            addCross(mx, b - 6f * density)
            addCross(l + 6f * density, my)
            addCross(r - 6f * density, my)
        }

        override fun draw(canvas: Canvas) {
            canvas.drawPath(cornerPath, haloPaint)
            canvas.drawPath(cornerPath, midGlowPaint)
            canvas.drawPath(octPath, thinLinePaint)
            canvas.drawPath(cornerPath, cornerPaint)
            canvas.drawPath(crossPath, crossPaint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private class HudDualCornerEpgDrawable(private val density: Float) : Drawable() {
        private val mainPath = Path()
        private val amberCornerPath = Path()
        private val cyanCornerPath = Path()
        private val crossPath = Path()

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.15f * density
            color = Color.parseColor("#1D4E6E")
        }
        private val amberHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.MITER
            strokeWidth = 6.5f * density
            color = Color.parseColor("#38FF9800")
        }
        private val amberBracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.SQUARE
            strokeJoin = Paint.Join.MITER
            strokeWidth = 2.6f * density
            color = Color.parseColor("#FFB74D")
        }
        private val cyanBracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.SQUARE
            strokeJoin = Paint.Join.MITER
            strokeWidth = 1.8f * density
            color = Color.parseColor("#38BDF8")
        }
        private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.15f * density
            color = Color.parseColor("#38BDF8")
            alpha = 160
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            val inset = 3.5f * density
            val l = bounds.left + inset
            val t = bounds.top + inset
            val r = bounds.right - inset
            val b = bounds.bottom - inset
            val w = (r - l).coerceAtLeast(1f)
            val h = (b - t).coerceAtLeast(1f)
            val cut = min(13f * density, min(w, h) * 0.22f)
            val arm = min(22f * density, min(w, h) * 0.25f)

            fillPaint.shader = LinearGradient(
                0f, t, 0f, b,
                Color.parseColor("#0D1929"),
                Color.parseColor("#070F1A"),
                Shader.TileMode.CLAMP
            )

            mainPath.reset()
            mainPath.moveTo(l + cut, t)
            mainPath.lineTo(r - cut, t)
            mainPath.lineTo(r, t + cut)
            mainPath.lineTo(r, b - cut)
            mainPath.lineTo(r - cut, b)
            mainPath.lineTo(l + cut, b)
            mainPath.lineTo(l, b - cut)
            mainPath.lineTo(l, t + cut)
            mainPath.close()

            amberCornerPath.reset()
            amberCornerPath.moveTo(l, t + cut + arm)
            amberCornerPath.lineTo(l, t + cut)
            amberCornerPath.lineTo(l + cut, t)
            amberCornerPath.lineTo(l + cut + arm, t)

            amberCornerPath.moveTo(r, b - cut - arm)
            amberCornerPath.lineTo(r, b - cut)
            amberCornerPath.lineTo(r - cut, b)
            amberCornerPath.lineTo(r - cut - arm, b)

            cyanCornerPath.reset()
            val cArm = arm * 0.7f
            cyanCornerPath.moveTo(r - cut - cArm, t)
            cyanCornerPath.lineTo(r - cut, t)
            cyanCornerPath.lineTo(r, t + cut)
            cyanCornerPath.lineTo(r, t + cut + cArm)

            cyanCornerPath.moveTo(l + cut + cArm, b)
            cyanCornerPath.lineTo(l + cut, b)
            cyanCornerPath.lineTo(l, b - cut)
            cyanCornerPath.lineTo(l, b - cut - cArm)

            crossPath.reset()
            val cr = 3.5f * density
            val cx = r - 13f * density
            val cyTop = t + 20f * density
            crossPath.moveTo(cx - cr, cyTop)
            crossPath.lineTo(cx + cr, cyTop)
            crossPath.moveTo(cx, cyTop - cr)
            crossPath.lineTo(cx, cyTop + cr)
        }

        override fun draw(canvas: Canvas) {
            canvas.drawPath(amberCornerPath, amberHaloPaint)
            canvas.drawPath(mainPath, fillPaint)
            canvas.drawPath(mainPath, borderPaint)
            canvas.drawPath(cyanCornerPath, cyanBracketPaint)
            canvas.drawPath(amberCornerPath, amberBracketPaint)
            canvas.drawPath(crossPath, crossPaint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private class HudAccentFrameDrawable(
        private val density: Float,
        private val fillTopColor: Int,
        private val fillBottomColor: Int,
        private val strokeColor: Int,
        private val glowColor: Int,
        private val bracketColor: Int,
        private val cutDp: Float = 9f,
        private val insetDp: Float = 2.5f,
        private val glowStrength: Float = 0.5f,
        private val outerBrackets: Boolean = false,
        private val showPlusCrosshair: Boolean = false,
        private val showSideSparks: Boolean = false
    ) : Drawable() {

        private val mainPath = Path()
        private val bracketPath = Path()
        private val decorPath = Path()

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.MITER
            color = glowColor
            strokeWidth = 6.0f * density
            alpha = (34f * glowStrength).toInt().coerceIn(0, 120)
        }
        private val midGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.MITER
            color = glowColor
            strokeWidth = 3.0f * density
            alpha = (76f * glowStrength).toInt().coerceIn(0, 180)
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.MITER
            color = strokeColor
            strokeWidth = 1.15f * density
        }
        private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.SQUARE
            strokeJoin = Paint.Join.MITER
            color = bracketColor
            strokeWidth = 1.9f * density
        }
        private val decorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.SQUARE
            color = bracketColor
            strokeWidth = 1.1f * density
            alpha = 145
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            val inset = insetDp * density
            val l = bounds.left + inset
            val t = bounds.top + inset
            val r = bounds.right - inset
            val b = bounds.bottom - inset
            val w = (r - l).coerceAtLeast(1f)
            val h = (b - t).coerceAtLeast(1f)
            val cut = min(cutDp * density, min(w, h) * 0.28f)

            fillPaint.shader = LinearGradient(0f, t, 0f, b, fillTopColor, fillBottomColor, Shader.TileMode.CLAMP)

            mainPath.reset()
            mainPath.moveTo(l + cut, t)
            mainPath.lineTo(r - cut, t)
            mainPath.lineTo(r, t + cut)
            mainPath.lineTo(r, b - cut)
            mainPath.lineTo(r - cut, b)
            mainPath.lineTo(l + cut, b)
            mainPath.lineTo(l, b - cut)
            mainPath.lineTo(l, t + cut)
            mainPath.close()

            bracketPath.reset()
            if (outerBrackets) {
                val pad = 1.6f * density
                val arm = min(8.5f * density, min(w, h) * 0.26f)
                val ol = (l - pad).coerceAtLeast(bounds.left + 1f)
                val ot = (t - pad).coerceAtLeast(bounds.top + 1f)
                val orx = (r + pad).coerceAtMost(bounds.right - 1f)
                val ob = (b + pad).coerceAtMost(bounds.bottom - 1f)

                bracketPath.moveTo(ol, ot + arm)
                bracketPath.lineTo(ol, ot)
                bracketPath.lineTo(ol + arm, ot)

                bracketPath.moveTo(orx - arm, ot)
                bracketPath.lineTo(orx, ot)
                bracketPath.lineTo(orx, ot + arm)

                bracketPath.moveTo(orx, ob - arm)
                bracketPath.lineTo(orx, ob)
                bracketPath.lineTo(orx - arm, ob)

                bracketPath.moveTo(ol + arm, ob)
                bracketPath.lineTo(ol, ob)
                bracketPath.lineTo(ol, ob - arm)
            } else {
                val armH = min(8f * density, w * 0.16f)
                val armV = min(7f * density, h * 0.16f)

                bracketPath.moveTo(l, t + cut + armV)
                bracketPath.lineTo(l, t + cut)
                bracketPath.lineTo(l + cut, t)
                bracketPath.lineTo(l + cut + armH, t)

                bracketPath.moveTo(r - cut - armH, t)
                bracketPath.lineTo(r - cut, t)
                bracketPath.lineTo(r, t + cut)
                bracketPath.lineTo(r, t + cut + armV)

                bracketPath.moveTo(r, b - cut - armV)
                bracketPath.lineTo(r, b - cut)
                bracketPath.lineTo(r - cut, b)
                bracketPath.lineTo(r - cut - armH, b)

                bracketPath.moveTo(l + cut + armH, b)
                bracketPath.lineTo(l + cut, b)
                bracketPath.lineTo(l, b - cut)
                bracketPath.lineTo(l, b - cut - armV)
            }

            decorPath.reset()
            if (showPlusCrosshair) {
                val cx = r - 11f * density
                val cy = t + 11f * density
                val rad = 3.2f * density
                decorPath.moveTo(cx - rad, cy)
                decorPath.lineTo(cx + rad, cy)
                decorPath.moveTo(cx, cy - rad)
                decorPath.lineTo(cx, cy + rad)
            }
            if (showSideSparks) {
                val midY = (t + b) * 0.5f
                val tick = 4.5f * density
                decorPath.moveTo(l + 3f * density, midY)
                decorPath.lineTo(l + 3f * density + tick, midY)
                decorPath.moveTo(r - 3f * density - tick, midY)
                decorPath.lineTo(r - 3f * density, midY)
            }
        }

        override fun draw(canvas: Canvas) {
            if (glowStrength > 0.05f) {
                canvas.drawPath(mainPath, outerHaloPaint)
                canvas.drawPath(mainPath, midGlowPaint)
            }
            canvas.drawPath(mainPath, fillPaint)
            canvas.drawPath(mainPath, borderPaint)
            canvas.drawPath(bracketPath, bracketPaint)
            if (showPlusCrosshair || showSideSparks) {
                canvas.drawPath(decorPath, decorPaint)
            }
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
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

    private class HudTopHeaderHost(context: Context) : LinearLayout(context) {
        private val density = resources.displayMetrics.density
        private val topLinePath = Path()
        private val bottomLinePath = Path()
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.15f * density
            color = Color.parseColor("#1D4E6E")
        }
        private val cyanTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 2.1f * density
            color = Color.parseColor("#00DCEB")
        }
        private val amberTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 2.1f * density
            color = Color.parseColor("#FFA726")
        }

        init {
            setWillNotDraw(false)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val wf = w.toFloat()
            val hf = h.toFloat()
            val pad = 10f * density
            val step = 5f * density

            topLinePath.reset()
            topLinePath.moveTo(pad, 3.5f * density)
            topLinePath.lineTo(wf * 0.48f, 3.5f * density)
            topLinePath.lineTo(wf * 0.48f + step, 1.5f * density)
            topLinePath.lineTo(wf - pad, 1.5f * density)

            bottomLinePath.reset()
            bottomLinePath.moveTo(pad, hf - 1.5f * density)
            bottomLinePath.lineTo(wf - pad, hf - 1.5f * density)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val wf = width.toFloat()
            val hf = height.toFloat()
            if (wf <= 0f || hf <= 0f) return
            canvas.drawPath(topLinePath, linePaint)
            canvas.drawPath(bottomLinePath, linePaint)
            val y = hf - 1.5f * density
            canvas.drawLine(12f * density, y, 36f * density, y, amberTickPaint)
            canvas.drawLine(wf - 66f * density, y, wf - 44f * density, y, cyanTickPaint)
        }
    }

    private class HudBottomHorizonView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val horizonPath = Path()
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.4f * density
            color = Color.parseColor("#2A00DCEB")
        }
        private val crispPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
            color = Color.parseColor("#1E5D82")
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val wf = w.toFloat()
            val hf = h.toFloat()
            val bevel = min(9f * density, hf * 0.85f)
            horizonPath.reset()
            horizonPath.moveTo(2f * density, hf - 1f)
            horizonPath.lineTo(2f * density + bevel, hf - 1f - bevel)
            horizonPath.lineTo(wf - 2f * density - bevel, hf - 1f - bevel)
            horizonPath.lineTo(wf - 2f * density, hf - 1f)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawPath(horizonPath, glowPaint)
            canvas.drawPath(horizonPath, crispPaint)
        }
    }

    private class HudMiniSignalBarsView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#00DCEB")
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 2f || h <= 2f) return
            val barW = (w / 5.2f).coerceAtLeast(1.2f * density)
            val gap = (w - barW * 3f) * 0.5f
            canvas.drawRect(0f, h * 0.58f, barW, h, barPaint)
            canvas.drawRect(barW + gap, h * 0.30f, barW * 2f + gap, h, barPaint)
            canvas.drawRect((barW + gap) * 2f, 0f, w, h, barPaint)
        }
    }

    private class HudTimelinePulseDecorView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val leftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
            color = Color.parseColor("#6638BDF8")
        }
        private val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
            color = Color.parseColor("#4494A3B8")
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 10f || h <= 3f) return
            val cy = h * 0.55f
            val step = 3.4f * density

            for (i in 0 until 14) {
                val x = 18f * density + i * step
                val amp = sin((i.toDouble() / 13.0) * PI).toFloat() * h * 0.44f
                canvas.drawLine(x, cy - amp, x, cy + amp, leftPaint)
            }
            for (i in 0 until 16) {
                val x = w - 16f * density - i * step
                val amp = sin((i.toDouble() / 15.0) * PI).toFloat() * h * 0.42f
                canvas.drawLine(x, cy - amp, x, cy + amp, rightPaint)
            }
        }
    }

    private class HudMiniSpectrumView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val glowLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
            color = Color.parseColor("#2400DCEB")
        }

        private var isAnimating: Boolean = false
        private var phase: Double = 0.0

        private val tickRunnable = object : Runnable {
            override fun run() {
                if (!isAnimating || !isAttachedToWindow) return
                phase += 0.42
                postInvalidateOnAnimation()
                postDelayed(this, 60L)
            }
        }

        fun setPlaybackActive(active: Boolean) {
            if (isAnimating == active) return
            isAnimating = active
            removeCallbacks(tickRunnable)
            if (active && isAttachedToWindow) post(tickRunnable)
            else postInvalidateOnAnimation()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (isAnimating) {
                removeCallbacks(tickRunnable)
                post(tickRunnable)
            }
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(tickRunnable)
            super.onDetachedFromWindow()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0) {
                barPaint.shader = LinearGradient(
                    0f, 0f, w.toFloat(), 0f,
                    intArrayOf(
                        Color.parseColor("#00DCEB"),
                        Color.parseColor("#38BDF8"),
                        Color.parseColor("#FFB74D"),
                        Color.parseColor("#00DCEB")
                    ),
                    floatArrayOf(0f, 0.38f, 0.68f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 4f || h <= 4f) return

            val midY = h * 0.5f
            canvas.drawLine(0f, midY, w, midY, glowLinePaint)

            val count = 28
            val step = w / count.toFloat()
            val barW = (step * 0.52f).coerceAtLeast(1.4f * density)

            for (i in 0 until count) {
                val norm = (i.toFloat() + 0.5f) / count.toFloat()
                val env = sin(norm * PI).toFloat()
                val waveA = abs(sin(i * 0.65 + phase)).toFloat()
                val waveB = abs(cos(i * 0.37 - phase * 0.7)).toFloat()
                val amp = if (isAnimating) {
                    (0.18f + (waveA * 0.58f + waveB * 0.36f) * env).coerceIn(0.12f, 0.96f)
                } else {
                    (0.12f + 0.22f * env * abs(sin(i * 0.8)).toFloat()).coerceIn(0.10f, 0.36f)
                }
                val halfH = (h * 0.48f * amp).coerceAtLeast(1.2f * density)
                val left = i * step + (step - barW) * 0.5f
                canvas.drawRoundRect(left, midY - halfH, left + barW, midY + halfH, barW * 0.5f, barW * 0.5f, barPaint)
            }
        }
    }
}
