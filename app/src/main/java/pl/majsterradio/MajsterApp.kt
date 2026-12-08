package pl.majsterradio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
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
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class MainActivity : Activity() {

    private enum class MainTab { RADIOS, PODCASTS, SEARCH }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val bgPool = Executors.newFixedThreadPool(4)

    private var activeTab: MainTab = MainTab.RADIOS
    private var selectedRadioCatId: String = "fav"
    private var selectedPodcastCatId: String = "fav"

    private var openedPodcastShow: OnlinePodcastShow? = null
    private var openedPodcastEpisodes: List<EpisodeItem> = emptyList()
    private var isLoadingCatalog: Boolean = false
    private var isFullPlayerVisible: Boolean = false
    private var isUserDraggingSeek: Boolean = false
    private var isJoiPanelVisible: Boolean = false

    // Główne kontenery UI
    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var bgButtonPill: TextView
    private lateinit var joiHeaderLens: K2049JoiLensView

    // Wysuwany wyłącznie na żądanie moduł Joi + Oscyloskop
    private lateinit var joiOverlayCard: LinearLayout
    private lateinit var joiStatusLabel: TextView
    private lateinit var joiScopeView: K2049ScopeCanvasView
    private lateinit var joiTranscriptText: TextView
    private lateinit var joiInputField: EditText

    // Pasek kategorii, wyszukiwania i główna lista treści
    private lateinit var categoryScroll: HorizontalScrollView
    private lateinit var categoryRow: LinearLayout
    private lateinit var searchBarContainer: LinearLayout
    private lateinit var searchEdit: EditText
    private lateinit var channelHeaderContainer: LinearLayout
    private lateinit var contentScroll: ScrollView
    private lateinit var contentContainer: LinearLayout
    private lateinit var loadingSpinner: ProgressBar

    // Dolny Mini-Odtwarzacz z linią czasu (zamiast suwaka GAIN)
    private lateinit var miniPlayerCard: LinearLayout
    private lateinit var miniArtworkView: ImageView
    private lateinit var miniTitleText: TextView
    private lateinit var miniSubtitleText: TextView
    private lateinit var miniFavBtn: TextView
    private lateinit var miniPlayBtn: TextView
    private lateinit var miniTimelineBar: ProgressBar

    // Dolna nawigacja
    private lateinit var navRadiosBtn: TextView
    private lateinit var navPodcastsBtn: TextView
    private lateinit var navSearchBtn: TextView

    // Pełnoekranowy odtwarzacz z osią czasu i kartą opisu (dla podcastów i radia)
    private lateinit var fullPlayerOverlay: FrameLayout
    private lateinit var fullHeaderTypeText: TextView
    private lateinit var fullHeaderChannelText: TextView
    private lateinit var fullArtworkView: ImageView
    private lateinit var fullTitleText: TextView
    private lateinit var fullSubtitleText: TextView
    private lateinit var fullFavBtn: TextView
    private lateinit var fullSeekBar: SeekBar
    private lateinit var fullTimeLeftText: TextView
    private lateinit var fullTimeCenterBadge: TextView
    private lateinit var fullTimeRightText: TextView
    private lateinit var fullBtnAuxLeft: TextView
    private lateinit var fullBtnPrev: TextView
    private lateinit var fullBtnPlayPause: TextView
    private lateinit var fullBtnNext: TextView
    private lateinit var fullBtnSleep: TextView
    private lateinit var fullInfoHeaderText: TextView
    private lateinit var fullInfoMetaText: TextView
    private lateinit var fullInfoBodyText: TextView

    private val timelineTicker = object : Runnable {
        override fun run() {
            refreshPlaybackTimelineUi()
            uiHandler.postDelayed(this, 500L)
        }
    }

    private val voiceGuardReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateBgPillState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNecessaryPermissionsIfNeeded()
        K2049HdArtworkEngine.init(applicationContext)
        RadioCommander.init(applicationContext)
        startPlaybackServiceSafely()

        buildCompleteInterface()

        RadioCommander.uiListener = {
            refreshMiniAndFullPlayerMeta()
            refreshPlaybackTimelineUi()
        }

        registerGuardReceiver()
        updateBgPillState()
        switchMainTab(MainTab.RADIOS)
        refreshMiniAndFullPlayerMeta()
    }

    override fun onResume() {
        super.onResume()
        uiHandler.removeCallbacks(timelineTicker)
        uiHandler.post(timelineTicker)
        updateBgPillState()
        refreshMiniAndFullPlayerMeta()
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
            unregisterReceiver(voiceGuardReceiver)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            isFullPlayerVisible -> hideFullPlayer()
            isJoiPanelVisible -> setJoiOverlayVisible(false)
            activeTab == MainTab.PODCASTS && openedPodcastShow != null -> {
                openedPodcastShow = null
                openedPodcastEpisodes = emptyList()
                loadActiveTabContent()
            }
            else -> super.onBackPressed()
        }
    }

    // ========================================================================
    // BUDOWA PRZEJRZYSTEGO INTERFEJSU CRT + HD
    // ========================================================================

    private fun buildCompleteInterface() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#050A0E"))
        }

        // Tło CRT z subtelnymi liniami skanowania i deszczem K-2049
        val crtBackdrop = K2049CrtBackdropView(this)
        rootFrame.addView(
            crtBackdrop,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(8))
        }
        rootFrame.addView(
            mainColumn,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // 1. Kompaktowy, przejrzysty pasek górny z autorską ikoną soczewki Joi
        mainColumn.addView(buildCleanTopBar())

        // 2. Ukryty domyślnie panel oscyloskopu Joi (pojawia się dopiero po kliknięciu ikony Joi)
        joiOverlayCard = buildJoiCollapsibleModule()
        joiOverlayCard.visibility = View.GONE
        mainColumn.addView(joiOverlayCard)

        // 3. Poziome pigułki kategorii (jak w czystych odtwarzaczach streamingowych, w kolorystyce CRT)
        categoryScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(6), 0, dp(6))
        }
        categoryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        categoryScroll.addView(categoryRow)
        mainColumn.addView(
            categoryScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // 4. Pasek wyszukiwania (widoczny w zakładce Szukaj)
        searchBarContainer = buildSearchInputRow()
        searchBarContainer.visibility = View.GONE
        mainColumn.addView(searchBarContainer)

        // 5. Nagłówek otwartego kanału podcastu (widoczny po wejściu w konkretny podcast)
        channelHeaderContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        mainColumn.addView(channelHeaderContainer)

        // 6. Centralny obszar przewijania kart stacji / podcastów / odcinków
        val centerBox = FrameLayout(this)
        contentScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(12))
        }
        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        contentScroll.addView(contentContainer)
        centerBox.addView(
            contentScroll,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        loadingSpinner = ProgressBar(this).apply {
            visibility = View.GONE
        }
        centerBox.addView(
            loadingSpinner,
            FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER)
        )

        mainColumn.addView(
            centerBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // 7. Okienko aktualnie słuchanego radia/podcastu z linią czasu (zamiast GAIN)
        miniPlayerCard = buildMiniPlayerWithTimeline()
        mainColumn.addView(miniPlayerCard)

        // 8. Przejrzysty dolny pasek zakładek (Radia / Podcasty / Szukaj)
        mainColumn.addView(buildBottomNavRow())

        // 9. Pełnoekranowy podgląd odtwarzacza z linią czasu i opisem
        fullPlayerOverlay = buildFullPlayerScreen()
        fullPlayerOverlay.visibility = View.GONE
        rootFrame.addView(
            fullPlayerOverlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        applySystemWindowInsets()
        setContentView(rootFrame)
    }

    private fun buildCleanTopBar(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(4))
        }

        // Lewa strona: sygnatura K-2049
        val brandWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(this).apply {
            background = roundedShape("#FF8C00", dp(4), null, 0)
        }
        brandWrap.addView(dot, LinearLayout.LayoutParams(dp(6), dp(18)).apply { rightMargin = dp(8) })

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val mainTitle = TextView(this).apply {
            text = "K-2049 // AUDIO"
            setTextColor(Color.parseColor("#F3F6FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.06f
            isSingleLine = true
        }
        val subLabel = TextView(this).apply {
            text = "CRT HUD • HD STREAM"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.08f
            isSingleLine = true
        }
        titleCol.addView(mainTitle)
        titleCol.addView(subLabel)
        brandWrap.addView(titleCol)

        row.addView(brandWrap, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Dyskretny przełącznik pracy w tle (Tryb Noir)
        bgButtonPill = TextView(this).apply {
            text = "○ TŁO"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            gravity = Gravity.CENTER
            setOnClickListener {
                if (VoiceGuardService.isRunning) {
                    VoiceGuardService.stop(this@MainActivity)
                } else {
                    VoiceGuardService.start(this@MainActivity)
                }
                updateBgPillState()
            }
        }
        row.addView(
            bgButtonPill,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(10)
            }
        )

        // Autorska ikona holograficznej soczewki Joi ("Joi Mów")
        val joiBtnWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedShape("#101B24", dp(22), "#22D3EE", dp(1))
            setPadding(dp(8), dp(5), dp(12), dp(5))
            setOnClickListener {
                onJoiTriggerButtonClicked()
            }
        }
        joiHeaderLens = K2049JoiLensView(this)
        joiBtnWrap.addView(joiHeaderLens, LinearLayout.LayoutParams(dp(28), dp(28)).apply { rightMargin = dp(6) })

        val joiBtnTxt = TextView(this).apply {
            text = "JOI"
            setTextColor(Color.parseColor("#E0F2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        joiBtnWrap.addView(joiBtnTxt)
        row.addView(joiBtnWrap)

        return row
    }

    private fun buildJoiCollapsibleModule(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#0D151D", dp(16), "#FF8C00", dp(1))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "VOIGHT-KAMPFF // JOI"
            setTextColor(Color.parseColor("#FF9E2C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        topRow.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        joiStatusLabel = TextView(this).apply {
            text = "NASŁUCH AKTYWNY"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
        }
        topRow.addView(joiStatusLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(10)
        })

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(6), dp(2), dp(4), dp(2))
            setOnClickListener { setJoiOverlayVisible(false) }
        }
        topRow.addView(closeBtn)
        card.addView(topRow)

        // Kompaktowy oscyloskop CRT
        joiScopeView = K2049ScopeCanvasView(this)
        card.addView(
            joiScopeView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
        )

        joiTranscriptText = TextView(this).apply {
            text = "Powiedz stację, podcast lub komendę (np. „Przewiń o 5 minut”, „Górczyk najnowszy”)..."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(joiTranscriptText)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val speakAgainBtn = TextView(this).apply {
            text = "◎ MÓW"
            setTextColor(Color.parseColor("#FF9E2C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            background = roundedShape("#1A140B", dp(12), "#FF8C00", dp(1))
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { triggerJoiVoiceListening() }
        }
        actionRow.addView(speakAgainBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(8)
        })

        joiInputField = EditText(this).apply {
            hint = "Napisz polecenie do Joi..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = roundedShape("#091017", dp(12), "#263442", dp(1))
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEND || (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER)) {
                    val cmd = text?.toString()?.trim().orEmpty()
                    if (cmd.isNotBlank()) {
                        setText("")
                        hideKeyboard(this)
                        executeTextCommandWithJoi(cmd)
                    }
                    true
                } else {
                    false
                }
            }
        }
        actionRow.addView(joiInputField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(actionRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        return card
    }

    private fun buildSearchInputRow(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedShape("#0E161E", dp(14), "#263544", dp(1))
            setPadding(dp(12), dp(4), dp(8), dp(4))
        }
        val icon = TextView(this).apply {
            text = "⌕"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        }
        wrap.addView(icon, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(8)
        })

        searchEdit = EditText(this).apply {
            hint = "Szukaj stacji radiowej, podcastu lub tematu..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(0, dp(8), 0, dp(8))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    hideKeyboard(this)
                    runLiveOnlineSearch(text?.toString().orEmpty())
                    true
                } else {
                    false
                }
            }
            addTextChangedListener(object : TextWatcher {
                private var searchRunnable: Runnable? = null
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchRunnable?.let { uiHandler.removeCallbacks(it) }
                    val q = s?.toString()?.trim().orEmpty()
                    if (activeTab == MainTab.SEARCH && q.length >= 2) {
                        val r = Runnable { runLiveOnlineSearch(q) }
                        searchRunnable = r
                        uiHandler.postDelayed(r, 420L)
                    }
                }
            })
        }
        wrap.addView(searchEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val clearBtn = TextView(this).apply {
            text = "Wyczyść"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener {
                searchEdit.setText("")
                contentContainer.removeAllViews()
            }
        }
        wrap.addView(clearBtn)
        return wrap
    }

    // ========================================================================
    // OKIENKO MINI-ODTWARZACZA Z LINIĄ CZASU (ZAMIAST SUWAKA GAIN)
    // ========================================================================

    private fun buildMiniPlayerWithTimeline(): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#101821", dp(16), "#2A3A4A", dp(1))
            clipChildren = true
            setOnClickListener { showFullPlayer() }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }

        miniArtworkView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        row.addView(miniArtworkView, LinearLayout.LayoutParams(dp(46), dp(46)).apply { rightMargin = dp(12) })

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        miniTitleText = TextView(this).apply {
            text = RadioCommander.currentTitle
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        miniSubtitleText = TextView(this).apply {
            text = RadioCommander.currentSubtitle
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(miniTitleText)
        textCol.addView(miniSubtitleText)
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        miniFavBtn = TextView(this).apply {
            text = "☆"
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                toggleCurrentPlayingFavorite()
            }
        }
        row.addView(miniFavBtn)

        miniPlayBtn = TextView(this).apply {
            text = "▶"
            setTextColor(Color.parseColor("#081018"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedShape("#FF8C00", dp(20), null, 0)
            setOnClickListener {
                RadioCommander.togglePlayPause(this@MainActivity)
            }
        }
        row.addView(miniPlayBtn, LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(4) })

        outer.addView(row)

        // Linia czasu wbudowana w dolną krawędź mini-odtwarzacza
        miniTimelineBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            progressDrawable = GradientDrawable().apply {
                setColor(Color.parseColor("#FF8C00"))
            }
            setBackgroundColor(Color.parseColor("#1E293B"))
        }
        outer.addView(miniTimelineBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        return outer
    }

    private fun buildBottomNavRow(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
        }

        navRadiosBtn = createNavTabButton("RADIA") { switchMainTab(MainTab.RADIOS) }
        navPodcastsBtn = createNavTabButton("PODCASTY") { switchMainTab(MainTab.PODCASTS) }
        navSearchBtn = createNavTabButton("SZUKAJ") { switchMainTab(MainTab.SEARCH) }

        bar.addView(navRadiosBtn, LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(6) })
        bar.addView(navPodcastsBtn, LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(6) })
        bar.addView(navSearchBtn, LinearLayout.LayoutParams(0, dp(40), 1f))
        return bar
    }

    private fun createNavTabButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.06f
            setOnClickListener { onClick() }
        }
    }

    // ========================================================================
    // PEŁNOEKRANOWY ODTWARZACZ Z LINIĄ CZASU I OPISAMI (PODCASTY ORAZ RADIO)
    // ========================================================================

    private fun buildFullPlayerScreen(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#070E14"))
            isClickable = true
            isFocusable = true
        }

        val crtLayer = K2049CrtBackdropView(this)
        overlay.addView(crtLayer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val vScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }

        // Górny pasek zwijania + źródło + ikona soczewki Joi
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val collapseBtn = TextView(this).apply {
            text = "⌄"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setPadding(dp(4), 0, dp(14), dp(4))
            setOnClickListener { hideFullPlayer() }
        }
        topBar.addView(collapseBtn)

        val headerCenter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        fullHeaderTypeText = TextView(this).apply {
            text = "Transmisja radiowa na żywo"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
        }
        fullHeaderChannelText = TextView(this).apply {
            text = RadioCommander.currentTitle
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        headerCenter.addView(fullHeaderTypeText)
        headerCenter.addView(fullHeaderChannelText)
        topBar.addView(headerCenter, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val fullJoiTap = K2049JoiLensView(this).apply {
            setOnClickListener {
                hideFullPlayer()
                onJoiTriggerButtonClicked()
            }
        }
        topBar.addView(fullJoiTap, LinearLayout.LayoutParams(dp(32), dp(32)).apply { leftMargin = dp(10) })
        body.addView(topBar)

        // Duża okładka HD (600x600)
        val artCard = FrameLayout(this).apply {
            background = roundedShape("#111A24", dp(20), "#273747", dp(1))
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        fullArtworkView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        artCard.addView(fullArtworkView, FrameLayout.LayoutParams(dp(276), dp(276), Gravity.CENTER))
        body.addView(
            artCard,
            LinearLayout.LayoutParams(dp(284), dp(284)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(20)
                bottomMargin = dp(20)
            }
        )

        // Wiersz tytułu i przycisku Ulubione
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titlesCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fullTitleText = TextView(this).apply {
            text = RadioCommander.currentTitle
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        fullSubtitleText = TextView(this).apply {
            text = RadioCommander.currentSubtitle
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titlesCol.addView(fullTitleText)
        titlesCol.addView(fullSubtitleText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(3)
        })
        titleRow.addView(titlesCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        fullFavBtn = TextView(this).apply {
            text = "☆"
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            gravity = Gravity.CENTER
            background = roundedShape("#121D28", dp(22), "#2B3C4E", dp(1))
            setOnClickListener { toggleCurrentPlayingFavorite() }
        }
        titleRow.addView(fullFavBtn, LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(12) })
        body.addView(titleRow)

        // Interaktywna Linia Czasu (SeekBar + czasy + skok NA ŻYWO dla radia)
        fullSeekBar = SeekBar(this).apply {
            max = 1000
            setPadding(0, dp(14), 0, dp(6))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && RadioCommander.isPodcastMode) {
                        val p = RadioCommander.player ?: return
                        val dur = getEffectivePodcastDurationMs()
                        if (dur > 0L) {
                            val targetMs = (dur * progress.toLong()) / 1000L
                            fullTimeLeftText.text = formatClockMs(targetMs)
                        }
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    isUserDraggingSeek = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    isUserDraggingSeek = false
                    val sb = seekBar ?: return
                    if (RadioCommander.isPodcastMode) {
                        val dur = getEffectivePodcastDurationMs()
                        if (dur > 0L) {
                            val targetMs = (dur * sb.progress.toLong()) / 1000L
                            RadioCommander.seekToMs(targetMs)
                        }
                    }
                }
            })
        }
        body.addView(fullSeekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        val timeLabelsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fullTimeLeftText = TextView(this).apply {
            text = "0:00"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
        }
        fullTimeCenterBadge = TextView(this).apply {
            text = "STEREO HD"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
        }
        fullTimeRightText = TextView(this).apply {
            text = "● NA ŻYWO"
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setOnClickListener {
                if (!RadioCommander.isPodcastMode) {
                    RadioCommander.jumpToRadioLiveEdge(this@MainActivity)
                }
            }
        }
        timeLabelsRow.addView(fullTimeLeftText)
        timeLabelsRow.addView(fullTimeCenterBadge, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeLabelsRow.addView(fullTimeRightText)
        body.addView(timeLabelsRow)

        // Przyciski sterowania odtwarzaczem
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(22))
        }

        fullBtnAuxLeft = createRoundControlButton("1x", dp(44), isPrimary = false) {
            if (RadioCommander.isPodcastMode) {
                cyclePodcastSpeed()
            } else {
                toggleCurrentPlayingFavorite()
            }
        }
        fullBtnPrev = createRoundControlButton("↺ 15", dp(52), isPrimary = false) {
            RadioCommander.prevStationOrSkip(this@MainActivity)
        }
        fullBtnPlayPause = createRoundControlButton("▶", dp(68), isPrimary = true) {
            RadioCommander.togglePlayPause(this@MainActivity)
        }
        fullBtnNext = createRoundControlButton("30 ↻", dp(52), isPrimary = false) {
            RadioCommander.nextStationOrSkip(this@MainActivity)
        }
        fullBtnSleep = createRoundControlButton("⏱", dp(44), isPrimary = false) {
            showSleepTimerDialog()
        }

        controlsRow.addView(fullBtnAuxLeft, LinearLayout.LayoutParams(dp(46), dp(46)).apply { rightMargin = dp(12) })
        controlsRow.addView(fullBtnPrev, LinearLayout.LayoutParams(dp(54), dp(54)).apply { rightMargin = dp(16) })
        controlsRow.addView(fullBtnPlayPause, LinearLayout.LayoutParams(dp(68), dp(68)).apply { rightMargin = dp(16) })
        controlsRow.addView(fullBtnNext, LinearLayout.LayoutParams(dp(54), dp(54)).apply { rightMargin = dp(12) })
        controlsRow.addView(fullBtnSleep, LinearLayout.LayoutParams(dp(46), dp(46)))
        body.addView(controlsRow)

        // Dolna karta pełnego opisu odcinka / informacji o stacji i granych utworach
        val descCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#101923", dp(18), "#243446", dp(1))
            setPadding(dp(16), dp(14), dp(16), dp(18))
        }
        fullInfoHeaderText = TextView(this).apply {
            text = "OPIS ODCINKA"
            setTextColor(Color.parseColor("#FF9E2C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        fullInfoMetaText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        fullInfoBodyText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#DCE5F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.32f)
        }
        descCard.addView(fullInfoHeaderText)
        descCard.addView(fullInfoMetaText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(8)
        })
        descCard.addView(fullInfoBodyText)
        body.addView(descCard)

        vScroll.addView(body)
        overlay.addView(vScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return overlay
    }

    private fun createRoundControlButton(label: String, sizePx: Int, isPrimary: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            if (isPrimary) {
                setTextColor(Color.parseColor("#060D14"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                typeface = Typeface.DEFAULT_BOLD
                background = roundedShape("#FFFFFF", sizePx / 2, null, 0)
            } else {
                setTextColor(Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                background = roundedShape("#131E2A", sizePx / 2, "#2A3B4D", dp(1))
            }
            setOnClickListener { onClick() }
        }
    }

    // ========================================================================
    // NAWIGACJA, POBIERANIE KATALOGU I KARTY ODCINKÓW Z KRÓTKIMI OPISAMI
    // ========================================================================

    private fun switchMainTab(tab: MainTab) {
        activeTab = tab
        if (tab != MainTab.PODCASTS) {
            openedPodcastShow = null
            openedPodcastEpisodes = emptyList()
        }

        styleNavButton(navRadiosBtn, tab == MainTab.RADIOS)
        styleNavButton(navPodcastsBtn, tab == MainTab.PODCASTS)
        styleNavButton(navSearchBtn, tab == MainTab.SEARCH)

        searchBarContainer.visibility = if (tab == MainTab.SEARCH) View.VISIBLE else View.GONE
        categoryScroll.visibility = if (tab == MainTab.SEARCH) View.GONE else View.VISIBLE

        rebuildCategoryChips()
        loadActiveTabContent()
    }

    private fun styleNavButton(btn: TextView, selected: Boolean) {
        if (selected) {
            btn.setTextColor(Color.parseColor("#FF9E2C"))
            btn.background = roundedShape("#18130B", dp(12), "#FF8C00", dp(1))
        } else {
            btn.setTextColor(Color.parseColor("#94A3B8"))
            btn.background = roundedShape("#0C131B", dp(12), "#1D2A37", dp(1))
        }
    }

    private fun rebuildCategoryChips() {
        categoryRow.removeAllViews()
        val defs = when (activeTab) {
            MainTab.RADIOS -> OnlineCatalogRepository.radioCategories
            MainTab.PODCASTS -> OnlineCatalogRepository.podcastCategories
            MainTab.SEARCH -> emptyList()
        }
        val activeId = if (activeTab == MainTab.RADIOS) selectedRadioCatId else selectedPodcastCatId

        for (def in defs) {
            val isSel = def.id == activeId && openedPodcastShow == null
            val pill = TextView(this).apply {
                text = def.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = if (isSel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (isSel) Color.parseColor("#061018") else Color.parseColor("#E2E8F0"))
                background = if (isSel) {
                    roundedShape("#FF8C00", dp(18), null, 0)
                } else {
                    roundedShape("#121C26", dp(18), "#253545", dp(1))
                }
                setPadding(dp(14), dp(7), dp(14), dp(7))
                setOnClickListener {
                    if (activeTab == MainTab.RADIOS) {
                        selectedRadioCatId = def.id
                    } else {
                        selectedPodcastCatId = def.id
                        openedPodcastShow = null
                        openedPodcastEpisodes = emptyList()
                    }
                    rebuildCategoryChips()
                    loadActiveTabContent()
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

    private fun loadActiveTabContent() {
        channelHeaderContainer.visibility = View.GONE
        channelHeaderContainer.removeAllViews()
        contentContainer.removeAllViews()

        when (activeTab) {
            MainTab.RADIOS -> {
                val catId = selectedRadioCatId
                loadingSpinner.visibility = View.VISIBLE
                bgPool.execute {
                    val stations = OnlineCatalogRepository.getRadiosForCategory(applicationContext, catId)
                    uiHandler.post {
                        if (activeTab == MainTab.RADIOS && selectedRadioCatId == catId) {
                            loadingSpinner.visibility = View.GONE
                            renderRadioGrid(stations)
                            contentScroll.scrollTo(0, 0)
                        }
                    }
                }
            }
            MainTab.PODCASTS -> {
                val show = openedPodcastShow
                if (show != null) {
                    renderPodcastChannelHeader(show)
                    if (openedPodcastEpisodes.isNotEmpty()) {
                        renderEpisodeCardsList(show, openedPodcastEpisodes)
                    } else {
                        loadingSpinner.visibility = View.VISIBLE
                        bgPool.execute {
                            val eps = RadioCommander.fetchEpisodesForOnlineShow(show)
                            uiHandler.post {
                                if (openedPodcastShow?.id == show.id) {
                                    loadingSpinner.visibility = View.GONE
                                    openedPodcastEpisodes = eps
                                    renderEpisodeCardsList(show, eps)
                                    contentScroll.scrollTo(0, 0)
                                }
                            }
                        }
                    }
                    return
                }

                val catId = selectedPodcastCatId
                if (catId == "recent") {
                    val recents = PodcastHistoryStore.getRecentList(applicationContext, limit = 30)
                    loadingSpinner.visibility = View.GONE
                    renderSavedEpisodesList(recents)
                    return
                }

                loadingSpinner.visibility = View.VISIBLE
                bgPool.execute {
                    val shows = OnlineCatalogRepository.getPodcastsForCategory(applicationContext, catId)
                    uiHandler.post {
                        if (activeTab == MainTab.PODCASTS && selectedPodcastCatId == catId && openedPodcastShow == null) {
                            loadingSpinner.visibility = View.GONE
                            renderPodcastShowsGrid(shows)
                            contentScroll.scrollTo(0, 0)
                        }
                    }
                }
            }
            MainTab.SEARCH -> {
                loadingSpinner.visibility = View.GONE
                val q = searchEdit.text?.toString()?.trim().orEmpty()
                if (q.length >= 2) {
                    runLiveOnlineSearch(q)
                } else {
                    renderEmptyHint("Wpisz nazwę stacji radiowej, podcastu lub tematu powyżej.")
                }
            }
        }
    }

    private fun renderRadioGrid(stations: List<OnlineRadioStation>) {
        contentContainer.removeAllViews()
        if (stations.isEmpty()) {
            renderEmptyHint("Brak stacji w tej sekcji.")
            return
        }

        // Przejrzysta siatka 2-kolumnowa kompaktowych kafelków HD (w stylu wzorca ze zdjęcia)
        var i = 0
        while (i < stations.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val first = stations.get(i)
            row.addView(
                buildCompactRadioTile(first),
                LinearLayout.LayoutParams(0, dp(64), 1f).apply { rightMargin = dp(5) }
            )
            val second = stations.getOrNull(i + 1)
            if (second != null) {
                row.addView(
                    buildCompactRadioTile(second),
                    LinearLayout.LayoutParams(0, dp(64), 1f).apply { leftMargin = dp(5) }
                )
            } else {
                row.addView(View(this), LinearLayout.LayoutParams(0, dp(64), 1f).apply { leftMargin = dp(5) })
            }
            contentContainer.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            )
            i += 2
        }
    }

    private fun buildCompactRadioTile(station: OnlineRadioStation): View {
        val isActive = !RadioCommander.isPodcastMode &&
            normPlInternal(RadioCommander.currentTitle) == normPlInternal(station.name)
        val borderHex = if (isActive) "#FF8C00" else "#1E2B38"

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedShape("#111922", dp(12), borderHex, dp(1))
            setPadding(dp(6), dp(6), dp(10), dp(6))
            setOnClickListener {
                RadioCommander.playOnlineStation(this@MainActivity, station)
                loadActiveTabContent()
            }
            setOnLongClickListener {
                RadioCommander.playOnlineStation(this@MainActivity, station)
                showFullPlayer()
                true
            }
        }

        val logoImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        K2049HdArtworkEngine.loadInto(logoImg, station.faviconUrl, station.name, isPodcast = false, cornerRadiusPx = dp(9))
        card.addView(logoImg, LinearLayout.LayoutParams(dp(50), dp(50)).apply { rightMargin = dp(10) })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nameTv = TextView(this).apply {
            text = station.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = TextView(this).apply {
            text = station.genreLabel.ifBlank { station.subtitle }
            setTextColor(if (isActive) Color.parseColor("#FF9E2C") else Color.parseColor("#7E92A8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(nameTv)
        col.addView(subTv)
        card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return card
    }

    private fun renderPodcastShowsGrid(shows: List<OnlinePodcastShow>) {
        contentContainer.removeAllViews()
        if (shows.isEmpty()) {
            renderEmptyHint("Brak podcastów w tej kategorii.")
            return
        }

        var i = 0
        while (i < shows.size) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val leftShow = shows.get(i)
            row.addView(
                buildPodcastShowTile(leftShow),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
            )
            val rightShow = shows.getOrNull(i + 1)
            if (rightShow != null) {
                row.addView(
                    buildPodcastShowTile(rightShow),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) }
                )
            } else {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(6) })
            }
            contentContainer.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            )
            i += 2
        }
    }

    private fun buildPodcastShowTile(show: OnlinePodcastShow): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#101822", dp(14), "#1E2C3A", dp(1))
            setPadding(dp(10), dp(10), dp(10), dp(12))
            setOnClickListener {
                openedPodcastShow = show
                openedPodcastEpisodes = emptyList()
                rebuildCategoryChips()
                loadActiveTabContent()
            }
        }

        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        K2049HdArtworkEngine.loadInto(cover, show.artworkUrlHd, show.name, isPodcast = true, cornerRadiusPx = dp(10))
        card.addView(
            cover,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(142)).apply {
                bottomMargin = dp(8)
            }
        )

        val titleTv = TextView(this).apply {
            text = show.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val artistTv = TextView(this).apply {
            text = show.artist.ifBlank { show.primaryGenre }
            setTextColor(Color.parseColor("#8CA0B6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(titleTv)
        card.addView(artistTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        return card
    }

    private fun renderPodcastChannelHeader(show: OnlinePodcastShow) {
        channelHeaderContainer.visibility = View.VISIBLE
        channelHeaderContainer.removeAllViews()

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedShape("#0F1822", dp(14), "#233446", dp(1))
            setPadding(dp(10), dp(8), dp(12), dp(8))
        }

        val backBtn = TextView(this).apply {
            text = "←"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(dp(6), dp(2), dp(12), dp(2))
            setOnClickListener {
                openedPodcastShow = null
                openedPodcastEpisodes = emptyList()
                rebuildCategoryChips()
                loadActiveTabContent()
            }
        }
        bar.addView(backBtn)

        val thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        K2049HdArtworkEngine.loadInto(thumb, show.artworkUrlHd, show.name, isPodcast = true, cornerRadiusPx = dp(8))
        bar.addView(thumb, LinearLayout.LayoutParams(dp(42), dp(42)).apply { rightMargin = dp(10) })

        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val t1 = TextView(this).apply {
            text = show.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        val t2 = TextView(this).apply {
            text = "Wszystkie odcinki • Najnowsze"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isSingleLine = true
        }
        titles.addView(t1)
        titles.addView(t2)
        bar.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val isFav = FavoritesAndRecentsStore.isFavoritePodcast(this, show.name)
        val followPill = TextView(this).apply {
            text = if (isFav) "★ Ulubiony" else "Obserwuj"
            setTextColor(if (isFav) Color.parseColor("#FF9E2C") else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedShape("#14202D", dp(16), if (isFav) "#FF8C00" else "#3B4F63", dp(1))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                FavoritesAndRecentsStore.toggleFavoritePodcast(this@MainActivity, show)
                renderPodcastChannelHeader(show)
            }
        }
        bar.addView(followPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(8)
        })

        channelHeaderContainer.addView(
            bar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )
    }

    // Karta odcinka z miniaturą HD, pogrubionym tytułem, krótkim 2-3 liniowym opisem, datą/czasem i kółkiem Play
    private fun renderEpisodeCardsList(show: OnlinePodcastShow, episodes: List<EpisodeItem>) {
        contentContainer.removeAllViews()
        if (episodes.isEmpty()) {
            renderEmptyHint("Nie udało się pobrać listy odcinków z kanału RSS.")
            return
        }

        for (ep in episodes) {
            val saved = PodcastHistoryStore.getProgressForUrl(this, ep.audioUrl)
            val card = buildEpisodeCardView(
                podcastName = show.name,
                episode = ep.copy(
                    podcastName = show.name,
                    imageUrl = ep.imageUrl.ifBlank { show.artworkUrlHd }
                ),
                saved = saved
            )
            contentContainer.addView(
                card,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            )
        }
    }

    private fun renderSavedEpisodesList(savedList: List<SavedProgress>) {
        contentContainer.removeAllViews()
        if (savedList.isEmpty()) {
            renderEmptyHint("Brak rozpoczętych odcinków. Włącz dowolny podcast, aby zapisywać postęp.")
            return
        }
        for (sv in savedList) {
            val ep = EpisodeItem(
                title = sv.episodeTitle,
                audioUrl = sv.audioUrl,
                pubDate = sv.pubDate,
                podcastName = sv.podcastName,
                description = sv.description,
                shortDescription = if (sv.description.length > 175) sv.description.take(175) + "…" else sv.description,
                durationSec = sv.durationMs / 1000L,
                durationLabel = formatDurationPolish(sv.durationMs / 1000L),
                imageUrl = sv.imageUrl
            )
            val card = buildEpisodeCardView(sv.podcastName, ep, sv)
            contentContainer.addView(
                card,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            )
        }
    }

    private fun buildEpisodeCardView(podcastName: String, episode: EpisodeItem, saved: SavedProgress?): View {
        val isPlayingThis = RadioCommander.isPodcastMode && RadioCommander.currentEpisode?.audioUrl == episode.audioUrl
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedShape("#0F1720", dp(16), if (isPlayingThis) "#FF8C00" else "#1E2B38", dp(1))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener {
                RadioCommander.playPodcastEpisode(this@MainActivity, podcastName, episode)
                showFullPlayer()
            }
        }

        // Górny wiersz: Okładka odcinka HD + Tytuł odcinka
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        K2049HdArtworkEngine.loadInto(thumb, episode.imageUrl, podcastName, isPodcast = true, cornerRadiusPx = dp(10))
        topRow.addView(thumb, LinearLayout.LayoutParams(dp(64), dp(64)).apply { rightMargin = dp(12) })

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleTv = TextView(this).apply {
            text = episode.title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(titleTv)
        if (openedPodcastShow == null && podcastName.isNotBlank()) {
            val chNameTv = TextView(this).apply {
                text = podcastName
                setTextColor(Color.parseColor("#38BDF8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            titleCol.addView(chNameTv)
        }
        topRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(topRow)

        // Krótki opis odcinka (2-3 linie jak na wzorcu)
        val snippet = episode.shortDescription.ifBlank { episode.description }
        if (snippet.isNotBlank()) {
            val descTv = TextView(this).apply {
                text = snippet
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.18f)
            }
            card.addView(descTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            })
        }

        // Dolny wiersz: Data • Czas trwania • Wznowienie po lewej + okrągły przycisk Play po prawej
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val resumeTag = if (saved != null && saved.positionMs > 15_000L) {
            "↺ od " + (saved.positionMs / 60_000L) + " min"
        } else {
            ""
        }
        val metaParts = listOf(episode.pubDate, episode.durationLabel, resumeTag).filter { it.isNotBlank() }
        val metaTv = TextView(this).apply {
            text = metaParts.joinToString(" • ").ifBlank { "Odcinek podcastu" }
            setTextColor(if (resumeTag.isNotBlank()) Color.parseColor("#FF9E2C") else Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        bottomRow.addView(metaTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val playCircle = TextView(this).apply {
            text = if (isPlayingThis && RadioCommander.isPlaying) "❚❚" else "▶"
            setTextColor(Color.parseColor("#060D14"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedShape("#FFFFFF", dp(18), null, 0)
            setOnClickListener {
                if (isPlayingThis) {
                    RadioCommander.togglePlayPause(this@MainActivity)
                } else {
                    RadioCommander.playPodcastEpisode(this@MainActivity, podcastName, episode)
                }
                refreshMiniAndFullPlayerMeta()
            }
        }
        bottomRow.addView(playCircle, LinearLayout.LayoutParams(dp(36), dp(36)).apply { leftMargin = dp(10) })

        card.addView(bottomRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        if (saved != null && saved.durationMs > 0L && saved.positionMs > 10_000L) {
            val pct = ((saved.positionMs * 1000L) / saved.durationMs).toInt().coerceIn(20, 1000)
            val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = pct
                progressDrawable = GradientDrawable().apply { setColor(Color.parseColor("#FF8C00")) }
                setBackgroundColor(Color.parseColor("#1E293B"))
            }
            card.addView(pb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
                topMargin = dp(8)
            })
        }

        return card
    }

    private fun runLiveOnlineSearch(query: String) {
        val clean = query.trim()
        if (clean.length < 2) return
        loadingSpinner.visibility = View.VISIBLE
        bgPool.execute {
            val radios = OnlineCatalogRepository.searchRadiosOnline(clean, limit = 12)
            val shows = OnlineCatalogRepository.searchPodcastsOnline(clean, limit = 12)
            uiHandler.post {
                if (activeTab == MainTab.SEARCH) {
                    loadingSpinner.visibility = View.GONE
                    contentContainer.removeAllViews()
                    if (radios.isNotEmpty()) {
                        contentContainer.addView(buildSectionTitle("STACJE RADIOWE"))
                        for (st in radios) {
                            contentContainer.addView(
                                buildCompactRadioTile(st),
                                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)).apply {
                                    bottomMargin = dp(8)
                                }
                            )
                        }
                    }
                    if (shows.isNotEmpty()) {
                        contentContainer.addView(buildSectionTitle("PODCASTY"))
                        renderPodcastShowsIntoContainer(shows)
                    }
                    if (radios.isEmpty() && shows.isEmpty()) {
                        renderEmptyHint("Brak wyników dla zapytania: " + clean)
                    }
                }
            }
        }
    }

    private fun renderPodcastShowsIntoContainer(shows: List<OnlinePodcastShow>) {
        var i = 0
        while (i < shows.size) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val s1 = shows.get(i)
            row.addView(
                buildPodcastShowTile(s1).apply {
                    setOnClickListener {
                        activeTab = MainTab.PODCASTS
                        openedPodcastShow = s1
                        openedPodcastEpisodes = emptyList()
                        styleNavButton(navRadiosBtn, false)
                        styleNavButton(navPodcastsBtn, true)
                        styleNavButton(navSearchBtn, false)
                        searchBarContainer.visibility = View.GONE
                        categoryScroll.visibility = View.VISIBLE
                        rebuildCategoryChips()
                        loadActiveTabContent()
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
            )
            val s2 = shows.getOrNull(i + 1)
            if (s2 != null) {
                row.addView(
                    buildPodcastShowTile(s2).apply {
                        setOnClickListener {
                            activeTab = MainTab.PODCASTS
                            openedPodcastShow = s2
                            openedPodcastEpisodes = emptyList()
                            styleNavButton(navRadiosBtn, false)
                            styleNavButton(navPodcastsBtn, true)
                            styleNavButton(navSearchBtn, false)
                            searchBarContainer.visibility = View.GONE
                            categoryScroll.visibility = View.VISIBLE
                            rebuildCategoryChips()
                            loadActiveTabContent()
                        }
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) }
                )
            } else {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(6) })
            }
            contentContainer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
            i += 2
        }
    }

    private fun buildSectionTitle(txt: String): TextView {
        return TextView(this).apply {
            text = txt
            setTextColor(Color.parseColor("#FF9E2C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(2), dp(8), dp(2), dp(8))
        }
    }

    private fun renderEmptyHint(msg: String) {
        contentContainer.removeAllViews()
        val tv = TextView(this).apply {
            text = msg
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(42), dp(24), dp(42))
        }
        contentContainer.addView(tv)
    }

    // ========================================================================
    // SYNCHRONIZACJA LINII CZASU ORAZ METADANYCH ODTWARZACZA
    // ========================================================================

    private fun refreshMiniAndFullPlayerMeta() {
        val isPod = RadioCommander.isPodcastMode
        val playing = RadioCommander.isPlaying
        val title = RadioCommander.currentTitle
        val liveTrack = RadioCommander.currentLiveStreamTitle
        val subtitle = if (!isPod && liveTrack.isNotBlank()) {
            "♫ " + liveTrack
        } else {
            RadioCommander.currentSubtitle
        }

        miniTitleText.text = title
        miniSubtitleText.text = subtitle
        miniPlayBtn.text = if (playing) "❚❚" else "▶"

        val isFav = if (isPod) {
            FavoritesAndRecentsStore.isFavoritePodcast(this, RadioCommander.currentSubtitle)
        } else {
            FavoritesAndRecentsStore.isFavoriteRadio(this, title)
        }
        miniFavBtn.text = if (isFav) "★" else "☆"
        fullFavBtn.text = if (isFav) "★" else "☆"

        val artKeyTitle = if (isPod) RadioCommander.currentSubtitle.ifBlank { title } else title
        K2049HdArtworkEngine.loadInto(miniArtworkView, RadioCommander.currentArtworkUrl, artKeyTitle, isPod, dp(8))
        K2049HdArtworkEngine.loadInto(fullArtworkView, RadioCommander.currentArtworkUrl, artKeyTitle, isPod, dp(16))

        fullHeaderTypeText.text = if (isPod) "Odtwarzanie z podcastu" else "Transmisja radiowa na żywo"
        fullHeaderChannelText.text = if (isPod) RadioCommander.currentSubtitle else title
        fullTitleText.text = title
        fullSubtitleText.text = if (isPod) RadioCommander.currentSubtitle else subtitle.ifBlank { RadioCommander.currentRadioGenre }
        fullBtnPlayPause.text = if (playing) "❚❚" else "▶"

        if (isPod) {
            val spd = RadioCommander.getPlaybackSpeed()
            fullBtnAuxLeft.text = if (spd == 1.0f) "1x" else String.format(Locale.US, "%.2gx", spd)
            fullBtnPrev.text = "↺ 15"
            fullBtnNext.text = "30 ↻"
            fullSeekBar.isEnabled = true

            val ep = RadioCommander.currentEpisode
            fullInfoHeaderText.text = "OPIS ODCINKA"
            val metaItems = listOfNotNull(
                ep?.pubDate?.takeIf { it.isNotBlank() },
                ep?.durationLabel?.takeIf { it.isNotBlank() }
            )
            fullInfoMetaText.text = metaItems.joinToString(" • ").ifBlank { RadioCommander.currentSubtitle }
            fullInfoBodyText.text = ep?.description?.ifBlank {
                ep.shortDescription.ifBlank { "Brak rozszerzonego opisu w kanale RSS dla tego odcinka." }
            } ?: RadioCommander.currentDescription
        } else {
            fullBtnAuxLeft.text = if (isFav) "★" else "☆"
            fullBtnPrev.text = "⏮"
            fullBtnNext.text = "⏭"
            fullSeekBar.isEnabled = false

            fullInfoHeaderText.text = "NA ANTENIE // O STACJI"
            fullInfoMetaText.text = RadioCommander.currentRadioGenre + " • " + RadioCommander.currentStreamBitrateKbps + " kbps"
            val recentTracks = RadioCommander.getRecentRadioTracks()
            val sb = StringBuilder()
            if (liveTrack.isNotBlank()) {
                sb.append("Teraz grane:\n").append(liveTrack).append("\n\n")
            } else {
                sb.append("Stacja: ").append(title).append("\n").append(RadioCommander.currentSubtitle).append("\n\n")
            }
            if (recentTracks.size > 1) {
                sb.append("Ostatnio na antenie:\n")
                for (idx in 1 until recentTracks.size) {
                    sb.append("• ").append(recentTracks.get(idx)).append("\n")
                }
            }
            fullInfoBodyText.text = sb.toString().trim()
        }

        val sleepMin = RadioCommander.getRemainingSleepMinutes()
        fullBtnSleep.text = if (sleepMin > 0) sleepMin.toString() + "m" else "⏱"
    }

    private fun refreshPlaybackTimelineUi() {
        val p = RadioCommander.player ?: return
        if (RadioCommander.isPodcastMode) {
            val dur = getEffectivePodcastDurationMs()
            val pos = max(0L, p.currentPosition)
            val progressPermille = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
            miniTimelineBar.progress = progressPermille
            if (!isUserDraggingSeek) {
                fullSeekBar.progress = progressPermille
                fullTimeLeftText.text = formatClockMs(pos)
            }
            fullTimeCenterBadge.text = if (p.isPlaying) "ODTWARZANIE" else "PAUZA"
            fullTimeRightText.text = if (dur > 0L) formatClockMs(dur) else (RadioCommander.currentEpisode?.durationLabel.orEmpty())
            fullTimeRightText.setTextColor(Color.parseColor("#94A3B8"))
        } else {
            // Linia czasu sesji na żywo dla radia internetowego
            val sessionStart = RadioCommander.radioSessionStartedAtMs
            val listenedMs = if (sessionStart > 0L && p.isPlaying) max(0L, System.currentTimeMillis() - sessionStart) else max(0L, p.currentPosition)
            val bufferedAheadMs = max(0L, p.bufferedPosition - p.currentPosition)
            val pulsePermille = if (p.isPlaying) 1000 else 350
            miniTimelineBar.progress = pulsePermille
            fullSeekBar.progress = if (p.isPlaying) 1000 else 0
            fullTimeLeftText.text = formatClockMs(listenedMs)
            val bufSec = bufferedAheadMs / 1000L
            fullTimeCenterBadge.text = if (bufSec > 0L) "Bufor +" + bufSec + " s" else (RadioCommander.currentStreamBitrateKbps.toString() + " kbps")
            fullTimeRightText.text = "● NA ŻYWO"
            fullTimeRightText.setTextColor(Color.parseColor("#FF8C00"))
        }
    }

    private fun getEffectivePodcastDurationMs(): Long {
        val p = RadioCommander.player
        if (p != null && p.duration > 0L && p.duration != androidx.media3.common.C.TIME_UNSET) {
            return p.duration
        }
        val epSec = RadioCommander.currentEpisode?.durationSec ?: 0L
        return if (epSec > 0L) epSec * 1000L else 0L
    }

    private fun showFullPlayer() {
        isFullPlayerVisible = true
        refreshMiniAndFullPlayerMeta()
        refreshPlaybackTimelineUi()
        fullPlayerOverlay.visibility = View.VISIBLE
    }

    private fun hideFullPlayer() {
        isFullPlayerVisible = false
        fullPlayerOverlay.visibility = View.GONE
    }

    private fun toggleCurrentPlayingFavorite() {
        if (RadioCommander.isPodcastMode) {
            val show = RadioCommander.currentOnlinePodcastShow ?: OnlinePodcastShow(
                id = "pod_" + normPlInternal(RadioCommander.currentSubtitle),
                name = RadioCommander.currentSubtitle,
                artist = RadioCommander.currentSubtitle,
                artworkUrlHd = RadioCommander.currentArtworkUrl
            )
            FavoritesAndRecentsStore.toggleFavoritePodcast(this, show)
        } else {
            val st = RadioCommander.currentOnlineStation ?: OnlineRadioStation(
                id = "st_" + normPlInternal(RadioCommander.currentTitle),
                name = RadioCommander.currentTitle,
                streamUrl = "",
                faviconUrl = RadioCommander.currentArtworkUrl,
                subtitle = RadioCommander.currentSubtitle
            )
            FavoritesAndRecentsStore.toggleFavoriteRadio(this, st)
        }
        refreshMiniAndFullPlayerMeta()
        if ((activeTab == MainTab.RADIOS && selectedRadioCatId == "fav") ||
            (activeTab == MainTab.PODCASTS && selectedPodcastCatId == "fav" && openedPodcastShow == null)
        ) {
            loadActiveTabContent()
        }
    }

    private fun cyclePodcastSpeed() {
        val steps = listOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 0.85f)
        val cur = RadioCommander.getPlaybackSpeed()
        val idx = steps.indexOfFirst { abs(it - cur) < 0.04f }
        val next = steps.get((idx + 1) % steps.size)
        RadioCommander.setPlaybackSpeed(next)
        refreshMiniAndFullPlayerMeta()
    }

    private fun showSleepTimerDialog() {
        val labels = arrayOf("Wyłącz wyłącznik czasowy", "15 minut", "30 minut", "45 minut", "60 minut")
        val mins = intArrayOf(0, 15, 30, 45, 60)
        AlertDialog.Builder(this)
            .setTitle("Wyłącznik czasowy")
            .setItems(labels) { _, which ->
                RadioCommander.setSleepTimerMinutes(mins.get(which))
                refreshMiniAndFullPlayerMeta()
            }
            .show()
    }

    // ========================================================================
    // OBSŁUGA IKONY SOCZEWKI JOI ORAZ WYSUWANEGO OSCYLOSKOPU
    // ========================================================================

    private fun onJoiTriggerButtonClicked() {
        if (!isJoiPanelVisible) {
            setJoiOverlayVisible(true)
            triggerJoiVoiceListening()
        } else {
            triggerJoiVoiceListening()
        }
    }

    private fun setJoiOverlayVisible(visible: Boolean) {
        isJoiPanelVisible = visible
        joiOverlayCard.visibility = if (visible) View.VISIBLE else View.GONE
        joiScopeView.setAnimating(visible)
        joiHeaderLens.setActivePulse(visible)
    }

    private fun triggerJoiVoiceListening() {
        joiStatusLabel.text = "NASŁUCH..."
        joiTranscriptText.text = "Joi słucha — powiedz stację, podcast lub komendę..."
        joiScopeView.setExcited(true)
        K2049JoiReflectiveBridge.triggerVoiceListen(this) { reply ->
            uiHandler.post {
                joiStatusLabel.text = "GOTOWA"
                if (reply.isNotBlank()) joiTranscriptText.text = reply
                joiScopeView.setExcited(false)
            }
        }
        uiHandler.postDelayed({
            joiScopeView.setExcited(false)
            joiStatusLabel.text = "STANDBY"
        }, 5500L)
    }

    private fun executeTextCommandWithJoi(cmd: String) {
        joiStatusLabel.text = "PRZETWARZAM..."
        joiTranscriptText.text = "„" + cmd + "”"
        joiScopeView.setExcited(true)
        val handledByBridge = K2049JoiReflectiveBridge.sendTextCommand(this, cmd)
        if (!handledByBridge) {
            // Bezpośrednie wsparcie komend tekstowych, gdyby metoda tekstowa w JoiAssistant nosiła inną nazwę
            val norm = normPlInternal(cmd)
            when {
                norm.contains("pauza") || norm.contains("zatrzymaj") || norm == "stop" -> RadioCommander.pause()
                norm.contains("wznow") || norm.contains("graj") -> RadioCommander.play()
                norm.contains("przewin") -> RadioCommander.seekRelativeMs(60_000L)
                norm.contains("cofnij") -> RadioCommander.seekRelativeMs(-30_000L)
                else -> RadioCommander.playAndSearchOnlineRadio(this, cmd)
            }
        }
        uiHandler.postDelayed({
            joiScopeView.setExcited(false)
            joiStatusLabel.text = "GOTOWA"
            refreshMiniAndFullPlayerMeta()
        }, 1200L)
    }

    // ========================================================================
    // SYSTEMOWE POMOCNIKI OKNA, UPRAWNIEŃ I STYLÓW
    // ========================================================================

    private fun updateBgPillState() {
        val active = VoiceGuardService.isRunning
        if (active) {
            bgButtonPill.text = "● TŁO"
            bgButtonPill.setTextColor(Color.parseColor("#FF9E2C"))
            bgButtonPill.background = roundedShape("#1C140A", dp(16), "#FF8C00", dp(1))
        } else {
            bgButtonPill.text = "○ TŁO"
            bgButtonPill.setTextColor(Color.parseColor("#94A3B8"))
            bgButtonPill.background = roundedShape("#0E161F", dp(16), "#233240", dp(1))
        }
    }

    private fun applySystemWindowInsets() {
        rootFrame.setOnApplyWindowInsetsListener { _, insets ->
            val topInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.statusBars()).top
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop
            }
            val botInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.ime()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            mainColumn.setPadding(dp(14), topInset + dp(6), dp(14), botInset + dp(8))
            fullPlayerOverlay.setPadding(0, topInset, 0, botInset)
            insets
        }
    }

    private fun registerGuardReceiver() {
        val filter = IntentFilter(VoiceGuardService.ACTION_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(voiceGuardReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(voiceGuardReceiver, filter)
        }
    }

    private fun startPlaybackServiceSafely() {
        try {
            startService(Intent(this, PlaybackService::class.java))
        } catch (_: Throwable) {
        }
    }

    private fun requestNecessaryPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), 2049)
        }
    }

    private fun hideKeyboard(v: View) {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(v.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun formatClockMs(ms: Long): String {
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

    private fun roundedShape(fillHex: String, radiusPx: Int, strokeHex: String?, strokeWidthPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null && strokeWidthPx > 0) {
                setStroke(strokeWidthPx, Color.parseColor(strokeHex))
            }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    // ========================================================================
    // WIDOKI WEWNĘTRZNE (UNIKALNE NAZWY BEZ KONFLIKTÓW Z MAJSTERVIEWS.KT)
    // ========================================================================

    // 1. Tło CRT z subtelnymi liniami skanowania i poświatą K-2049
    private class K2049CrtBackdropView(context: Context) : View(context) {
        private val bgPaint = Paint()
        private val scanPaint = Paint().apply {
            color = Color.argb(18, 0, 229, 255)
            strokeWidth = 1f
        }
        private val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                bgPaint.shader = LinearGradient(
                    0f,
                    0f,
                    0f,
                    h.toFloat(),
                    intArrayOf(
                        Color.parseColor("#08151C"),
                        Color.parseColor("#060D12"),
                        Color.parseColor("#04070A")
                    ),
                    floatArrayOf(0f, 0.45f, 1f),
                    Shader.TileMode.CLAMP
                )
                vignettePaint.shader = LinearGradient(
                    0f,
                    0f,
                    w.toFloat(),
                    0f,
                    Color.argb(24, 255, 140, 0),
                    Color.argb(20, 34, 211, 238),
                    Shader.TileMode.CLAMP
                )
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawRect(0f, 0f, w, h, bgPaint)
            canvas.drawRect(0f, 0f, w, h * 0.22f, vignettePaint)
            var y = 0f
            while (y < h) {
                canvas.drawLine(0f, y, w, y, scanPaint)
                y += 6f
            }
        }
    }

    // 2. Oryginalna ikona holograficznej soczewki Joi (emanator K-2049)
    private class K2049JoiLensView(context: Context) : View(context) {
        private var pulsing = false
        private var phase = 0f

        private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.2f
            color = Color.parseColor("#22D3EE")
        }
        private val arcAmberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.6f
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor("#FF8C00")
        }
        private val coreGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#38BDF8")
        }
        private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#FFFBEB")
        }
        private val rect = RectF()

        fun setActivePulse(active: Boolean) {
            pulsing = active
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = min(width, height) * 0.42f

            canvas.drawCircle(cx, cy, r, outerRingPaint)
            rect.set(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f)
            val rot = phase * 55f
            canvas.drawArc(rect, rot, 115f, false, arcAmberPaint)
            canvas.drawArc(rect, rot + 180f, 115f, false, arcAmberPaint)

            val coreScale = if (pulsing) (0.34f + 0.07f * sin(phase * 3f)) else 0.30f
            canvas.drawCircle(cx, cy, r * coreScale, coreGlowPaint)
            canvas.drawCircle(cx, cy, r * 0.13f, pupilPaint)

            if (pulsing) {
                phase += 0.08f
                postInvalidateOnAnimation()
            }
        }
    }

    // 3. Wysuwany wyłącznie na żądanie oscyloskop Joi (bez kolizji z VoightKampffWaveView)
    private class K2049ScopeCanvasView(context: Context) : View(context) {
        private var animating = false
        private var excited = false
        private var phase = 0f

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#070C11")
        }
        private val gridPaint = Paint().apply {
            color = Color.argb(32, 148, 163, 184)
            strokeWidth = 1f
        }
        private val amberWave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.2f
            color = Color.parseColor("#FF8C00")
        }
        private val cyanWave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.6f
            color = Color.parseColor("#22D3EE")
        }
        private val pathA = Path()
        private val pathB = Path()
        private val boxRect = RectF()

        fun setAnimating(active: Boolean) {
            animating = active
            if (active) invalidate()
        }

        fun setExcited(highEnergy: Boolean) {
            excited = highEnergy
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            boxRect.set(0f, 0f, w, h)
            canvas.drawRoundRect(boxRect, 14f, 14f, bgPaint)
            canvas.drawLine(0f, h * 0.5f, w, h * 0.5f, gridPaint)

            val amp = if (excited) h * 0.34f else h * 0.11f
            pathA.reset()
            pathB.reset()

            val steps = 48
            for (i in 0..steps) {
                val t = i.toFloat() / steps.toFloat()
                val x = t * w
                val env = sin(t * Math.PI).toFloat()
                val y1 = (h * 0.5f) + sin((t * 10f) + phase) * amp * env
                val y2 = (h * 0.5f) + sin((t * 8f) - phase * 1.3f + 0.9f) * (amp * 0.78f) * env
                if (i == 0) {
                    pathA.moveTo(x, y1)
                    pathB.moveTo(x, y2)
                } else {
                    pathA.lineTo(x, y1)
                    pathB.lineTo(x, y2)
                }
            }

            canvas.drawPath(pathB, cyanWave)
            canvas.drawPath(pathA, amberWave)

            if (animating) {
                phase += if (excited) 0.24f else 0.08f
                postInvalidateOnAnimation()
            }
        }
    }
}

