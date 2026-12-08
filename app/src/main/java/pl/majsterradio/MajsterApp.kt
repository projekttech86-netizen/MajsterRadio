package pl.majsterradio

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// ============================================================================
// GŁÓWNA AKTYWNOŚĆ — CZYSTY STYL CRT K-2049 + HD OKŁADKI + PEŁNY ODTWARZACZ
// ============================================================================

class MainActivity : Activity() {

    private enum class MainTab { RADIO, PODCASTS, SEARCH }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newFixedThreadPool(4)

    private var activeTab: MainTab = MainTab.RADIO
    private var selectedRadioCat: String = "fav"
    private var selectedPodcastCat: String = "top_pl"

    private var openedPodcastShow: OnlinePodcastShow? = null
    private var openedShowEpisodes: List<EpisodeItem> = emptyList()
    private var isFullPlayerVisible: Boolean = false
    private var isJoiOverlayVisible: Boolean = false
    private var userScrubbingTimeline: Boolean = false
    private var loadGeneration: Int = 0

    // Główne kontenery i widoki
    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var categoryScroll: HorizontalScrollView
    private lateinit var categoryRow: LinearLayout
    private lateinit var searchInputWrap: LinearLayout
    private lateinit var searchEdit: EditText
    private lateinit var contentFrame: FrameLayout
    private lateinit var contentScroll: ScrollView
    private lateinit var contentListContainer: LinearLayout
    private lateinit var loadingSpinner: ProgressBar

    // Górny pasek + wysuwany na żądanie oscyloskop Joi
    private lateinit var bgGuardPill: TextView
    private lateinit var topJoiLensBtn: JoiHologramLensView
    private lateinit var joiOverlayCard: LinearLayout
    private lateinit var joiScopeView: VoightKampffWaveView
    private lateinit var joiStatusLabel: TextView
    private lateinit var joiPromptInput: EditText

    // Dolny Mini-Player z linią czasu (zamiast suwaka GAIN)
    private lateinit var miniPlayerCard: LinearLayout
    private lateinit var miniCoverView: ImageView
    private lateinit var miniTitleView: TextView
    private lateinit var miniSubtitleView: TextView
    private lateinit var miniFavBtn: TextView
    private lateinit var miniPlayBtn: PlayPauseCircleView
    private lateinit var miniTimelineBar: CrtMiniProgressView

    // Dolny pasek nawigacji
    private lateinit var navRadioTab: LinearLayout
    private lateinit var navPodcastTab: LinearLayout
    private lateinit var navSearchTab: LinearLayout

    // Pełnoekranowy odtwarzacz (Podcasty + Radio na żywo)
    private lateinit var fullPlayerOverlay: FrameLayout
    private lateinit var fullHeaderType: TextView
    private lateinit var fullHeaderChannel: TextView
    private lateinit var fullJoiLensBtn: JoiHologramLensView
    private lateinit var fullCoverView: ImageView
    private lateinit var fullTitleView: TextView
    private lateinit var fullSubView: TextView
    private lateinit var fullFavBtn: TextView
    private lateinit var fullSeekBar: SeekBar
    private lateinit var fullTimeLeft: TextView
    private lateinit var fullTimeCenter: TextView
    private lateinit var fullTimeRight: TextView
    private lateinit var fullSpeedOrLiveBtn: TextView
    private lateinit var fullPrevBtn: TextView
    private lateinit var fullPlayCircle: PlayPauseCircleView
    private lateinit var fullNextBtn: TextView
    private lateinit var fullSleepBtn: TextView
    private lateinit var fullDescHeader: TextView
    private lateinit var fullDescMeta: TextView
    private lateinit var fullDescBody: TextView

    private var lastRenderedArtworkKey: String = ""

