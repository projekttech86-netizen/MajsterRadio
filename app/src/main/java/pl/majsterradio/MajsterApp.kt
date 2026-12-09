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
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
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

        private const val COLOR_BG_MAIN = "#060A10"
        private const val COLOR_BG_PANEL = "#0D141F"
        private const val COLOR_BG_CARD = "#101824"
        private const val COLOR_BORDER_SUBTLE = "#1E2C3E"
        private const val COLOR_ACCENT_AMBER = "#FF9800"
        private const val COLOR_ACCENT_AMBER_BRIGHT = "#FFA726"
        private const val COLOR_ACCENT_CYAN = "#00DCEB"
        private const val COLOR_TEXT_PRIMARY = "#F8FAFC"
        private const val COLOR_TEXT_SECONDARY = "#94A3B8"
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var contentLoadJob: Job? = null
    private var searchDebounceJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var sleepTimerEndRealtimeMs: Long = 0L

    private var activeTab: MainTab = MainTab.RADIO
    private var selectedRadioChipId: String = "r_top_pl"
    private var selectedPodcastChipId: String = "p_top_pl"
    private var openedPodcastChannel: PodcastPreset? = null
    private var currentSearchQuery: String = ""

    private var joiDrawerExpanded: Boolean = false
    private var fullPlayerVisible: Boolean = false
    private var userDraggingSeekBar: Boolean = false

    // Widoki głównego ekranu K-2049
    private lateinit var guardToggleBtn: TextView
    private lateinit var topJoiLensBtn: K2049JoiLensButtonView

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
    private lateinit var miniStarBtn: TextView
    private lateinit var miniPlayPauseBtn: TextView
    private lateinit var miniProgressFill: View
    private lateinit var miniProgressRest: View

    private lateinit var tabRadioBtn: TextView
    private lateinit var tabPodcastsBtn: TextView
    private lateinit var tabSearchBtn: TextView

    // Pełnoekranowy odtwarzacz (Overlay)
    private lateinit var fullPlayerOverlay: FrameLayout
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
    private lateinit var fullPrevBtn: TextView
    private lateinit var fullPlayPauseBtn: TextView
    private lateinit var fullNextBtn: TextView
    private lateinit var fullSleepBtn: TextView
    private lateinit var fullDescHeaderTv: TextView
    private lateinit var fullDescBodyTv: TextView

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

        @Suppress("DEPRECATION")
        window.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            statusBarColor = Color.parseColor(COLOR_BG_MAIN)
            navigationBarColor = Color.parseColor(COLOR_BG_MAIN)
        }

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

    // =========================================================================
    // OBSŁUGA COFANIA SYSTEMOWEGO (ANDROID 8..16 + GESTY PREDICTIVE BACK)
    // =========================================================================

    private fun canHandleInternalBack(): Boolean {
        if (fullPlayerVisible) return true
        if (joiDrawerExpanded) return true
        if (openedPodcastChannel != null) return true
        if (activeTab != MainTab.RADIO) return true
        return false
    }

    private fun handleInternalBackNavigation(): Boolean {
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
    // BUDOWA KOMPLETNEGO INTERFEJSU K-2049 CRT HUD
    // =========================================================================

    private fun buildRootLayout(): View {
        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor(COLOR_BG_MAIN))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. Górny pasek nagłówka K-2049 // AUDIO + TŁO + Soczewka Joi [◎]
        mainColumn.addView(buildTopHudHeader())

        // 2. Rozwijana szufladka asystentki Joi z oscyloskopem Voight-Kampff
        joiDrawerContainer = buildJoiDrawerPanel()
        mainColumn.addView(joiDrawerContainer)

        // 3. Pasek poziomych pigułek kategorii (Radio / Podcasty)
        chipsScrollView = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(12), dp(6), dp(12), dp(8))
        }
        chipsRowLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chipsScrollView.addView(chipsRowLayout)
        mainColumn.addView(chipsScrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 4. Pasek wyszukiwania (widoczny na zakładce SZUKAJ)
        searchBarContainer = buildSearchBarPanel()
        mainColumn.addView(searchBarContainer)

        // 5. Główna lista z recyklingiem ViewHolderów (odświeżanie 0 ms bez konieczności przewijania palcem)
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
            setPadding(dp(12), dp(4), dp(12), dp(12))
        }
        mainColumn.addView(
            contentListView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // 6. Dolny Mini-Player z osią postępu
        miniPlayerCard = buildMiniPlayerBar()
        mainColumn.addView(miniPlayerCard)

        // 7. Dolny pasek 3 zakładek (RADIO | PODCASTY | SZUKAJ)
        mainColumn.addView(buildBottomTabsBar())

        rootFrame.addView(mainColumn)

        // 8. Pełnoekranowy odtwarzacz (EPG + Jakość Strumienia / Podcast Player)
        fullPlayerOverlay = buildFullPlayerOverlay()
        fullPlayerOverlay.visibility = View.GONE
        rootFrame.addView(fullPlayerOverlay)

        return rootFrame
    }

    private fun buildTopHudHeader(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(8))
        }

        val orangeBar = View(this).apply {
            background = roundedShape(COLOR_ACCENT_AMBER, radiusDp = 4f)
            layoutParams = LinearLayout.LayoutParams(dp(5), dp(28)).apply {
                rightMargin = dp(10)
            }
        }
        bar.addView(orangeBar)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val mainTitle = TextView(this).apply {
            text = "K-2049 // AUDIO"
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.03f
        }
        val subTitle = TextView(this).apply {
            text = "CRT HUD • HD STREAM"
            setTextColor(Color.parseColor(COLOR_ACCENT_CYAN))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.06f
        }
        titleCol.addView(mainTitle)
        titleCol.addView(subTitle)
        bar.addView(titleCol)

        guardToggleBtn = TextView(this).apply {
            text = "○ TŁO"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedShape("#0E1623", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 20f)
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(10)
            }
            setOnClickListener { toggleBackgroundVoiceGuard() }
        }
        bar.addView(guardToggleBtn)

        topJoiLensBtn = K2049JoiLensButtonView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            setOnClickListener { handleJoiLensClick() }
        }
        bar.addView(topJoiLensBtn)

        return bar
    }

    private fun buildJoiDrawerPanel(): LinearLayout {
        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(10), dp(14), dp(12))
            background = roundedShape("#0B1320", strokeHex = "#1E3A5F", strokeWidthDp = 1f, radiusDp = 16f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
                bottomMargin = dp(6)
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        joiStatusTv = TextView(this).apply {
            text = "JOI GOTOWA • Powiedz lub wpisz rozkaz"
            setTextColor(Color.parseColor(COLOR_ACCENT_CYAN))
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
            background = roundedShape("#132032", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 12f)
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setOnClickListener {
                RadioCommander.setVoiceMuted(!RadioCommander.ttsMuted)
                syncAllPlayerAndHudViews()
            }
        }
        val closeDrawerBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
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

        joiWaveView = K2049VoightKampffWaveView(this).apply {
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
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            setSingleLine(true)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedShape("#070C14", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitTypedJoiCommand()
                    true
                } else false
            }
        }
        val speakNowBtn = TextView(this).apply {
            text = "🎤 MÓW"
            setTextColor(Color.parseColor("#081018"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundedShape(COLOR_ACCENT_CYAN, radiusDp = 12f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { startJoiListeningWithPermissionCheck() }
        }
        val sendCmdBtn = TextView(this).apply {
            text = "WYŚLIJ"
            setTextColor(Color.parseColor("#0B0F17"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundedShape(COLOR_ACCENT_AMBER, radiusDp = 12f)
            setOnClickListener { submitTypedJoiCommand() }
        }
        inputRow.addView(joiCommandInput)
        inputRow.addView(speakNowBtn)
        inputRow.addView(sendCmdBtn)
        drawer.addView(inputRow)

        return drawer
    }

    private fun buildSearchBarPanel(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        searchInputEt = EditText(this).apply {
            hint = "Szukaj stacji lub polskiego podcastu..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedShape("#0D1522", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 14f)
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
            setTextColor(Color.parseColor("#0B0F17"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = roundedShape(COLOR_ACCENT_AMBER, radiusDp = 14f)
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
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#0E1520", strokeHex = COLOR_ACCENT_AMBER, strokeWidthDp = 1.2f, radiusDp = 18f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
                topMargin = dp(4)
                bottomMargin = dp(8)
            }
            setOnClickListener { setFullPlayerVisible(true) }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(8))
        }

        miniArtIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedShape("#1B2638", radiusDp = 10f)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                rightMargin = dp(11)
            }
        }
        row.addView(miniArtIv)

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        miniTitleTv = TextView(this).apply {
            text = "Wybierz stację lub podcast"
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        miniSubTv = TextView(this).apply {
            text = "Gotowy do odbioru HD"
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(miniTitleTv)
        textCol.addView(miniSubTv)
        row.addView(textCol)

        miniStarBtn = TextView(this).apply {
            text = "☆"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            setTextColor(Color.parseColor(COLOR_ACCENT_AMBER))
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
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
        row.addView(miniStarBtn)

        miniPlayPauseBtn = TextView(this).apply {
            text = "▶"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.parseColor("#0B0F17"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = ovalShape(COLOR_ACCENT_AMBER)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener {
                RadioCommander.togglePlayPause(this@MainActivity)
            }
        }
        row.addView(miniPlayPauseBtn)
        wrapper.addView(row)

        val progressTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#1D283A"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
                bottomMargin = dp(2)
            }
        }
        miniProgressFill = View(this).apply {
            setBackgroundColor(Color.parseColor(COLOR_ACCENT_AMBER))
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
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(2), dp(12), dp(10))
        }

        fun createTabBtn(label: String, tab: MainTab): TextView = TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(11), dp(8), dp(11))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener { switchMainTab(tab) }
        }

        tabRadioBtn = createTabBtn("RADIO", MainTab.RADIO)
        tabPodcastsBtn = createTabBtn("PODCASTY", MainTab.PODCASTS)
        tabSearchBtn = createTabBtn("🔍 SZUKAJ", MainTab.SEARCH)

        bar.addView(tabRadioBtn)
        bar.addView(tabPodcastsBtn)
        bar.addView(tabSearchBtn)
        return bar
    }

    private fun buildFullPlayerOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor(COLOR_BG_MAIN))
            isClickable = true
            isFocusable = true
        }

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(18), dp(12), dp(18), dp(24))
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // Górny pasek pełnego odtwarzacza
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(18)
            }
        }
        val collapseBtn = TextView(this).apply {
            text = "∨"
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(4), dp(14), dp(4))
            setOnClickListener { setFullPlayerVisible(false) }
        }
        val headerCenter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fullHeaderTypeTv = TextView(this).apply {
            text = "STACJA RADIOWA NA ŻYWO"
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
        }
        fullHeaderStationTv = TextView(this).apply {
            text = "Radio"
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        headerCenter.addView(fullHeaderTypeTv)
        headerCenter.addView(fullHeaderStationTv)

        fullJoiLensBtn = K2049JoiLensButtonView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                rightMargin = dp(8)
            }
            setOnClickListener {
                setFullPlayerVisible(false)
                handleJoiLensClick()
            }
        }

        fullStarBtn = TextView(this).apply {
            text = "☆"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(Color.parseColor(COLOR_ACCENT_AMBER))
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

        // Duża okładka
        val artSize = (resources.displayMetrics.widthPixels * 0.72f).toInt().coerceIn(dp(220), dp(310))
        fullArtIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedShape("#131D2B", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 24f)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(artSize, artSize).apply {
                bottomMargin = dp(22)
            }
        }
        col.addView(fullArtIv)

        // Tytuł i podtytuł
        fullTitleTv = TextView(this).apply {
            text = "Terminal K-2049"
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        fullSubtitleTv = TextView(this).apply {
            text = "Polska • Na żywo"
            setTextColor(Color.parseColor(COLOR_ACCENT_CYAN))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        }
        col.addView(fullTitleTv)
        col.addView(fullSubtitleTv)

        // Oś czasu SeekBar
        fullSeekBar = SeekBar(this).apply {
            max = 1000
            progress = 1000
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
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
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(20)
            }
        }
        fullElapsedTv = TextView(this).apply {
            text = "0:00"
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fullModeBadgeTv = TextView(this).apply {
            text = "● NA ŻYWO"
            setTextColor(Color.parseColor(COLOR_ACCENT_AMBER))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f)
        }
        fullDurationTv = TextView(this).apply {
            text = "LIVE"
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        timelineLabelsRow.addView(fullElapsedTv)
        timelineLabelsRow.addView(fullModeBadgeTv)
        timelineLabelsRow.addView(fullDurationTv)
        col.addView(timelineLabelsRow)

        // Wiersz kontrolek odtwarzacza (Jakość/Prędkość | Prev | Play/Pause | Next | Sen)
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(24)
            }
        }

        fullQualityOrSpeedBtn = TextView(this).apply {
            text = "128k MP3"
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundedShape("#0E1726", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 18f)
            setOnClickListener { handleQualityOrSpeedClick() }
        }

        fullPrevBtn = TextView(this).apply {
            text = "⏮"
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(-15_000L)
                else RadioCommander.prevRadioPreset(speakConfirm = false)
            }
        }

        fullPlayPauseBtn = TextView(this).apply {
            text = "▶"
            setTextColor(Color.parseColor("#080C12"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = ovalShape("#FFFFFF")
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(72)).apply {
                leftMargin = dp(8)
                rightMargin = dp(8)
            }
            setOnClickListener { RadioCommander.togglePlayPause(this@MainActivity) }
        }

        fullNextBtn = TextView(this).apply {
            text = "⏭"
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(30_000L)
                else RadioCommander.nextRadioPreset(speakConfirm = false)
            }
        }

        fullSleepBtn = TextView(this).apply {
            text = "⏱ Sen"
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundedShape("#0E1726", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 18f)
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
            background = roundedShape("#0D1420", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 18f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        fullDescHeaderTv = TextView(this).apply {
            text = "RAMÓWKA STACJI (EPG) // NA ANTENIE"
            setTextColor(Color.parseColor(COLOR_ACCENT_AMBER))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.04f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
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
        fun styleTab(btn: TextView, selected: Boolean) {
            if (selected) {
                btn.background = roundedShape("#121A26", strokeHex = COLOR_ACCENT_AMBER, strokeWidthDp = 1.4f, radiusDp = 14f)
                btn.setTextColor(Color.parseColor(COLOR_ACCENT_AMBER_BRIGHT))
            } else {
                btn.background = roundedShape("#0B111B", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 14f)
                btn.setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            }
        }
        styleTab(tabRadioBtn, activeTab == MainTab.RADIO)
        styleTab(tabPodcastsBtn, activeTab == MainTab.PODCASTS)
        styleTab(tabSearchBtn, activeTab == MainTab.SEARCH)
    }

    private fun rebuildCategoryChips() {
        chipsRowLayout.removeAllViews()

        data class ChipSpec(val id: String, val label: String)

        val specs = mutableListOf<ChipSpec>()
        val selectedId = if (activeTab == MainTab.RADIO) {
            specs.add(ChipSpec("fav", "★ Ulubione"))
            specs.add(ChipSpec("recent", "↺ Ostatnio"))
            OnlineCatalogRepository.radioCategories.forEach { cat ->
                specs.add(ChipSpec(cat.id, cat.title))
            }
            selectedRadioChipId
        } else {
            specs.add(ChipSpec("fav", "★ Ulubione"))
            specs.add(ChipSpec("recent", "↺ Ostatnio"))
            OnlineCatalogRepository.podcastCategories.forEach { cat ->
                specs.add(ChipSpec(cat.id, cat.title))
            }
            selectedPodcastChipId
        }

        var activeChipView: View? = null

        for (spec in specs) {
            val isSelected = (spec.id == selectedId)
            val chipTv = TextView(this).apply {
                text = spec.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setSingleLine(true)
                setPadding(dp(16), dp(9), dp(16), dp(9))
                if (isSelected) {
                    setTextColor(Color.parseColor("#0B0F17"))
                    background = roundedShape(COLOR_ACCENT_AMBER, radiusDp = 20f)
                } else {
                    setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
                    background = roundedShape("#0D1420", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 20f)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = dp(8)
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

        // Natychmiastowe odświeżenie widoku na klatce 0 (żeby stary widok nigdy nie zostawał zamrożony!)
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

        // 1. Błyskawiczny odczyt z pamięci telefonu / RAM (0 ms!)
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

        // 2. Odświeżenie RSS w tle i trwały zapis okładek odcinków w pamięci telefonu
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
    // ADAPTER Z VIEWHOLDEREM + TRWAŁE OKŁADKI 0 MS Z PAMIĘCI TELEFONU
    // =========================================================================

    private inner class K2049RowsAdapter : BaseAdapter() {
        private val rows = ArrayList<UiRow>()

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
                    setPadding(0, dp(5), 0, dp(5))
                }
                val leftCard = createCompactTileCard()
                val rightCard = createCompactTileCard()
                leftCard.root.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(5)
                }
                rightCard.root.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(5)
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
            val card = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = roundedShape(COLOR_BG_CARD, strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 16f)
                minimumHeight = dp(76)
            }
            val iv = ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundedShape("#1A2436", radiusDp = 12f)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(dp(54), dp(54)).apply {
                    rightMargin = dp(10)
                }
            }
            val textCol = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleTv = TextView(this@MainActivity).apply {
                setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTv = TextView(this@MainActivity).apply {
                setTextColor(Color.parseColor(COLOR_ACCENT_CYAN))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(titleTv)
            textCol.addView(subTv)
            card.addView(iv)
            card.addView(textCol)
            return SingleTileRefs(card, iv, titleTv, subTv)
        }

        private fun populateCompactTile(refs: SingleTileRefs, entry: GridTileEntry) {
            when (entry) {
                is GridTileEntry.PresetRadio -> {
                    val r = entry.preset
                    refs.titleTv.text = r.name
                    refs.subTv.text = r.subtitle
                    refs.subTv.setTextColor(Color.parseColor("#64748B"))
                    bindArtworkFast(refs.artIv, r.artworkUrl, "R_${r.name}") {
                        CarArtGenerator.getRadioLogoBytes(r)
                    }
                    refs.root.setOnClickListener {
                        RadioCommander.playRadioPreset(r, speakConfirm = false)
                    }
                }
                is GridTileEntry.OnlineRadio -> {
                    refs.titleTv.text = entry.name
                    refs.subTv.text = entry.subtitle.ifBlank { "Polska • Live" }
                    refs.subTv.setTextColor(Color.parseColor("#64748B"))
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
                    refs.subTv.setTextColor(Color.parseColor(COLOR_ACCENT_CYAN))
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
            val holder: EpisodeRowHolder
            val card: LinearLayout
            if (convertView != null && convertView.tag is EpisodeRowHolder) {
                card = convertView as LinearLayout
                holder = convertView.tag as EpisodeRowHolder
            } else {
                val outer = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(6), 0, dp(6))
                }
                val inner = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(14), dp(14), dp(12))
                    background = roundedShape(COLOR_BG_CARD, strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 18f)
                }

                val topRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                }
                val artIv = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = roundedShape("#1A2536", radiusDp = 12f)
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(dp(74), dp(74)).apply {
                        rightMargin = dp(12)
                    }
                }
                val titleCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val showTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor(COLOR_ACCENT_CYAN))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val epTitleTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(2)
                    }
                }
                titleCol.addView(showTv)
                titleCol.addView(epTitleTv)
                topRow.addView(artIv)
                topRow.addView(titleCol)
                inner.addView(topRow)

                val descTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(dp(2).toFloat(), 1.05f)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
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
                    setTextColor(Color.parseColor("#CBD5E1"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val playBtn = TextView(this@MainActivity).apply {
                    text = "▶"
                    setTextColor(Color.parseColor("#0B0F17"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    background = ovalShape("#FFFFFF")
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                }
                bottomRow.addView(metaTv)
                bottomRow.addView(playBtn)
                inner.addView(bottomRow)

                outer.addView(inner)
                card = outer
                holder = EpisodeRowHolder(inner, artIv, showTv, epTitleTv, descTv, metaTv, playBtn)
                card.tag = holder
            }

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
                if (savedProgress != null) {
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
            val box = (convertView as? LinearLayout)?.takeIf { it.tag == "BANNER_ROW" }
                ?: LinearLayout(this@MainActivity).apply {
                    tag = "BANNER_ROW"
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = roundedShape("#0E1726", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 14f)
                }
            box.removeAllViews()

            if (banner.showBackToCategories) {
                val backBtn = TextView(this@MainActivity).apply {
                    text = "← Kategorie"
                    setTextColor(Color.parseColor("#0B0F17"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    background = roundedShape(COLOR_ACCENT_AMBER, radiusDp = 12f)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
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
                setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (banner.subtitle.isNotBlank()) {
                col.addView(TextView(this@MainActivity).apply {
                    text = banner.subtitle
                    setTextColor(Color.parseColor(COLOR_ACCENT_CYAN))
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
                    setTextColor(Color.parseColor(COLOR_ACCENT_AMBER))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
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
            val tv = (convertView as? TextView)?.takeIf { it.tag == "STATUS_ROW" }
                ?: TextView(this@MainActivity).apply {
                    tag = "STATUS_ROW"
                    setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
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
        val subTv: TextView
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
        val playBtn: TextView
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
        syncJoiHudState()

        val guardActive = VoiceGuardService.guardEnabled
        if (guardActive) {
            guardToggleBtn.text = "● TŁO"
            guardToggleBtn.setTextColor(Color.parseColor("#081018"))
            guardToggleBtn.background = roundedShape(COLOR_ACCENT_CYAN, radiusDp = 20f)
        } else {
            guardToggleBtn.text = "○ TŁO"
            guardToggleBtn.setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            guardToggleBtn.background = roundedShape("#0E1623", strokeHex = COLOR_BORDER_SUBTLE, strokeWidthDp = 1f, radiusDp = 20f)
        }

        val isPlaying = RadioCommander.isPlaying
        miniPlayPauseBtn.text = if (isPlaying) "❚❚" else "▶"
        fullPlayPauseBtn.text = if (isPlaying) "❚❚" else "▶"

        val isFav = RadioCommander.isCurrentItemFavorite(this)
        miniStarBtn.text = if (isFav) "★" else "☆"
        fullStarBtn.text = if (isFav) "★" else "☆"

        val artUrl = RadioCommander.currentArtworkUrl

        if (RadioCommander.isPodcastMode) {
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
            fullPrevBtn.text = "↺ 15"
            fullNextBtn.text = "30 ↻"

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
            fullSeekBar.progress = 1000
            fullModeBadgeTv.text = "● NA ŻYWO"
            fullPrevBtn.text = "⏮"
            fullNextBtn.text = "⏭"

            val qCount = RadioCommander.getAvailableQualitiesForCurrentRadio().size
            val qLabel = RadioCommander.getActiveStreamQualityLabel()
            fullQualityOrSpeedBtn.text = if (qCount > 1) "$qLabel ▾" else qLabel

            fullDescHeaderTv.text = "RAMÓWKA STACJI (EPG) // NA ANTENIE"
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
            fullDurationTv.text = "LIVE"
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
            if (RadioCommander.ttsMuted) Color.parseColor(COLOR_ACCENT_AMBER)
            else Color.parseColor(COLOR_TEXT_PRIMARY)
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
                val mark = if (kotlin.math.abs(RadioCommander.playbackSpeed - s) < 0.04f) "✓ " else "   "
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
        fullSleepBtn.text = if (remMs > 30_000L) {
            "⏱ ${(remMs / 60_000L).coerceAtLeast(1L)}m"
        } else {
            "⏱ Sen"
        }
    }

    private fun handleJoiLensClick() {
        if (!joiDrawerExpanded) {
            setJoiDrawerExpanded(true)
            startJoiListeningWithPermissionCheck()
            return
        }
        // Jeśli szufladka jest otwarta i Joi aktualnie słucha lub mówi -> wyłączamy i chowamy
        if (JoiAssistant.isListening || JoiAssistant.isSpeaking) {
            JoiAssistant.cancelActiveSession(this)
            setJoiDrawerExpanded(false)
        } else {
            // Jeśli szufladka była już otwarta, ale nasłuch wygasł -> od razu otwieramy mikrofon bez klikania „MÓW”!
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
        if (visible) syncAllPlayerAndHudViews()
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
    // NARZĘDZIA GRAFICZNE I CUSTOMOWE WIDOKI K-2049
    // =========================================================================

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun roundedShape(
        fillHex: String,
        strokeHex: String? = null,
        strokeWidthDp: Float = 0f,
        radiusDp: Float = 14f
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, radiusDp, resources.displayMetrics)
        setColor(Color.parseColor(fillHex))
        if (strokeHex != null && strokeWidthDp > 0f) {
            val sw = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, strokeWidthDp, resources.displayMetrics).toInt().coerceAtLeast(1)
            setStroke(sw, Color.parseColor(strokeHex))
        }
    }

    private fun ovalShape(fillHex: String): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.parseColor(fillHex))
    }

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
}

class K2049JoiLensButtonView(context: Context) : View(context) {
    private val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#00DCEB")
    }
    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FF9800")
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FF9800")
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0C1420")
    }

    private var pulseLevel: Float = 0f
    private var isActive: Boolean = false

    fun setActiveState(active: Boolean) {
        if (isActive != active) {
            isActive = active
            if (!active) pulseLevel = 0f
            postInvalidateOnAnimation()
        }
    }

    fun setActivityLevel(level: Float, active: Boolean) {
        pulseLevel = level.coerceIn(0f, 1f)
        isActive = active
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val minDim = minOf(width, height).toFloat()
        val rOuter = minDim * 0.45f

        canvas.drawCircle(cx, cy, rOuter, bgPaint)

        outerPaint.strokeWidth = minDim * 0.055f
        outerPaint.color = if (isActive) Color.parseColor("#00FFEA") else Color.parseColor("#00DCEB")
        canvas.drawCircle(cx, cy, rOuter, outerPaint)

        val boost = if (isActive) pulseLevel * minDim * 0.05f else 0f
        innerRingPaint.strokeWidth = minDim * 0.05f
        canvas.drawCircle(cx, cy, minDim * 0.27f + boost, innerRingPaint)

        canvas.drawCircle(cx, cy, minDim * 0.11f + boost * 0.4f, corePaint)
    }
}

class K2049VoightKampffWaveView(context: Context) : View(context) {
    private val wavePath = Path()
    private val bgRect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#070C14")
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#142234")
        strokeWidth = 1.5f
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = Color.parseColor("#00DCEB")
    }

    private var currentAmp: Float = 0.04f
    private var phaseRad: Double = 0.0
    private var isSpeakingMode: Boolean = false

    fun pushLevel(level: Float, speaking: Boolean) {
        currentAmp = (currentAmp * 0.45f + level.coerceIn(0.03f, 1.0f) * 0.55f)
        isSpeakingMode = speaking
        phaseRad += 0.55
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            linePaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                intArrayOf(
                    Color.parseColor("#00DCEB"),
                    Color.parseColor("#FF9800"),
                    Color.parseColor("#00DCEB")
                ),
                null,
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        bgRect.set(0f, 0f, w, h)
        val r = h * 0.28f
        canvas.drawRoundRect(bgRect, r, r, bgPaint)

        val midY = h * 0.5f
        canvas.drawLine(0f, midY, w, midY, gridPaint)

        wavePath.reset()
        val steps = 48
        val maxAmpPx = h * 0.40f * currentAmp
        val freq = if (isSpeakingMode) 3.4 else 2.4

        for (i in 0..steps) {
            val t = i.toFloat() / steps.toFloat()
            val x = t * w
            val envelope = sin(t * PI).toFloat()
            val y = midY + (sin(t * PI * 2.0 * freq + phaseRad).toFloat() * maxAmpPx * envelope)
            if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
        }
        canvas.drawPath(wavePath, linePaint)
    }
}