// ============================================================================
// SILNIK LOGOTYPÓW I OKŁADEK HD (600x600 + WEKTORY RETINA + PAMIĘĆ LRU/DYSK)
// ============================================================================

private object K2049HdArtworkEngine {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val loaderPool = Executors.newFixedThreadPool(4)
    private var diskDir: File? = null

    private val memCache = object : LruCache<String, Bitmap>(28 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = max(1, value.byteCount / 1024)
    }

    fun init(ctx: Context) {
        if (diskDir == null) {
            val d = File(ctx.cacheDir, "hd_art_v5")
            if (!d.exists()) d.mkdirs()
            diskDir = d
        }
    }

    fun loadInto(target: ImageView, rawUrl: String, title: String, isPodcast: Boolean, cornerRadiusPx: Int) {
        val upgradedUrl = upgradeArtworkUrlToHd(rawUrl)
        val cacheKey = (if (isPodcast) "P_" else "R_") + normPlInternal(title) + "_" + upgradedUrl.hashCode() + "_" + cornerRadiusPx
        target.tag = cacheKey

        memCache.get(cacheKey)?.let { cached ->
            target.setImageBitmap(cached)
            return
        }

        // Natychmiastowy ostry wektor HD (szczególnie dla polskich stacji FM jak ZET, Eska, Plus, ZP, 357)
        val vectorHd = createRoundedBitmap(
            CarArtGenerator.renderBrandBitmap(title, isPodcast, sizePx = 384),
            cornerRadiusPx
        )
        target.setImageBitmap(vectorHd)

        // Dla znanych głównych stacji z pakietu zachowujemy krystaliczny logotyp wektorowy HD,
        // jeśli zewnętrzny URL jest pusty; dla podcastów i stacji online dociągamy okładkę 600x600 HD
        if (!upgradedUrl.startsWith("http")) {
            memCache.put(cacheKey, vectorHd)
            return
        }

        loaderPool.execute {
            val netBmp = loadOrDownloadHdBitmap(upgradedUrl)
            if (netBmp != null && netBmp.width >= 96 && netBmp.height >= 96) {
                val rounded = createRoundedBitmap(netBmp, cornerRadiusPx)
                memCache.put(cacheKey, rounded)
                mainHandler.post {
                    if (target.tag == cacheKey) {
                        target.setImageBitmap(rounded)
                    }
                }
            } else {
                memCache.put(cacheKey, vectorHd)
            }
        }
    }