    private val guardReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshGuardPillUi()
        }
    }

    private val timelineTicker = object : Runnable {
        override fun run() {
            refreshMiniAndFullPlayerState()
            if (isJoiOverlayVisible) {
                val activeSpeech = JoiBridge.isBusy()
                joiScopeView.setActiveEnergy(if (activeSpeech) 0.85f else 0.28f)
                val latestStatus = JoiBridge.readLastStatus()
                if (latestStatus.isNotBlank()) {
                    joiStatusLabel.text = latestStatus
                }
            }
            uiHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RadioCommander.init(this)
        HdCoverLoader.init(this)

        buildCompleteUi()

        RadioCommander.uiListener = {
            refreshMiniAndFullPlayerState()
        }

        val filter = IntentFilter("pl.majsterradio.VOICE_GUARD_CHANGED")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(guardReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(guardReceiver, filter)
        }

        switchMainTab(MainTab.RADIO)
    }

    override fun onResume() {
        super.onResume()
        refreshGuardPillUi()
        refreshMiniAndFullPlayerState()
        uiHandler.removeCallbacks(timelineTicker)
        uiHandler.post(timelineTicker)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(timelineTicker)
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(timelineTicker)
        if (RadioCommander.uiListener != null) {
            RadioCommander.uiListener = null
        }
        try {
            unregisterReceiver(guardReceiver)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            isJoiOverlayVisible -> hideJoiOverlay()
            isFullPlayerVisible -> closeFullPlayer()
            openedPodcastShow != null -> {
                openedPodcastShow = null
                loadPodcastCategory(selectedPodcastCat)
            }
            activeTab != MainTab.RADIO -> switchMainTab(MainTab.RADIO)
            else -> super.onBackPressed()
        }
    }

    // ========================================================================
    // BUDOWA PRZEJRZYSTEGO INTERFEJSU CRT / HD
    // ========================================================================

    private fun buildCompleteUi() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#060B0F"))
        }

        // Subtelne tło CRT (linie skanowania + delikatny deszcz noir)
        rootFrame.addView(
            CrtBackdropView(this),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 1. Czysty górny pasek
        mainColumn.addView(buildTopHeader())

        // 2. Ukryty domyślnie panel oscyloskopu Joi (pokazuje się po kliknięciu ikony Joi)
        joiOverlayCard = buildJoiCollapsibleHud()
        joiOverlayCard.visibility = View.GONE
        mainColumn.addView(joiOverlayCard)

        // 3. Pasek pigułek kategorii (jak w czystych aplikacjach streamingowych, w palecie CRT)
        categoryScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(12), dp(4), dp(12), dp(8))
            clipToPadding = false
        }
        categoryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        categoryScroll.addView(categoryRow)
        mainColumn.addView(categoryScroll)

        // 4. Pasek wyszukiwania (widoczny tylko w zakładce Szukaj)
        searchInputWrap = buildSearchBar()
        searchInputWrap.visibility = View.GONE
        mainColumn.addView(searchInputWrap)

        // 5. Główna przestrzeń katalogu / listy odcinków
        contentFrame = FrameLayout(this)
        contentScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(12), dp(2), dp(12), dp(18))
        }
        contentListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        contentScroll.addView(contentListContainer)
        contentFrame.addView(
            contentScroll,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        loadingSpinner = ProgressBar(this).apply {
            visibility = View.GONE
        }
        contentFrame.addView(
            loadingSpinner,
            FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER)
        )

        mainColumn.addView(
            contentFrame,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // 6. Dolne okienko aktualnie słuchanego radia/podcastu z linią czasu (zamiast GAIN)
        miniPlayerCard = buildMiniPlayerBar()
        mainColumn.addView(miniPlayerCard)

        // 7. Przejrzysty dolny pasek 3 zakładek (Radio / Podcasty / Szukaj)
        mainColumn.addView(buildBottomNavBar())

        rootFrame.addView(
            mainColumn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 8. Pełnoekranowy podgląd radia / podcastu z osią czasu i pełnym opisem
        fullPlayerOverlay = buildFullPlayerOverlay()
        fullPlayerOverlay.visibility = View.GONE
        rootFrame.addView(
            fullPlayerOverlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // Bezpieczne wcięcia ekranu (górny pasek statusu + dolne przyciski systemowe)
        rootFrame.setOnApplyWindowInsetsListener { _, insets ->
            val topInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.statusBars()).top
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop
            }
            val botInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            mainColumn.setPadding(0, topInset, 0, botInset)
            fullPlayerOverlay.setPadding(0, topInset, 0, botInset)
            insets
        }

        setContentView(rootFrame)
    }

    private fun buildTopHeader(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(14), dp(6))
        }

        val dot = View(this).apply {
            background = roundedShape("#FF8C00", dp(5), null, 0)
        }
        bar.addView(dot, LinearLayout.LayoutParams(dp(8), dp(18)).apply { rightMargin = dp(10) })

        val brandWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val title = TextView(this).apply {
            text = "K-2049"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        val sub = TextView(this).apply {
            text = "RADIO • PODCASTY • JOI AI"
            setTextColor(Color.parseColor("#4DD0E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.10f
        }
        brandWrap.addView(title)
        brandWrap.addView(sub)
        bar.addView(brandWrap, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Kompaktowy przełącznik nasłuchu w tle
        bgGuardPill = TextView(this).apply {
            setPadding(dp(11), dp(6), dp(11), dp(6))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setOnClickListener { toggleBackgroundGuard() }
        }
        bar.addView(
            bgGuardPill,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(10)
            }
        )

        // Autorska ikona soczewki Joi — kliknięcie otwiera oscyloskop i uruchamia mikrofon
        topJoiLensBtn = JoiHologramLensView(this).apply {
            contentDescription = "Joi Mów"
            setOnClickListener { onJoiIconPressed() }
        }
        bar.addView(topJoiLensBtn, LinearLayout.LayoutParams(dp(42), dp(42)))

        return bar
    }

    private fun buildJoiCollapsibleHud(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#0E151C", dp(16), "#FF8C00", dp(1))
            setPadding(dp(14), dp(10), dp(14), dp(12))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(dp(12), dp(2), dp(12), dp(8))
            layoutParams = lp
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "JOI // NASŁUCH GŁOSOWY"
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val speakAgainBtn = TextView(this).apply {
            text = "PONÓW"
            setTextColor(Color.parseColor("#4DD0E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { triggerJoiListeningNow() }
        }
        header.addView(speakAgainBtn)

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(10), dp(2), dp(4), dp(2))
            setOnClickListener { hideJoiOverlay() }
        }
        header.addView(closeBtn)
        card.addView(header)

        joiScopeView = VoightKampffWaveView(this)
        card.addView(
            joiScopeView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
        )

        joiStatusLabel = TextView(this).apply {
            text = "Słucham polecenia (np. stacja, podcast, przewiń o 5 minut, głośniej)..."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(joiStatusLabel)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        joiPromptInput = EditText(this).apply {
            hint = "Lub wpisz polecenie dla Joi..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = roundedShape("#090E13", dp(10), "#263340", dp(1))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnEditorActionListener { _, actionId, event ->
                val enter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE || enter) {
                    submitTextToJoi()
                    true
                } else {
                    false
                }
            }
        }
        inputRow.addView(joiPromptInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val sendBtn = TextView(this).apply {
            text = "WYŚLIJ"
            setTextColor(Color.parseColor("#080C10"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            background = roundedShape("#FF8C00", dp(10), null, 0)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setOnClickListener { submitTextToJoi() }
        }
        inputRow.addView(
            sendBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(8)
            }
        )
        card.addView(inputRow)

        return card
    }

    private fun buildSearchBar(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedShape("#101720", dp(14), "#293847", dp(1))
            setPadding(dp(14), dp(4), dp(10), dp(4))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(dp(12), dp(2), dp(12), dp(10))
            layoutParams = lp
        }

        val lensIcon = TextView(this).apply {
            text = "⌕"
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        }
        wrap.addView(lensIcon, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(8)
        })

        searchEdit = EditText(this).apply {
            hint = "Szukaj stacji radiowej lub podcastu..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            setPadding(0, dp(8), 0, dp(8))
            setOnEditorActionListener { _, actionId, event ->
                val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEARCH || isEnter) {
                    performCatalogSearch(text.toString())
                    hideKeyboard(this)
                    true
                } else {
                    false
                }
            }
        }
        wrap.addView(searchEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val goBtn = TextView(this).apply {
            text = "SZUKAJ"
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(8), dp(6))
            setOnClickListener {
                performCatalogSearch(searchEdit.text.toString())
                hideKeyboard(searchEdit)
            }
        }
        wrap.addView(goBtn)
        return wrap
    }

    // ========================================================================
    // MINI-ODTWARZACZ Z LINIĄ CZASU NA DOLE EKRANU (ZAMIAST SUWAKA GAIN)
    // ========================================================================

    private fun buildMiniPlayerBar(): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#121A23", dp(14), "#2B3A4A", dp(1))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(dp(10), dp(2), dp(10), dp(6))
            layoutParams = lp
            isClickable = true
            setOnClickListener { openFullPlayer() }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(7))
        }

        miniCoverView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedShape("#1A2430", dp(8), null, 0)
            clipToOutline = true
        }
        row.addView(miniCoverView, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
            rightMargin = dp(11)
        })

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        miniTitleView = TextView(this).apply {
            text = "Wybierz stację lub podcast"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        miniSubtitleView = TextView(this).apply {
            text = "Dotknij, aby otworzyć podgląd odtwarzacza"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(miniTitleView)
        textCol.addView(miniSubtitleView)
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        miniFavBtn = TextView(this).apply {
            text = "☆"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                val fav = RadioCommander.toggleCurrentFavorite(this@MainActivity)
                updateFavoriteStarIcons(fav)
                if (selectedRadioCat == "fav" && activeTab == MainTab.RADIO) {
                    loadRadioCategory("fav")
                } else if (selectedPodcastCat == "fav" && activeTab == MainTab.PODCASTS && openedPodcastShow == null) {
                    loadPodcastCategory("fav")
                }
            }
        }
        row.addView(miniFavBtn)

        miniPlayBtn = PlayPauseCircleView(this, filledWhite = false).apply {
            setOnClickListener {
                RadioCommander.togglePlayPause(this@MainActivity)
            }
        }
        row.addView(miniPlayBtn, LinearLayout.LayoutParams(dp(38), dp(38)).apply {
            leftMargin = dp(4)
        })

        outer.addView(row)

        // Linia czasu na dolnej krawędzi okienka odtwarzacza
        miniTimelineBar = CrtMiniProgressView(this)
        outer.addView(
            miniTimelineBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
                leftMargin = dp(10)
                rightMargin = dp(10)
                bottomMargin = dp(1)
            }
        )

        return outer
    }

    private fun buildBottomNavBar(): LinearLayout {
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(8))
        }

        navRadioTab = makeBottomNavItem("Radio") { switchMainTab(MainTab.RADIO) }
        navPodcastTab = makeBottomNavItem("Podcasty") { switchMainTab(MainTab.PODCASTS) }
        navSearchTab = makeBottomNavItem("Szukaj") { switchMainTab(MainTab.SEARCH) }

        nav.addView(navRadioTab, LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(6) })
        nav.addView(navPodcastTab, LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(6) })
        nav.addView(navSearchTab, LinearLayout.LayoutParams(0, dp(42), 1f))
        return nav
    }

    private fun makeBottomNavItem(label: String, onClick: () -> Unit): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener { onClick() }
        }
        val tv = TextView(this).apply {
            tag = "nav_label"
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.05f
        }
        box.addView(tv)
        return box
    }

    // ========================================================================
    // PEŁNOEKRANOWY PODGLĄD ODTWARZACZA (LINIA CZASU + OPIS DLA PODCASTU I RADIA)
    // ========================================================================

    private fun buildFullPlayerOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#080D12"))
            isClickable = true
            isFocusable = true
        }
        overlay.addView(
            CrtBackdropView(this),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Górny pasek pełnego ekranu: Zwiń (∨) | Nagłówek kanału | Ikona Joi
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(14), dp(8))
        }

        val collapseBtn = TextView(this).apply {
            text = "⌄"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(12), dp(4))
            setOnClickListener { closeFullPlayer() }
        }
        topBar.addView(collapseBtn)

        val centerHead = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        fullHeaderType = TextView(this).apply {
            text = "ODTWARZANIE"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.08f
            gravity = Gravity.CENTER
        }
        fullHeaderChannel = TextView(this).apply {
            text = "MajsterRadio"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        centerHead.addView(fullHeaderType)
        centerHead.addView(fullHeaderChannel)
        topBar.addView(centerHead, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        fullJoiLensBtn = JoiHologramLensView(this).apply {
            setOnClickListener {
                closeFullPlayer()
                onJoiIconPressed()
            }
        }
        topBar.addView(fullJoiLensBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
        col.addView(topBar)

        // Przewijane wnętrze: Duża okładka HD + Tytuł + Linia czasu + Sterowanie + Karta Opisu
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(22), dp(6), dp(22), dp(28))
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // Duża okładka HD (280dp)
        val artFrame = FrameLayout(this).apply {
            background = roundedShape("#111923", dp(18), "#263545", dp(1))
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        fullCoverView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        artFrame.addView(fullCoverView, FrameLayout.LayoutParams(dp(276), dp(276)))
        body.addView(
            artFrame,
            LinearLayout.LayoutParams(dp(280), dp(280)).apply {
                topMargin = dp(8)
                bottomMargin = dp(20)
            }
        )

        // Tytuł odcinka/stacji + podtytuł + przycisk Ulubione (+)
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        fullTitleView = TextView(this).apply {
            text = "Wybierz audycję"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        fullSubView = TextView(this).apply {
            text = "K-2049"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(4), 0, 0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        titleStack.addView(fullTitleView)
        titleStack.addView(fullSubView)
        titleRow.addView(titleStack, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        fullFavBtn = TextView(this).apply {
            text = "☆"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            background = roundedShape("#15202B", dp(22), "#334455", dp(1))
            setOnClickListener {
                val fav = RadioCommander.toggleCurrentFavorite(this@MainActivity)
                updateFavoriteStarIcons(fav)
            }
        }
        titleRow.addView(fullFavBtn, LinearLayout.LayoutParams(dp(42), dp(42)).apply {
            leftMargin = dp(12)
        })
        body.addView(
            titleRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Interaktywna Linia Czasu (SeekBar) + etykiety czasu
        fullSeekBar = SeekBar(this).apply {
            max = 1000
            progress = 0
            setPadding(0, dp(16), 0, dp(6))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && RadioCommander.isPodcastMode) {
                        val p = RadioCommander.player ?: return
                        val dur = getEffectivePodcastDurationMs(p.duration)
                        if (dur > 0L) {
                            val previewMs = (dur * progress) / 1000L
                            fullTimeLeft.text = formatClockTime(previewMs)
                        }
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    userScrubbingTimeline = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    userScrubbingTimeline = false
                    val prog = seekBar?.progress ?: return
                    val p = RadioCommander.player ?: return
                    if (RadioCommander.isPodcastMode) {
                        val dur = getEffectivePodcastDurationMs(p.duration)
                        if (dur > 0L) {
                            RadioCommander.seekToMs((dur * prog) / 1000L)
                        }
                    } else {
                        val buf = p.bufferedPosition
                        if (buf > 3000L) {
                            RadioCommander.seekToMs((buf * prog) / 1000L)
                        }
                    }
                }
            })
        }
        body.addView(
            fullSeekBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val timeLabelsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fullTimeLeft = TextView(this).apply {
            text = "0:00"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
        }
        fullTimeCenter = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            gravity = Gravity.CENTER
            setOnClickListener {
                if (!RadioCommander.isPodcastMode) {
                    RadioCommander.jumpToRadioLiveEdge()
                }
            }
        }
        fullTimeRight = TextView(this).apply {
            text = "LIVE"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END
            setOnClickListener {
                if (!RadioCommander.isPodcastMode) {
                    RadioCommander.jumpToRadioLiveEdge()
                }
            }
        }
        timeLabelsRow.addView(fullTimeLeft)
        timeLabelsRow.addView(fullTimeCenter, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeLabelsRow.addView(fullTimeRight)
        body.addView(
            timeLabelsRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Główny rząd przycisków transportu (1x | -15s / Poprz. | PLAY/PAUZA | +30s / Nast. | Wyłącznik czasowy)
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(18), 0, dp(22))
        }

        fullSpeedOrLiveBtn = makeTransportSideButton("1.0x") {
            if (RadioCommander.isPodcastMode) {
                cyclePodcastSpeed()
            } else {
                RadioCommander.jumpToRadioLiveEdge()
                Toast.makeText(this, "Przeskoczono do sygnału na żywo", Toast.LENGTH_SHORT).show()
            }
        }
        fullPrevBtn = makeTransportStepButton("↺ 15") {
            RadioCommander.prevStationOrSkip(this)
        }
        fullPlayCircle = PlayPauseCircleView(this, filledWhite = true).apply {
            setOnClickListener { RadioCommander.togglePlayPause(this@MainActivity) }
        }
        fullNextBtn = makeTransportStepButton("30 ↻") {
            RadioCommander.nextStationOrSkip(this)
        }
        fullSleepBtn = makeTransportSideButton("⏱ Wył.") {
            cycleSleepTimer()
        }

        controlsRow.addView(fullSpeedOrLiveBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        controlsRow.addView(fullPrevBtn, LinearLayout.LayoutParams(0, dp(48), 1.15f))
        controlsRow.addView(fullPlayCircle, LinearLayout.LayoutParams(dp(68), dp(68)).apply {
            leftMargin = dp(10)
            rightMargin = dp(10)
        })
        controlsRow.addView(fullNextBtn, LinearLayout.LayoutParams(0, dp(48), 1.15f))
        controlsRow.addView(fullSleepBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        body.addView(
            controlsRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Dolna karta pełnego opisu odcinka / informacji i historii utworów stacji radiowej
        val descCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#111922", dp(16), "#243342", dp(1))
            setPadding(dp(16), dp(14), dp(16), dp(18))
        }
        fullDescHeader = TextView(this).apply {
            text = "O AUDYCJI"
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        fullDescMeta = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#4DD0E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(8))
        }
        fullDescBody = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#D8E2EC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.32f)
        }
        descCard.addView(fullDescHeader)
        descCard.addView(fullDescMeta)
        descCard.addView(fullDescBody)
        body.addView(
            descCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        scroll.addView(body)
        col.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        overlay.addView(
            col,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        return overlay
    }

    private fun makeTransportSideButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
        }
    }

    private fun makeTransportStepButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
        }
    }

    // ========================================================================
    // NAWIGACJA PO ZAKŁADKACH I PRZEJRZYSTYCH KATEGORIACH
    // ========================================================================

    private fun switchMainTab(tab: MainTab) {
        activeTab = tab
        openedPodcastShow = null

        styleBottomTab(navRadioTab, tab == MainTab.RADIO)
        styleBottomTab(navPodcastTab, tab == MainTab.PODCASTS)
        styleBottomTab(navSearchTab, tab == MainTab.SEARCH)

        when (tab) {
            MainTab.RADIO -> {
                categoryScroll.visibility = View.VISIBLE
                searchInputWrap.visibility = View.GONE
                renderCategoryPills(OnlineCatalogRepository.radioCategories, selectedRadioCat) { catId ->
                    selectedRadioCat = catId
                    loadRadioCategory(catId)
                }
                loadRadioCategory(selectedRadioCat)
            }
            MainTab.PODCASTS -> {
                categoryScroll.visibility = View.VISIBLE
                searchInputWrap.visibility = View.GONE
                renderCategoryPills(OnlineCatalogRepository.podcastCategories, selectedPodcastCat) { catId ->
                    selectedPodcastCat = catId
                    openedPodcastShow = null
                    loadPodcastCategory(catId)
                }
                loadPodcastCategory(selectedPodcastCat)
            }
            MainTab.SEARCH -> {
                categoryScroll.visibility = View.GONE
                searchInputWrap.visibility = View.VISIBLE
                val currentQ = searchEdit.text?.toString()?.trim().orEmpty()
                if (currentQ.isNotBlank()) {
                    performCatalogSearch(currentQ)
                } else {
                    renderSearchWelcomeHint()
                }
            }
        }
    }

    private fun styleBottomTab(tabBox: LinearLayout, selected: Boolean) {
        tabBox.background = if (selected) {
            roundedShape("#1A2430", dp(12), "#FF8C00", dp(1))
        } else {
            roundedShape("#0C1218", dp(12), "#1D2935", dp(1))
        }
        val tv = tabBox.findViewWithTag<TextView>("nav_label")
        tv?.setTextColor(if (selected) Color.WHITE else Color.parseColor("#8A9BA8"))
    }

    private fun renderCategoryPills(
        categories: List<CatalogCategoryDef>,
        selectedId: String,
        onSelect: (String) -> Unit
    ) {
        categoryRow.removeAllViews()
        for (cat in categories) {
            val active = cat.id == selectedId
            val pill = TextView(this).apply {
                text = cat.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create(Typeface.SANS_SERIF, if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (active) Color.parseColor("#080C10") else Color.parseColor("#E2E8F0"))
                background = if (active) {
                    roundedShape("#FF8C00", dp(18), null, 0)
                } else {
                    roundedShape("#141D26", dp(18), "#263544", dp(1))
                }
                setPadding(dp(15), dp(7), dp(15), dp(7))
                setOnClickListener {
                    renderCategoryPills(categories, cat.id, onSelect)
                    onSelect(cat.id)
                }
            }
            categoryRow.addView(
                pill,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(8)
                }
            )
        }
    }

    // ========================================================================
    // WIDOKI RADIA (SIATKA KAFELKÓW Z LOGOTYPAMI HD — JAK NA ZRZUCIE WZORCOWYM)
    // ========================================================================

    private fun loadRadioCategory(catId: String) {
        val gen = ++loadGeneration
        loadingSpinner.visibility = View.VISIBLE
        contentListContainer.removeAllViews()

        bgExecutor.execute {
            val stations = OnlineCatalogRepository.getRadiosForCategory(this, catId)
            uiHandler.post {
                if (gen != loadGeneration || activeTab != MainTab.RADIO) return@post
                loadingSpinner.visibility = View.GONE
                renderRadioGrid(stations)
                contentScroll.scrollTo(0, 0)
            }
        }
    }

    private fun renderRadioGrid(stations: List<OnlineRadioStation>) {
        contentListContainer.removeAllViews()
        if (stations.isEmpty()) {
            contentListContainer.addView(makeEmptyStateLabel("Brak stacji w tej zakładce."))
            return
        }

        var idx = 0
        while (idx < stations.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val leftStation = stations.get(idx)
            row.addView(
                buildCompactRadioTile(leftStation),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(5)
                    bottomMargin = dp(10)
                }
            )
            val rightStation = stations.getOrNull(idx + 1)
            if (rightStation != null) {
                row.addView(
                    buildCompactRadioTile(rightStation),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(5)
                        bottomMargin = dp(10)
                    }
                )
            } else {
                row.addView(
                    View(this),
                    LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(5) }
                )
            }
            contentListContainer.addView(row)
            idx += 2
        }
    }

    private fun buildCompactRadioTile(station: OnlineRadioStation): LinearLayout {
        val isActive = !RadioCommander.isPodcastMode &&
            RadioCommander.currentTitle.equals(station.name, ignoreCase = true)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedShape(
                fillHex = "#111821",
                radiusPx = dp(12),
                strokeHex = if (isActive) "#FF8C00" else "#202D3A",
                strokePx = dp(1)
            )
            setPadding(dp(8), dp(8), dp(10), dp(8))
            setOnClickListener {
                RadioCommander.playOnlineStation(this@MainActivity, station)
            }
            setOnLongClickListener {
                val fav = FavoritesAndRecentsStore.toggleFavoriteRadio(this@MainActivity, station)
                val msg = if (fav) "Dodano do Ulubionych: ${station.name}" else "Usunięto z Ulubionych: ${station.name}"
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                if (selectedRadioCat == "fav" && activeTab == MainTab.RADIO) {
                    loadRadioCategory("fav")
                }
                true
            }
        }

        val logoImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        HdCoverLoader.loadInto(
            imageView = logoImg,
            imageUrl = station.faviconUrl,
            fallbackTitle = station.name,
            isPodcast = false,
            targetPx = dp(52)
        )
        card.addView(logoImg, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
            rightMargin = dp(10)
        })

        val textWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val nameTv = TextView(this).apply {
            text = station.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = TextView(this).apply {
            text = station.genreLabel.ifBlank { station.subtitle }
            setTextColor(Color.parseColor("#8A9BA8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        textWrap.addView(nameTv)
        textWrap.addView(subTv)
        card.addView(textWrap, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        return card
    }

    // ========================================================================
    // WIDOKI PODCASTÓW (KATALOG HD + KANAŁ Z OPISAMI ODCINKÓW JAK NA ZRZUCIE 2)
    // ========================================================================

    private fun loadPodcastCategory(catId: String) {
        val gen = ++loadGeneration
        loadingSpinner.visibility = View.VISIBLE
        contentListContainer.removeAllViews()

        if (catId == "recent") {
            val recent = PodcastHistoryStore.getRecentList(this, 30)
            loadingSpinner.visibility = View.GONE
            renderRecentEpisodesDirect(recent)
            contentScroll.scrollTo(0, 0)
            return
        }

        bgExecutor.execute {
            val shows = OnlineCatalogRepository.getPodcastsForCategory(this, catId)
            uiHandler.post {
                if (gen != loadGeneration || activeTab != MainTab.PODCASTS || openedPodcastShow != null) return@post
                loadingSpinner.visibility = View.GONE
                renderPodcastShowGrid(shows)
                contentScroll.scrollTo(0, 0)
            }
        }
    }

    private fun renderPodcastShowGrid(shows: List<OnlinePodcastShow>) {
        contentListContainer.removeAllViews()
        if (shows.isEmpty()) {
            contentListContainer.addView(makeEmptyStateLabel("Brak podcastów w tej zakładce."))
            return
        }

        var idx = 0
        while (idx < shows.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val leftShow = shows.get(idx)
            row.addView(
                buildPodcastShowCard(leftShow),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(6)
                    bottomMargin = dp(12)
                }
            )
            val rightShow = shows.getOrNull(idx + 1)
            if (rightShow != null) {
                row.addView(
                    buildPodcastShowCard(rightShow),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(6)
                        bottomMargin = dp(12)
                    }
                )
            } else {
                row.addView(
                    View(this),
                    LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(6) }
                )
            }
            contentListContainer.addView(row)
            idx += 2
        }
    }

    private fun buildPodcastShowCard(show: OnlinePodcastShow): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#111821", dp(14), "#202D3A", dp(1))
            setPadding(dp(10), dp(10), dp(10), dp(12))
            setOnClickListener { openPodcastChannelDetail(show) }
        }

        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            adjustViewBounds = true
        }
        val artSide = (resources.displayMetrics.widthPixels / 2) - dp(34)
        HdCoverLoader.loadInto(
            imageView = cover,
            imageUrl = show.artworkUrlHd,
            fallbackTitle = show.name,
            isPodcast = true,
            targetPx = max(artSide, dp(140))
        )
        card.addView(cover, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, artSide))

        val titleTv = TextView(this).apply {
            text = show.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(8), 0, dp(2))
        }
        val authorTv = TextView(this).apply {
            text = show.primaryGenre.ifBlank { show.artist }
            setTextColor(Color.parseColor("#8A9BA8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(titleTv)
        card.addView(authorTv)
        return card
    }

    private fun openPodcastChannelDetail(show: OnlinePodcastShow) {
        openedPodcastShow = show
        val gen = ++loadGeneration
        contentListContainer.removeAllViews()
        contentListContainer.addView(buildChannelDetailHeader(show))
        loadingSpinner.visibility = View.VISIBLE
        contentScroll.scrollTo(0, 0)

        bgExecutor.execute {
            val episodes = RadioCommander.fetchPodcastEpisodesByFeed(
                podcastName = show.name,
                rssUrls = if (show.feedUrl.isNotBlank()) listOf(show.feedUrl) else emptyList(),
                itunesQuery = show.name,
                fallbackArtworkUrl = show.artworkUrlHd
            )
            uiHandler.post {
                if (gen != loadGeneration || openedPodcastShow?.id != show.id) return@post
                loadingSpinner.visibility = View.GONE
                openedShowEpisodes = episodes
                if (episodes.isEmpty()) {
                    contentListContainer.addView(makeEmptyStateLabel("Nie udało się pobrać listy odcinków RSS."))
                } else {
                    val countHeader = TextView(this).apply {
                        text = "Wszystkie odcinki • Od najnowszych (${episodes.size})"
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                        setPadding(dp(4), dp(12), dp(4), dp(8))
                    }
                    contentListContainer.addView(countHeader)
                    for (ep in episodes) {
                        contentListContainer.addView(buildRichEpisodeCard(ep, show))
                    }
                }
            }
        }
    }

    private fun buildChannelDetailHeader(show: OnlinePodcastShow): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#101720", dp(16), "#233240", dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }

        // Pasek powrotu
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val backBtn = TextView(this).apply {
            text = "← Wróć"
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(4), dp(4), dp(14), dp(4))
            setOnClickListener {
                openedPodcastShow = null
                loadPodcastCategory(selectedPodcastCat)
            }
        }
        topRow.addView(backBtn)

        val spacer = View(this)
        topRow.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))

        val followBtn = TextView(this).apply {
            val updateFollowLabel = { isFav: Boolean ->
                text = if (isFav) "★ Obserwujesz" else "Obserwuj"
                setTextColor(if (isFav) Color.parseColor("#080C10") else Color.WHITE)
                background = if (isFav) {
                    roundedShape("#FF8C00", dp(18), null, 0)
                } else {
                    roundedShape("#18222E", dp(18), "#475569", dp(1))
                }
            }
            updateFollowLabel(FavoritesAndRecentsStore.isFavoritePodcast(this@MainActivity, show.name))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(16), dp(7), dp(16), dp(7))
            setOnClickListener {
                val nowFav = FavoritesAndRecentsStore.toggleFavoritePodcast(this@MainActivity, show)
                updateFollowLabel(nowFav)
            }
        }
        topRow.addView(followBtn)
        box.addView(topRow)

        // Okładka HD kanału + nazwa i autor
        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        HdCoverLoader.loadInto(cover, show.artworkUrlHd, show.name, isPodcast = true, targetPx = dp(84))
        infoRow.addView(cover, LinearLayout.LayoutParams(dp(78), dp(78)).apply { rightMargin = dp(14) })

        val metaCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = show.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val artistTv = TextView(this).apply {
            text = show.artist
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(3), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        metaCol.addView(titleTv)
        metaCol.addView(artistTv)
        infoRow.addView(metaCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(infoRow)

        return box
    }

    // Karta odcinka wzorowana 1:1 na przesłanym zrzucie (miniatura + tytuł + krótki opis + czas + okrągły Play)
    private fun buildRichEpisodeCard(ep: EpisodeItem, show: OnlinePodcastShow?): LinearLayout {
        val isCurrentEp = RadioCommander.isPodcastMode && RadioCommander.currentEpisode?.audioUrl == ep.audioUrl
        val saved = PodcastHistoryStore.getProgressForUrl(this, ep.audioUrl)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape(
                fillHex = "#0F161E",
                radiusPx = dp(14),
                strokeHex = if (isCurrentEp) "#FF8C00" else "#1D2A36",
                strokePx = dp(1)
            )
            setPadding(dp(12), dp(12), dp(12), dp(12))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(10)
            layoutParams = lp
            setOnClickListener {
                RadioCommander.playPodcastEpisode(this@MainActivity, null, ep, podcastShow = show)
                openFullPlayer()
            }
        }

        // Wiersz górny: Miniatura HD odcinka + Tytuł odcinka
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        val bestArt = ep.imageUrl.ifBlank { show?.artworkUrlHd.orEmpty() }
        HdCoverLoader.loadInto(thumb, bestArt, ep.podcastName, isPodcast = true, targetPx = dp(68))
        topRow.addView(thumb, LinearLayout.LayoutParams(dp(64), dp(64)).apply { rightMargin = dp(12) })

        val titleTv = TextView(this).apply {
            text = ep.title
            setTextColor(if (isCurrentEp) Color.parseColor("#FF8C00") else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        topRow.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(topRow)

        // Środek: Krótki opis odcinka (2–3 czytelne linie)
        val snippet = ep.shortDescription.ifBlank { ep.description }
        if (snippet.isNotBlank()) {
            val descTv = TextView(this).apply {
                text = snippet
                setTextColor(Color.parseColor("#9FB0C0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.2f)
                setPadding(0, dp(8), 0, dp(4))
            }
            card.addView(descTv)
        }

        // Dolny wiersz: Data • Czas trwania (+ postęp wznowienia) | Okrągły przycisk Play
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }

        val metaText = buildString {
            if (ep.pubDate.isNotBlank()) append(ep.pubDate)
            if (ep.durationLabel.isNotBlank()) {
                if (isNotEmpty()) append(" • ")
                append(ep.durationLabel)
            }
            if (saved != null && saved.positionMs > 5_000L) {
                if (isNotEmpty()) append(" • ")
                append("Wznów od ")
                append(formatDurationPolish(saved.positionMs / 1000L))
            }
        }
        val metaTv = TextView(this).apply {
            text = metaText.ifBlank { ep.podcastName }
            setTextColor(if (saved != null && saved.positionMs > 5_000L) Color.parseColor("#4DD0E1") else Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        bottomRow.addView(metaTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val playBtn = PlayPauseCircleView(this, filledWhite = true).apply {
            setPlayingState(isCurrentEp && RadioCommander.isPlaying)
            setOnClickListener {
                if (isCurrentEp) {
                    RadioCommander.togglePlayPause(this@MainActivity)
                } else {
                    RadioCommander.playPodcastEpisode(this@MainActivity, null, ep, podcastShow = show)
                }
            }
        }
        bottomRow.addView(playBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply {
            leftMargin = dp(10)
        })
        card.addView(bottomRow)

        // Cienki pasek postępu pod odcinkiem, jeśli był już słuchany
        if (saved != null && saved.durationMs > 0L && saved.positionMs > 5_000L) {
            val frac = (saved.positionMs.toFloat() / saved.durationMs.toFloat()).coerceIn(0.02f, 1f)
            val bar = CrtMiniProgressView(this).apply {
                setProgressFraction(frac, isLiveRadio = false)
            }
            card.addView(
                bar,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
                    topMargin = dp(8)
                }
            )
        }

        return card
    }

    private fun renderRecentEpisodesDirect(recent: List<SavedProgress>) {
        contentListContainer.removeAllViews()
        if (recent.isEmpty()) {
            contentListContainer.addView(makeEmptyStateLabel("Brak ostatnio słuchanych odcinków."))
            return
        }
        for (prog in recent) {
            val ep = EpisodeItem(
                title = prog.episodeTitle,
                audioUrl = prog.audioUrl,
                pubDate = prog.pubDate,
                pubEpochMs = prog.updatedAtMs,
                podcastName = prog.podcastName,
                description = prog.description,
                shortDescription = prog.description,
                durationSec = prog.durationMs / 1000L,
                durationLabel = formatDurationPolish(prog.durationMs / 1000L),
                imageUrl = prog.imageUrl
            )
            contentListContainer.addView(buildRichEpisodeCard(ep, null))
        }
    }

    // ========================================================================
    // WYSZUKIWARKA GLOBALNA (STACJE RADIOWE + PODCASTY)
    // ========================================================================

    private fun renderSearchWelcomeHint() {
        contentListContainer.removeAllViews()
        contentListContainer.addView(
            makeEmptyStateLabel("Wpisz nazwę stacji radiowej, podcastu, temat lub miasto i naciśnij SZUKAJ.")
        )
    }

    private fun performCatalogSearch(rawQuery: String) {
        val q = rawQuery.trim()
        if (q.isBlank()) return
        val gen = ++loadGeneration
        loadingSpinner.visibility = View.VISIBLE
        contentListContainer.removeAllViews()

        bgExecutor.execute {
            val radios = OnlineCatalogRepository.searchRadiosOnline(q, limit = 16)
            val podcasts = OnlineCatalogRepository.searchPodcastsOnline(q, limit = 16)
            uiHandler.post {
                if (gen != loadGeneration || activeTab != MainTab.SEARCH) return@post
                loadingSpinner.visibility = View.GONE
                contentListContainer.removeAllViews()

                if (radios.isEmpty() && podcasts.isEmpty()) {
                    contentListContainer.addView(makeEmptyStateLabel("Brak wyników dla: „$q”"))
                    return@post
                }

                if (podcasts.isNotEmpty()) {
                    contentListContainer.addView(makeSectionHeader("PODCASTY (${podcasts.size})"))
                    var pIdx = 0
                    while (pIdx < podcasts.size) {
                        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                        val left = podcasts.get(pIdx)
                        row.addView(
                            buildPodcastShowCard(left),
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                rightMargin = dp(6)
                                bottomMargin = dp(10)
                            }
                        )
                        val right = podcasts.getOrNull(pIdx + 1)
                        if (right != null) {
                            row.addView(
                                buildPodcastShowCard(right),
                                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    leftMargin = dp(6)
                                    bottomMargin = dp(10)
                                }
                            )
                        } else {
                            row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(6) })
                        }
                        contentListContainer.addView(row)
                        pIdx += 2
                    }
                }

                if (radios.isNotEmpty()) {
                    contentListContainer.addView(makeSectionHeader("STACJE RADIOWE (${radios.size})"))
                    var rIdx = 0
                    while (rIdx < radios.size) {
                        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                        val left = radios.get(rIdx)
                        row.addView(
                            buildCompactRadioTile(left),
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                rightMargin = dp(5)
                                bottomMargin = dp(10)
                            }
                        )
                        val right = radios.getOrNull(rIdx + 1)
                        if (right != null) {
                            row.addView(
                                buildCompactRadioTile(right),
                                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    leftMargin = dp(5)
                                    bottomMargin = dp(10)
                                }
                            )
                        } else {
                            row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(5) })
                        }
                        contentListContainer.addView(row)
                        rIdx += 2
                    }
                }
                contentScroll.scrollTo(0, 0)
            }
        }
    }

    // ========================================================================
    // AKTUALIZACJA STANU MINI-PLAYERA, OSI CZASU I PEŁNEGO EKRANU
    // ========================================================================

    private fun openFullPlayer() {
        isFullPlayerVisible = true
        fullPlayerOverlay.visibility = View.VISIBLE
        refreshMiniAndFullPlayerState()
    }

    private fun closeFullPlayer() {
        isFullPlayerVisible = false
        fullPlayerOverlay.visibility = View.GONE
    }

    private fun refreshMiniAndFullPlayerState() {
        val playing = RadioCommander.isPlaying
        val podMode = RadioCommander.isPodcastMode
        val title = RadioCommander.currentTitle
        val subtitle = RadioCommander.currentSubtitle
        val liveTrack = RadioCommander.currentLiveStreamTitle
        val p = RadioCommander.player

        miniPlayBtn.setPlayingState(playing)
        fullPlayCircle.setPlayingState(playing)
        miniTitleView.text = title

        val fav = RadioCommander.isCurrentFavorite(this)
        updateFavoriteStarIcons(fav)

        // Obliczanie pozycji i czasu na osi czasu (dla Podcastów i dla Radia na żywo)
        var progressFraction = 0f
        if (podMode) {
            val posMs = p?.currentPosition?.coerceAtLeast(0L) ?: 0L
            val durMs = getEffectivePodcastDurationMs(p?.duration ?: 0L)
            progressFraction = if (durMs > 0L) (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else 0f

            val timePart = if (durMs > 0L) {
                "${formatClockTime(posMs)} / ${formatClockTime(durMs)}"
            } else {
                formatClockTime(posMs)
            }
            miniSubtitleView.text = "$subtitle • $timePart"
            miniTimelineBar.setProgressFraction(progressFraction, isLiveRadio = false)

            if (isFullPlayerVisible) {
                fullHeaderType.text = "ODTWARZANIE Z PODCASTU"
                fullHeaderChannel.text = subtitle
                fullTitleView.text = title
                fullSubView.text = subtitle

                if (!userScrubbingTimeline) {
                    fullSeekBar.progress = (progressFraction * 1000f).toInt().coerceIn(0, 1000)
                    fullTimeLeft.text = formatClockTime(posMs)
                }
                fullTimeCenter.text = RadioCommander.currentEpisode?.pubDate.orEmpty()
                fullTimeRight.text = if (durMs > 0L) formatClockTime(durMs) else "--:--"

                val spd = RadioCommander.getPlaybackSpeed()
                fullSpeedOrLiveBtn.text = String.format(Locale.US, "%.2fx", spd).replace(".00x", "x").replace("0x", "x")
                fullPrevBtn.text = "↺ 15"
                fullNextBtn.text = "30 ↻"

                fullDescHeader.text = "OPIS ODCINKA"
                val ep = RadioCommander.currentEpisode
                fullDescMeta.text = buildString {
                    if (!ep?.pubDate.isNullOrBlank()) append(ep?.pubDate)
                    if (!ep?.durationLabel.isNullOrBlank()) {
                        if (isNotEmpty()) append(" • ")
                        append(ep?.durationLabel)
                    }
                }
                val bodyTxt = RadioCommander.currentDescription.ifBlank {
                    "Brak dodatkowego opisu w kanale RSS dla tego odcinka."
                }
                if (fullDescBody.text.toString() != bodyTxt) {
                    fullDescBody.text = bodyTxt
                }
            }
        } else {
            val sessionElapsedSec = if (RadioCommander.radioSessionStartedAtMs > 0L) {
                max(0L, (System.currentTimeMillis() - RadioCommander.radioSessionStartedAtMs) / 1000L)
            } else 0L
            val liveSubtitle = if (liveTrack.isNotBlank()) {
                "♪ $liveTrack"
            } else {
                "$subtitle • NA ŻYWO"
            }
            miniSubtitleView.text = liveSubtitle
            miniTimelineBar.setProgressFraction(if (playing) 1f else 0.25f, isLiveRadio = true)

            if (isFullPlayerVisible) {
                fullHeaderType.text = "TRANSMISJA NA ŻYWO"
                fullHeaderChannel.text = RadioCommander.currentRadioGenre.ifBlank { "Radio Internetowe" }
                fullTitleView.text = title
                fullSubView.text = if (liveTrack.isNotBlank()) "Teraz grane: $liveTrack" else subtitle

                val posMs = p?.currentPosition?.coerceAtLeast(0L) ?: 0L
                val bufMs = p?.bufferedPosition?.coerceAtLeast(posMs) ?: posMs
                if (!userScrubbingTimeline) {
                    val liveRatio = if (bufMs > 2000L) (posMs.toFloat() / bufMs.toFloat()).coerceIn(0f, 1f) else 1f
                    fullSeekBar.progress = (liveRatio * 1000f).toInt()
                }
                fullTimeLeft.text = formatClockTime(sessionElapsedSec * 1000L)
                fullTimeCenter.text = "${RadioCommander.currentStreamBitrateKbps} kbps"
                fullTimeRight.text = "● NA ŻYWO"

                fullSpeedOrLiveBtn.text = "● LIVE"
                fullPrevBtn.text = "⏮ Stacja"
                fullNextBtn.text = "Stacja ⏭"

                fullDescHeader.text = "NA ANTENIE // O STACJI"
                fullDescMeta.text = "${RadioCommander.currentRadioGenre} • Strumień ${RadioCommander.currentStreamBitrateKbps} kbps"

                val recentTracks = RadioCommander.getRecentRadioTracks()
                val radioBody = buildString {
                    if (liveTrack.isNotBlank()) {
                        append("Teraz na antenie:\n")
                        append(liveTrack)
                        append("\n\n")
                    }
                    if (recentTracks.size > 1) {
                        append("Ostatnio grane utwory:\n")
                        for (t in recentTracks.drop(1)) {
                            append("• ")
                            append(t)
                            append("\n")
                        }
                        append("\n")
                    }
                    append(RadioCommander.currentDescription)
                }.trim()
                if (fullDescBody.text.toString() != radioBody) {
                    fullDescBody.text = radioBody
                }
            }
        }

        // Wyłącznik czasowy
        val sleepRem = RadioCommander.getSleepTimerRemainingSec()
        if (isFullPlayerVisible) {
            fullSleepBtn.text = if (sleepRem > 0L) {
                "⏱ ${(sleepRem / 60L) + 1L}m"
            } else {
                "⏱ Sen"
            }
        }

        // Odświeżenie okładki HD tylko przy zmianie audycji
        val artKey = "$podMode|$title|${RadioCommander.currentArtworkUrl}"
        if (artKey != lastRenderedArtworkKey) {
            lastRenderedArtworkKey = artKey
            HdCoverLoader.loadInto(
                imageView = miniCoverView,
                imageUrl = RadioCommander.currentArtworkUrl,
                fallbackTitle = if (podMode) subtitle else title,
                isPodcast = podMode,
                targetPx = dp(56)
            )
            HdCoverLoader.loadInto(
                imageView = fullCoverView,
                imageUrl = RadioCommander.currentArtworkUrl,
                fallbackTitle = if (podMode) subtitle else title,
                isPodcast = podMode,
                targetPx = dp(300)
            )
        }
    }

    private fun updateFavoriteStarIcons(isFav: Boolean) {
        miniFavBtn.text = if (isFav) "★" else "☆"
        miniFavBtn.setTextColor(if (isFav) Color.parseColor("#FF8C00") else Color.parseColor("#94A3B8"))
        if (::fullFavBtn.isInitialized) {
            fullFavBtn.text = if (isFav) "★" else "+"
            fullFavBtn.setTextColor(if (isFav) Color.parseColor("#FF8C00") else Color.WHITE)
        }
    }

    private fun cyclePodcastSpeed() {
        val current = RadioCommander.getPlaybackSpeed()
        val next = when {
            current < 1.0f -> 1.0f
            current < 1.20f -> 1.25f
            current < 1.45f -> 1.5f
            current < 1.70f -> 1.75f
            current < 1.95f -> 2.0f
            else -> 0.85f
        }
        RadioCommander.setPlaybackSpeed(next)
        refreshMiniAndFullPlayerState()
    }

    private fun cycleSleepTimer() {
        val rem = RadioCommander.getSleepTimerRemainingSec()
        val nextMin = when {
            rem <= 0L -> 15
            rem <= 15L * 60L -> 30
            rem <= 30L * 60L -> 45
            rem <= 45L * 60L -> 60
            else -> 0
        }
        RadioCommander.setSleepTimerMinutes(nextMin)
        val msg = if (nextMin == 0) "Wyłącznik czasowy wyłączony" else "Wyłącznik czasowy: $nextMin min"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        refreshMiniAndFullPlayerState()
    }

    private fun getEffectivePodcastDurationMs(playerDurationMs: Long): Long {
        if (playerDurationMs > 0L && playerDurationMs < 24L * 3600_000L) {
            return playerDurationMs
        }
        val epSec = RadioCommander.currentEpisode?.durationSec ?: 0L
        return if (epSec > 0L) epSec * 1000L else 0L
    }

    // ========================================================================
    // OBSŁUGA JOI — IKONA SOCZEWKI ORAZ UKRYTY NA CO DZIEŃ OSCYLOSKOP
    // ========================================================================

    private fun onJoiIconPressed() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2049)
            return
        }
        if (!isJoiOverlayVisible) {
            isJoiOverlayVisible = true
            joiOverlayCard.visibility = View.VISIBLE
            topJoiLensBtn.setListeningPulse(true)
            triggerJoiListeningNow()
        } else {
            hideJoiOverlay()
        }
    }

    private fun triggerJoiListeningNow() {
        joiStatusLabel.text = "Joi słucha... Powiedz stację, podcast lub komendę"
        joiScopeView.setActiveEnergy(0.85f)
        JoiBridge.startVoiceListen(this)
    }

    private fun hideJoiOverlay() {
        isJoiOverlayVisible = false
        joiOverlayCard.visibility = View.GONE
        topJoiLensBtn.setListeningPulse(false)
        hideKeyboard(joiPromptInput)
    }

    private fun submitTextToJoi() {
        val cmd = joiPromptInput.text?.toString()?.trim().orEmpty()
        if (cmd.isBlank()) return
        joiPromptInput.setText("")
        hideKeyboard(joiPromptInput)
        joiStatusLabel.text = "Przetwarzam: „$cmd”..."
        val handledByJoi = JoiBridge.sendTextCommand(this, cmd)
        if (!handledByJoi) {
            handleFallbackTextCommand(cmd)
        }
    }

    private fun handleFallbackTextCommand(cmd: String) {
        val low = cmd.lowercase(Locale.getDefault())
        when {
            low.contains("głośniej") || low.contains("glosniej") -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                joiStatusLabel.text = "Zwiększono głośność."
            }
            low.contains("ciszej") -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                joiStatusLabel.text = "Zmniejszono głośność."
            }
            low.contains("pauza") || low.contains("zatrzymaj") || low == "stop" -> {
                RadioCommander.pause()
                joiStatusLabel.text = "Zatrzymano odtwarzanie."
            }
            low.contains("wznów") || low.contains("wznow") || low == "graj" -> {
                RadioCommander.play(this)
                joiStatusLabel.text = "Wznowiono odtwarzanie."
            }
            else -> {
                RadioCommander.playOnlineRadioByQuery(this, cmd) { ok, matched ->
                    uiHandler.post {
                        joiStatusLabel.text = if (ok) "Włączam: $matched" else "Nie znaleziono: $cmd"
                    }
                }
            }
        }
    }

    private fun toggleBackgroundGuard() {
        if (VoiceGuardService.isRunning) {
            VoiceGuardService.stop(this)
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2050)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2051)
            }
            VoiceGuardService.start(this)
        }
        uiHandler.postDelayed({ refreshGuardPillUi() }, 200L)
    }

    private fun refreshGuardPillUi() {
        if (!::bgGuardPill.isInitialized) return
        val on = VoiceGuardService.isRunning
        bgGuardPill.text = if (on) "● TŁO AKTYWNE" else "○ TŁO"
        bgGuardPill.setTextColor(if (on) Color.parseColor("#4DD0E1") else Color.parseColor("#94A3B8"))
        bgGuardPill.background = roundedShape(
            fillHex = if (on) "#10252E" else "#101720",
            radiusPx = dp(16),
            strokeHex = if (on) "#4DD0E1" else "#263544",
            strokePx = dp(1)
        )
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults.get(0) == PackageManager.PERMISSION_GRANTED
        if (requestCode == 2049 && granted) {
            onJoiIconPressed()
        } else if (requestCode == 2050 && granted) {
            VoiceGuardService.start(this)
            uiHandler.postDelayed({ refreshGuardPillUi() }, 250L)
        }
    }

    // ========================================================================
    // POMOCNIKI FORMATOWANIA I KSZTAŁTÓW
    // ========================================================================

    private fun makeSectionHeader(title: String): TextView {
        return TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(4), dp(10), dp(4), dp(8))
        }
    }

    private fun makeEmptyStateLabel(msg: String): TextView {
        return TextView(this).apply {
            text = msg
            setTextColor(Color.parseColor("#8A9BA8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(44), dp(24), dp(44))
        }
    }

    private fun formatClockTime(ms: Long): String {
        val totalSec = max(0L, ms / 1000L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%d:%02d", m, s)
        }
    }

    private fun roundedShape(fillHex: String, radiusPx: Int, strokeHex: String?, strokePx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null && strokePx > 0) {
                setStroke(strokePx, Color.parseColor(strokeHex))
            }
        }
    }

    private fun hideKeyboard(view: View) {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}

// ============================================================================
// BEZPIECZNY MOST DO JOIASSISTANT (ZERO RYZYKA BŁĘDU KOMPILACJI SYGNATUR)
// ============================================================================

private object JoiBridge {

    fun startVoiceListen(ctx: Context) {
        JoiAssistant.triggerHeadsetTouchListen(ctx)
    }

    fun sendTextCommand(ctx: Context, command: String): Boolean {
        return try {
            val cls = JoiAssistant::class.java
            val candidates = listOf("handleTextCommand", "processTextCommand", "executeTextCommand", "handleCommand", "onUserText")
            for (m in cls.methods) {
                if (candidates.contains(m.name)) {
                    val pTypes = m.parameterTypes
                    if (pTypes.size == 2 && Context::class.java.isAssignableFrom(pTypes.get(0)) && pTypes.get(1) == String::class.java) {
                        m.invoke(JoiAssistant, ctx, command)
                        return true
                    } else if (pTypes.size == 1 && pTypes.get(0) == String::class.java) {
                        m.invoke(JoiAssistant, command)
                        return true
                    }
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun isBusy(): Boolean {
        return try {
            val cls = JoiAssistant::class.java
            for (m in cls.methods) {
                if ((m.name == "isListening" || m.name == "isSpeaking" || m.name == "isBusy") && m.parameterTypes.isEmpty()) {
                    val res = m.invoke(JoiAssistant)
                    if (res is Boolean && res) return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun readLastStatus(): String {
        return try {
            val cls = JoiAssistant::class.java
            for (m in cls.methods) {
                if ((m.name == "getLastTranscript" || m.name == "getStatusText" || m.name == "getLastReply") && m.parameterTypes.isEmpty()) {
                    val v = m.invoke(JoiAssistant) as? String
                    if (!v.isNullOrBlank()) return v
                }
            }
            RadioCommander.statusMessage
        } catch (_: Throwable) {
            ""
        }
    }
}

// ============================================================================
// SILNIK POBIERANIA I CACHOWANIA OKŁADEK HD (600x600 + WEKTORY STACJI RADIOWYCH)
// ============================================================================

private object HdCoverLoader {
    private val netPool = Executors.newFixedThreadPool(4)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var cacheDir: File? = null

    private val ramCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return max(1, value.byteCount / 1024)
        }
    }

    fun init(ctx: Context) {
        if (cacheDir == null) {
            val dir = File(ctx.applicationContext.cacheDir, "majster_hd_covers_v3")
            if (!dir.exists()) dir.mkdirs()
            cacheDir = dir
        }
    }

    fun loadInto(
        imageView: ImageView,
        imageUrl: String,
        fallbackTitle: String,
        isPodcast: Boolean,
        targetPx: Int
    ) {
        val safeSize = max(96, min(targetPx, 600))
        val cleanUrl = upgradeArtworkUrl(imageUrl)
        val cacheKey = "${safeSize}_${isPodcast}_${fallbackTitle}_$cleanUrl"
        imageView.tag = cacheKey

        ramCache.get(cacheKey)?.let { cached ->
            imageView.setImageBitmap(cached)
            return
        }

        // Natychmiastowy ostry wektor HD stacji lub okładki zanim dociągnie sieć
        val brandFallback = makeRoundedHdBitmap(
            CarArtGenerator.renderBrandBitmap(fallbackTitle.ifBlank { "Majster" }, isPodcast, safeSize),
            safeSize
        )
        imageView.setImageBitmap(brandFallback)

        if (!cleanUrl.startsWith("http")) {
            ramCache.put(cacheKey, brandFallback)
            return
        }

        netPool.execute {
            val downloaded = fetchOrReadDiskBitmap(cleanUrl, safeSize)
            if (downloaded != null && downloaded.width >= 96 && downloaded.height >= 96) {
                val rounded = makeRoundedHdBitmap(downloaded, safeSize)
                ramCache.put(cacheKey, rounded)
                mainHandler.post {
                    if (imageView.tag == cacheKey) {
                        imageView.setImageBitmap(rounded)
                    }
                }
            } else {
                ramCache.put(cacheKey, brandFallback)
            }
        }
    }

    private fun fetchOrReadDiskBitmap(url: String, targetPx: Int): Bitmap? {
        val dir = cacheDir
        val fileName = "hd_" + url.hashCode().toUInt().toString(16) + ".png"
        val diskFile = if (dir != null) File(dir, fileName) else null

        if (diskFile != null && diskFile.exists() && diskFile.length() > 250L) {
            try {
                val decoded = BitmapFactory.decodeFile(diskFile.absolutePath)
                if (decoded != null) return decoded
            } catch (_: Throwable) {
            }
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5500
                readTimeout = 5500
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MajsterRadio/3.0 HD")
            }
            val rawBytes = conn.inputStream.use { it.readBytes() }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null
            if (diskFile != null && bmp.width >= 96) {
                try {
                    val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    }
                    FileOutputStream(diskFile).use { out -> bmp.compress(fmt, 90, out) }
                } catch (_: Throwable) {
                }
            }
            bmp
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun makeRoundedHdBitmap(src: Bitmap, sizePx: Int): Bitmap {
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val scale = max(sizePx.toFloat() / src.width.toFloat(), sizePx.toFloat() / src.height.toFloat())
        val dx = (sizePx - src.width * scale) * 0.5f
        val dy = (sizePx - src.height * scale) * 0.5f
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        shader.setLocalMatrix(matrix)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            this.shader = shader
        }
        val radius = sizePx * 0.12f
        c.drawRoundRect(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), radius, radius, paint)
        return out
    }

    private fun upgradeArtworkUrl(raw: String): String {
        val t = raw.trim()
        if (t.isBlank()) return ""
        return t
            .replace("100x100bb", "600x600bb")
            .replace("200x200bb", "600x600bb")
            .replace("170x170bb", "600x600bb")
    }
}

// ============================================================================
// AUTORSKIE WIDOKI NIESTANDARDOWE (IKONA SOCZEWKI JOI, OSCYLOSKOP, TŁO CRT)
// ============================================================================

// Oryginalna holograficzna soczewka Joi K-2049 (z oddechem świetlnym)
private class JoiHologramLensView(context: Context) : View(context) {
    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var activeListening = false
    private var phase = 0f

    fun setListeningPulse(active: Boolean) {
        activeListening = active
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = min(w, h) * 0.44f

        // Ciemne tło soczewki
        corePaint.color = Color.parseColor(if (activeListening) "#1A2530" else "#101820")
        canvas.drawCircle(cx, cy, r, corePaint)

        // Zewnętrzny pierścień bursztynowy
        outerRingPaint.strokeWidth = r * 0.10f
        outerRingPaint.color = Color.parseColor(if (activeListening) "#FF8C00" else "#D97706")
        canvas.drawCircle(cx, cy, r * 0.94f, outerRingPaint)

        // Wewnętrzne łuki przesłony holograficznej (cyjan)
        val arcRect = RectF(cx - r * 0.64f, cy - r * 0.64f, cx + r * 0.64f, cy + r * 0.64f)
        arcPaint.strokeWidth = r * 0.09f
        arcPaint.color = Color.parseColor("#4DD0E1")
        val rot = phase * 38f
        canvas.drawArc(arcRect, rot, 110f, false, arcPaint)
        canvas.drawArc(arcRect, rot + 180f, 110f, false, arcPaint)

        // Świetlisty rdzeń Joi
        val pulseScale = if (activeListening) 0.28f + 0.07f * sin(phase * 3.0f) else 0.23f
        corePaint.color = Color.parseColor(if (activeListening) "#4DD0E1" else "#FF8C00")
        canvas.drawCircle(cx, cy, r * pulseScale, corePaint)

        if (activeListening) {
            phase += 0.09f
            postInvalidateDelayed(36L)
        }
    }
}

// Kompaktowy oscyloskop Voight-Kampff (widoczny wyłącznie podczas wywołania Joi)
private class VoightKampffWaveView(context: Context) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#070B0F")
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#13202B")
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }
    private val amberWave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF8C00")
        strokeWidth = 3.2f
        style = Paint.Style.STROKE
    }
    private val cyanWave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        strokeWidth = 2.6f
        style = Paint.Style.STROKE
    }
    private val pathAmber = Path()
    private val pathCyan = Path()
    private var phase = 0f
    private var energy = 0.45f