    private fun upgradeArtworkUrlToHd(url: String): String {
        if (url.isBlank()) return ""
        return url.trim()
            .replace("100x100bb", "600x600bb")
            .replace("200x200bb", "600x600bb")
            .replace("170x170bb", "600x600bb")
    }

    private fun loadOrDownloadHdBitmap(url: String): Bitmap? {
        val dir = diskDir
        val fileHash = sha1Hex(url)
        val diskFile = if (dir != null) File(dir, fileHash + ".img") else null
        if (diskFile != null && diskFile.exists() && diskFile.length() > 512L) {
            BitmapFactory.decodeFile(diskFile.absolutePath)?.let { return it }
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5500
                readTimeout = 6500
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MajsterRadio/3.2 HD")
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.size < 400) return null
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val scaled = if (decoded.width > 600 || decoded.height > 600) {
                Bitmap.createScaledBitmap(decoded, 600, 600, true)
            } else {
                decoded
            }
            if (diskFile != null) {
                try {
                    FileOutputStream(diskFile).use { fos ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 90, fos)
                    }
                } catch (_: Throwable) {
                }
            }
            scaled
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun createRoundedBitmap(src: Bitmap, radiusPx: Int): Bitmap {
        val targetSize = 384
        val out = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val matrix = Matrix()
        val scale = max(targetSize.toFloat() / src.width.toFloat(), targetSize.toFloat() / src.height.toFloat())
        val dx = (targetSize - src.width * scale) * 0.5f
        val dy = (targetSize - src.height * scale) * 0.5f
        matrix.setScale(scale, scale)
        matrix.postTranslate(dx, dy)
        shader.setLocalMatrix(matrix)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.shader = shader
        }
        val scaledRadius = (radiusPx.toFloat() * 2.2f).coerceIn(14f, 64f)
        c.drawRoundRect(RectF(0f, 0f, targetSize.toFloat(), targetSize.toFloat()), scaledRadius, scaledRadius, paint)
        return out
    }

    private fun sha1Hex(input: String): String {
        return try {
            val md = MessageDigest.getInstance("SHA-1")
            val digest = md.digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format(Locale.US, "%02x", b))
            }
            sb.toString()
        } catch (_: Throwable) {
            abs(input.hashCode()).toString()
        }
    }
}