    fun setActiveEnergy(level: Float) {
        energy = level.coerceIn(0.12f, 1.0f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val r = h * 0.22f
        canvas.drawRoundRect(RectF(0f, 0f, w, h), r, r, bgPaint)
        canvas.drawLine(0f, h * 0.5f, w, h * 0.5f, gridPaint)

        pathAmber.reset()
        pathCyan.reset()
        val midY = h * 0.5f
        val maxAmp = h * 0.36f * energy
        val steps = 48

        for (i in 0..steps) {
            val t = i.toFloat() / steps.toFloat()
            val x = t * w
            val envelope = sin(t * Math.PI).toFloat()
            val y1 = midY + sin((t * 10.0f) + phase) * maxAmp * envelope
            val y2 = midY + cos((t * 8.0f) - phase * 1.3f) * (maxAmp * 0.78f) * envelope
            if (i == 0) {
                pathAmber.moveTo(x, y1)
                pathCyan.moveTo(x, y2)
            } else {
                pathAmber.lineTo(x, y1)
                pathCyan.lineTo(x, y2)
            }
        }
        canvas.drawPath(pathCyan, cyanWave)
        canvas.drawPath(pathAmber, amberWave)

        if (isShown) {
            phase += 0.18f
            postInvalidateDelayed(36L)
        }
    }
}

// Okrągły, czysty przycisk Play / Pauza (jak na zrzutach wzorcowych)
private class PlayPauseCircleView(
    context: Context,
    private val filledWhite: Boolean
) : View(context) {

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val triPath = Path()
    private var isPlaying = false

    fun setPlayingState(playing: Boolean) {
        if (isPlaying != playing) {
            isPlaying = playing
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = min(w, h) * 0.48f

        if (filledWhite) {
            circlePaint.style = Paint.Style.FILL
            circlePaint.color = Color.WHITE
            canvas.drawCircle(cx, cy, r, circlePaint)
            iconPaint.color = Color.parseColor("#080C10")
        } else {
            circlePaint.style = Paint.Style.FILL
            circlePaint.color = Color.parseColor("#FF8C00")
            canvas.drawCircle(cx, cy, r, circlePaint)
            iconPaint.color = Color.parseColor("#080C10")
        }
        iconPaint.style = Paint.Style.FILL

        if (isPlaying) {
            val barW = r * 0.22f
            val barH = r * 0.74f
            val gap = r * 0.16f
            canvas.drawRoundRect(
                RectF(cx - gap - barW, cy - barH * 0.5f, cx - gap, cy + barH * 0.5f),
                3f, 3f, iconPaint
            )
            canvas.drawRoundRect(
                RectF(cx + gap, cy - barH * 0.5f, cx + gap + barW, cy + barH * 0.5f),
                3f, 3f, iconPaint
            )
        } else {
            val sz = r * 0.44f
            triPath.reset()
            triPath.moveTo(cx - sz * 0.65f, cy - sz)
            triPath.lineTo(cx + sz * 1.05f, cy)
            triPath.lineTo(cx - sz * 0.65f, cy + sz)
            triPath.close()
            canvas.drawPath(triPath, iconPaint)
        }
    }
}

// Cienka linia czasu na dole Mini-Playera i kart odcinków
private class CrtMiniProgressView(context: Context) : View(context) {
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#243240")
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF8C00")
        style = Paint.Style.FILL
    }
    private var fraction = 0f
    private var liveMode = false

    fun setProgressFraction(value: Float, isLiveRadio: Boolean) {
        fraction = value.coerceIn(0f, 1f)
        liveMode = isLiveRadio
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val rr = h * 0.5f
        canvas.drawRoundRect(RectF(0f, 0f, w, h), rr, rr, trackPaint)
        fillPaint.color = Color.parseColor(if (liveMode) "#4DD0E1" else "#FF8C00")
        val fw = w * fraction
        if (fw > 1f) {
            canvas.drawRoundRect(RectF(0f, 0f, fw, h), rr, rr, fillPaint)
        }
    }
}

// Subtelne tło CRT z liniami skanowania (zachowuje klimat K-2049 bez przytłaczania treści)
private class CrtBackdropView(context: Context) : View(context) {
    private val bgPaint = Paint()
    private val scanlinePaint = Paint().apply {
        color = Color.argb(14, 77, 208, 225)
        strokeWidth = 1f
    }
    private var cachedH = -1

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (height != cachedH) {
            cachedH = height
            bgPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                Color.parseColor("#091319"),
                Color.parseColor("#05080C"),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        var y = 0f
        val step = 7f
        while (y < h) {
            canvas.drawLine(0f, y, w, y, scanlinePaint)
            y += step
        }
    }
}