// ============================================================================
// BEZPIECZNY MOST DO JOIASSISTANT (ZERO RYZYKA BŁĘDÓW SYGNATUR PRZY KOMPILACJI)
// ============================================================================

private object K2049JoiReflectiveBridge {

    fun triggerVoiceListen(ctx: Context, onReply: (String) -> Unit) {
        try {
            JoiAssistant.triggerHeadsetTouchListen(ctx)
            onReply("Nasłuch Joi aktywny — mów teraz.")
            return
        } catch (_: Throwable) {
        }

        try {
            val cls = JoiAssistant::class.java
            val candidateNames = listOf(
                "startListening",
                "triggerManualListen",
                "triggerInteractiveListen",
                "listenOnce"
            )
            for (m in cls.methods) {
                if (candidateNames.contains(m.name) && m.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes.get(0))
                ) {
                    m.invoke(JoiAssistant, ctx)
                    onReply("Joi słucha...")
                    return
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun sendTextCommand(ctx: Context, text: String): Boolean {
        return try {
            val cls = JoiAssistant::class.java
            val textMethods = listOf("handleTextCommand", "processTextCommand", "handleCommand", "executeCommand", "onUserText")
            for (m in cls.methods) {
                if (textMethods.contains(m.name) && m.parameterTypes.size == 2) {
                    val p0 = m.parameterTypes.get(0)
                    val p1 = m.parameterTypes.get(1)
                    if (Context::class.java.isAssignableFrom(p0) && p1 == String::class.java) {
                        m.invoke(JoiAssistant, ctx, text)
                        return true
                    }
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }
}
