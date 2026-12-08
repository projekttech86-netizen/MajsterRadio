package pl.majsterradio

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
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
import android.net.Uri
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
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class MainActivity : Activity() {

    private enum class PrimarySection { RADIOS, PODCASTS, GLOBAL_SEARCH }

    private data class CategoryChip(
        val id: String,
        val label: String,
        val isFolderInService: Boolean = true
    )

    private val uiHandler = Handler(Looper.getMainLooper())
    private var browserFuture: ListenableFuture<MediaBrowser>? = null
    private var mediaBrowser: MediaBrowser? = null

    private var rootFavRadiosId: String? = null
    private var rootRecentRadiosId: String? = null
    private var rootAllRadiosId: String? = null
    private var rootPodcastsId: String? = null

    private var podFavFolderId: String? = null
    private var podRecentFolderId: String? = null
    private var podCatalogFolderId: String? = null

    private val radioCategoryChips = ArrayList<CategoryChip>()
    private val podcastCategoryChips = ArrayList<CategoryChip>()

    private var activeSection = PrimarySection.RADIOS
    private var selectedRadioChipId: String = ""
    private var selectedPodcastChipId: String = ""

    private var openedSubFolderId: String? = null
    private var openedSubFolderTitle: String? = null

    private val allLoadedItems = ArrayList<MediaItem>()
    private val visibleItems = ArrayList<MediaItem>()

    private var scopeCollapsed = false
    private var currentPlayingMediaId: String = ""
    private var isPlayerPlaying: Boolean = false

    // Widoki UI
    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var crtBackdrop: CrtNoirBackdropView
    private lateinit var scopeView: CompactVoightKampffView
    private lateinit var scopeBodyContainer: LinearLayout
    private lateinit var scopeCollapseBtn: TextView
    private lateinit var joiStateBadge: TextView
    private lateinit var joiMessageText: TextView
    private lateinit var joiInput: EditText
    private lateinit var muteSpeakerBtn: TextView
    private lateinit var noirSwitch: Switch
    private lateinit var noirSubLabel: TextView

    private lateinit var sectionTitleLabel: TextView
    private lateinit var sectionCountLabel: TextView
    private lateinit var backBanner: LinearLayout
    private lateinit var backBannerTitle: TextView
    private lateinit var chipRowLayout: LinearLayout
    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var catalogFilterInput: EditText
    private lateinit var catalogClearBtn: TextView
    private lateinit var loadingSpinner: ProgressBar
    private lateinit var emptyStateText: TextView

    private lateinit var stationGridView: GridView
    private lateinit var episodeListView: ListView
    private lateinit var gridAdapter: HdCatalogGridAdapter
    private lateinit var listAdapter: HdEpisodeListAdapter

    private lateinit var nowPlayingTitle: TextView
    private lateinit var nowPlayingSub: TextView
    private lateinit var nowPlayingLogo: ImageView
    private lateinit var favNowBtn: TextView
    private lateinit var skipBackBtn: TextView
    private lateinit var skipFwdBtn: TextView
    private lateinit var playPauseBtn: TextView
    private lateinit var gainSeekBar: SeekBar
    private lateinit var gainPercentText: TextView

    private lateinit var tabRadiosBtn: TextView
    private lateinit var tabPodcastsBtn: TextView
    private lateinit var tabSearchBtn: TextView

    private var searchDebounceRunnable: Runnable? = null

    private val voiceGuardReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncNoirSwitchState()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            isPlayerPlaying = isPlaying
            scopeView.setAudioActive(isPlaying)
            updateBottomDeckUi()
            gridAdapter.notifyDataSetChanged()
            listAdapter.notifyDataSetChanged()
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            updateBottomDeckUi()
            gridAdapter.notifyDataSetChanged()
            listAdapter.notifyDataSetChanged()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            currentPlayingMediaId = mediaItem?.mediaId.orEmpty()
            updateBottomDeckUi()
            gridAdapter.notifyDataSetChanged()
            listAdapter.notifyDataSetChanged()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)

        window.statusBarColor = Color.parseColor("#050A0E")
        window.navigationBarColor = Color.parseColor("#05080B")

        HdArtworkEngine.init(applicationContext)

        buildCompleteCrtUi()
        setupWindowInsets()
        syncMuteUi()
        syncNoirSwitchState()
        syncSystemVolumeToGainBar()

        val filter = IntentFilter("pl.majsterradio.VOICE_GUARD_CHANGED")
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(voiceGuardReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(voiceGuardReceiver, filter)
        }

        connectMediaBrowser()
    }

    override fun onStart() {
        super.onStart()
        crtBackdrop.setAnimating(true)
        scopeView.setAnimating(!scopeCollapsed)
        syncNoirSwitchState()
        syncSystemVolumeToGainBar()
    }

    override fun onStop() {
        crtBackdrop.setAnimating(false)
        scopeView.setAnimating(false)
        super.onStop()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(voiceGuardReceiver)
        } catch (_: Throwable) {
        }
        mediaBrowser?.removeListener(playerListener)
        browserFuture?.let { MediaBrowser.releaseFuture(it) }
        mediaBrowser = null
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (openedSubFolderId != null) {
            closeSubFolderAndRestoreCategory()
            return
        }
        super.onBackPressed()
    }

    // =========================================================================
    // BUDOWA KOMPLETNEGO INTERFEJSU CRT K-2049 (ZMNIEJSZONY OSCYLOSKOP + HD)
    // =========================================================================

    private fun buildCompleteCrtUi() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#050A0E"))
        }

        crtBackdrop = CrtNoirBackdropView(this)
        rootFrame.addView(
            crtBackdrop,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        mainColumn.addView(buildTopHeaderRow())
        mainColumn.addView(spaceV(dp(6)))
        mainColumn.addView(buildCompactVoightKampffCard())
        mainColumn.addView(spaceV(dp(8)))
        mainColumn.addView(buildCatalogHeaderAndFilters())
        mainColumn.addView(
            buildCenterCatalogViewport(),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        mainColumn.addView(spaceV(dp(6)))
        mainColumn.addView(buildBottomGainDeck())
        mainColumn.addView(spaceV(dp(6)))
        mainColumn.addView(buildBottomSectionTabs())

        rootFrame.addView(
            mainColumn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        setContentView(rootFrame)
        updateSectionTabVisuals()
    }

    private fun setupWindowInsets() {
        mainColumn.setOnApplyWindowInsetsListener { view, insets ->
            val topInset: Int
            val bottomInset: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime()
                )
                topInset = bars.top
                bottomInset = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                topInset = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottomInset = insets.systemWindowInsetBottom
            }
            view.setPadding(dp(12), topInset + dp(6), dp(12), bottomInset + dp(8))
            insets
        }
    }

    private fun buildTopHeaderRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Lewa kolumna: K-2049 // SPINNER AUDIO bez łamania pionowego liter
        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val brandLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val ledDot = View(this).apply {
            background = roundedBg("#FF8C00", "#FFAE42", dp(4), dp(1))
        }
        brandLine.addView(ledDot, LinearLayout.LayoutParams(dp(7), dp(16)).apply {
            marginEnd = dp(7)
        })

        val titleK = TextView(this).apply {
            text = "K-2049 "
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            isSingleLine = true
        }
        val slash = TextView(this).apply {
            text = "// "
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            isSingleLine = true
        }
        val spinnerLabel = TextView(this).apply {
            text = "SPINNER AUDIO"
            setTextColor(Color.parseColor("#E5EEF5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.05f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        brandLine.addView(titleK)
        brandLine.addView(slash)
        brandLine.addView(spinnerLabel)

        val subHud = TextView(this).apply {
            text = "LOCAL AI // JOI OFFLINE • HD CATALOG"
            setTextColor(Color.parseColor("#18C8C8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.07f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }

        leftCol.addView(brandLine)
        leftCol.addView(subHud)

        row.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Przycisk wyciszenia Joi
        muteSpeakerBtn = TextView(this).apply {
            text = "🔊"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = roundedBg("#101720", "#3D2B14", dp(18), dp(1))
            setOnClickListener {
                toggleJoiMute()
            }
        }
        row.addView(muteSpeakerBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply {
            marginEnd = dp(6)
        })

        // Kompaktowy przełącznik TRYB BUDOWA / JOI TŁO
        val noirBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg("#0E141B", "#3A2A16", dp(12), dp(1))
            setPadding(dp(8), dp(4), dp(6), dp(4))
        }

        val noirLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val noirTop = TextView(this).apply {
            text = "JOI TŁO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            isSingleLine = true
        }
        noirSubLabel = TextView(this).apply {
            text = "WYŁ."
            setTextColor(Color.parseColor("#7D8B99"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            typeface = Typeface.MONOSPACE
            isSingleLine = true
        }
        noirLabels.addView(noirTop)
        noirLabels.addView(noirSubLabel)

        noirSwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                toggleVoiceGuardService(isChecked)
            }
        }

        noirBox.addView(noirLabels, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(4) })
        noirBox.addView(noirSwitch)

        row.addView(noirBox)
        return row
    }

    private fun buildCompactVoightKampffCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#0C1016", "#4A2E10", dp(14), dp(1))
            setPadding(dp(10), dp(7), dp(10), dp(8))
        }

        // Górny mikro-wiersz nagłówka oscyloskopu
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val vkLabel = TextView(this).apply {
            text = "VOIGHT-KAMPFF // JOI OFFLINE"
            setTextColor(Color.parseColor("#E68A1E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.06f
            isSingleLine = true
        }
        topBar.addView(vkLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        joiStateBadge = TextView(this).apply {
            text = "STANDBY"
            setTextColor(Color.parseColor("#6E7B8B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(6), 0, dp(6), 0)
        }
        topBar.addView(joiStateBadge)

        scopeCollapseBtn = TextView(this).apply {
            text = "▴"
            setTextColor(Color.parseColor("#9BA8B5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(6), 0, dp(2), 0)
            setOnClickListener {
                scopeCollapsed = !scopeCollapsed
                scopeBodyContainer.visibility = if (scopeCollapsed) View.GONE else View.VISIBLE
                text = if (scopeCollapsed) "▾" else "▴"
                scopeView.setAnimating(!scopeCollapsed)
            }
        }
        topBar.addView(scopeCollapseBtn)
        card.addView(topBar)

        scopeBodyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Zdecydowanie mniejszy, panoramiczny oscyloskop CRT (34dp zamiast ~115dp)
        scopeView = CompactVoightKampffView(this)
        scopeBodyContainer.addView(
            scopeView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)).apply {
                topMargin = dp(5)
                bottomMargin = dp(5)
            }
        )

        joiMessageText = TextView(this).apply {
            text = "Hologram Joi gotowy. Kliknij MÓW lub wybierz z katalogu HD."
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        scopeBodyContainer.addView(joiMessageText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) })

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val micBtn = TextView(this).apply {
            text = "🎙️ MÓW"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FF981A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#1A130C", "#B8650B", dp(10), dp(1))
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener {
                triggerJoiMicSession()
            }
        }
        actionRow.addView(micBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(34)
        ).apply { marginEnd = dp(8) })

        joiInput = EditText(this).apply {
            hint = "Polecenie dla Joi lub nazwa..."
            setHintTextColor(Color.parseColor("#6A7685"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = roundedBg("#0A0F15", "#2D3947", dp(10), dp(1))
            setPadding(dp(10), 0, dp(10), 0)
            setOnEditorActionListener { _, actionId, event ->
                val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                    val cmd = text?.toString()?.trim().orEmpty()
                    if (cmd.isNotEmpty()) {
                        setText("")
                        hideKeyboard(this)
                        submitTextCommandToJoi(cmd)
                    }
                    true
                } else {
                    false
                }
            }
        }
        actionRow.addView(joiInput, LinearLayout.LayoutParams(0, dp(34), 1f))

        scopeBodyContainer.addView(actionRow)
        card.addView(scopeBodyContainer)
        return card
    }

    private fun buildCatalogHeaderAndFilters(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Wiersz tytułu sekcji + licznika pozycji + odświeżania
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        sectionTitleLabel = TextView(this).apply {
            text = "KATALOG RADIA // POLSKA HD"
            setTextColor(Color.parseColor("#8CA0B3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.09f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        titleRow.addView(sectionTitleLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        sectionCountLabel = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(6), 0, dp(6), 0)
        }
        titleRow.addView(sectionCountLabel)

        val refreshBtn = TextView(this).apply {
            text = "↻"
            setTextColor(Color.parseColor("#9FB1C4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(6), 0, dp(2), 0)
            setOnClickListener {
                reloadCurrentView()
            }
        }
        titleRow.addView(refreshBtn)
        wrap.addView(titleRow)

        // Poziomy pasek kategorii CRT (Ulubione / Ostatnio / Top 100 / Gatunki)
        chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        chipRowLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(5), 0, dp(5))
        }
        chipScroll.addView(chipRowLayout)
        wrap.addView(chipScroll)

        // Pasek szybkiego filtrowania i wyszukiwania online
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg("#0B1117", "#23303D", dp(10), dp(1))
            setPadding(dp(10), 0, dp(6), 0)
        }

        val lensIcon = TextView(this).apply {
            text = "🔍"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, 0, dp(6), 0)
        }
        searchBox.addView(lensIcon)

        catalogFilterInput = EditText(this).apply {
            hint = "Filtruj listę lub szukaj stacji / podcastu online..."
            setHintTextColor(Color.parseColor("#5F6E7E"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(0, 0, 0, 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString()?.trim().orEmpty()
                    catalogClearBtn.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                    onFilterOrSearchQueryChanged(q)
                }
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    hideKeyboard(this)
                    val q = text?.toString()?.trim().orEmpty()
                    if (q.length >= 2) executeLiveCatalogSearch(q)
                    true
                } else {
                    false
                }
            }
        }
        searchBox.addView(catalogFilterInput, LinearLayout.LayoutParams(0, dp(34), 1f))

        catalogClearBtn = TextView(this).apply {
            text = "✕"
            visibility = View.GONE
            setTextColor(Color.parseColor("#9BA8B5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                catalogFilterInput.setText("")
                hideKeyboard(catalogFilterInput)
            }
        }
        searchBox.addView(catalogClearBtn)
        wrap.addView(searchBox)

        // Pasek powrotu z otwartego kanału podcastowego / podfolderu
        backBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = roundedBg("#16120D", "#8F510D", dp(10), dp(1))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                closeSubFolderAndRestoreCategory()
            }
        }
        val backArrow = TextView(this).apply {
            text = "← WRÓĆ  //  "
            setTextColor(Color.parseColor("#FF981A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        backBannerTitle = TextView(this).apply {
            text = ""
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        backBanner.addView(backArrow)
        backBanner.addView(backBannerTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        wrap.addView(backBanner, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(5) })

        return wrap
    }

    private fun buildCenterCatalogViewport(): View {
        val container = FrameLayout(this).apply {
            setPadding(0, dp(6), 0, 0)
        }

        gridAdapter = HdCatalogGridAdapter()
        stationGridView = GridView(this).apply {
            numColumns = 2
            horizontalSpacing = dp(8)
            verticalSpacing = dp(8)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            clipToPadding = false
            selector = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
            adapter = gridAdapter
            setOnItemClickListener { _, _, position, _ ->
                val item = visibleItems.getOrNull(position) ?: return@setOnItemClickListener
                handleCatalogItemClicked(item)
            }
        }
        container.addView(
            stationGridView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        listAdapter = HdEpisodeListAdapter()
        episodeListView = ListView(this).apply {
            divider = null
            dividerHeight = dp(6)
            clipToPadding = false
            visibility = View.GONE
            selector = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
            adapter = listAdapter
            setOnItemClickListener { _, _, position, _ ->
                val item = visibleItems.getOrNull(position) ?: return@setOnItemClickListener
                handleCatalogItemClicked(item)
            }
        }
        container.addView(
            episodeListView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        loadingSpinner = ProgressBar(this).apply {
            visibility = View.GONE
        }
        container.addView(
            loadingSpinner,
            FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER)
        )

        emptyStateText = TextView(this).apply {
            text = "Brak pozycji w tym widoku."
            setTextColor(Color.parseColor("#7D8C9C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        container.addView(
            emptyStateText,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        return container
    }

    private fun buildBottomGainDeck(): View {
        val deck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#0C1016", "#6B3F0E", dp(15), dp(1))
            setPadding(dp(10), dp(7), dp(10), dp(8))
        }

        // Wiersz aktualnie granego radia / odcinka z miniaturą HD i przyciskami -15s / +30s / ★
        val nowRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        nowPlayingLogo = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(HdBrandBadgeRenderer.renderBadge("SPINNER", "K-2049", dp(34)))
        }
        nowRow.addView(nowPlayingLogo, LinearLayout.LayoutParams(dp(34), dp(34)).apply {
            marginEnd = dp(8)
        })

        val metaCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        nowPlayingTitle = TextView(this).apply {
            text = "Wybierz stację lub podcast"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        nowPlayingSub = TextView(this).apply {
            text = "SPINNER K-2049 // GOTOWY"
            setTextColor(Color.parseColor("#FF981A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        metaCol.addView(nowPlayingTitle)
        metaCol.addView(nowPlayingSub)
        nowRow.addView(metaCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        skipBackBtn = TextView(this).apply {
            text = "-15s"
            visibility = View.GONE
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            background = roundedBg("#131B24", "#2D3C4E", dp(8), dp(1))
            setPadding(dp(7), dp(4), dp(7), dp(4))
            setOnClickListener {
                val b = mediaBrowser ?: return@setOnClickListener
                b.seekTo(max(0L, b.currentPosition - 15_000L))
            }
        }
        nowRow.addView(skipBackBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(4) })

        skipFwdBtn = TextView(this).apply {
            text = "+30s"
            visibility = View.GONE
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            background = roundedBg("#131B24", "#2D3C4E", dp(8), dp(1))
            setPadding(dp(7), dp(4), dp(7), dp(4))
            setOnClickListener {
                val b = mediaBrowser ?: return@setOnClickListener
                b.seekTo(b.currentPosition + 30_000L)
            }
        }
        nowRow.addView(skipFwdBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(4) })

        favNowBtn = TextView(this).apply {
            text = "★"
            setTextColor(Color.parseColor("#FFB020"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            background = roundedBg("#141B24", "#3B2D1A", dp(8), dp(1))
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener {
                toggleFavoriteOnActiveSession()
            }
        }
        nowRow.addView(favNowBtn)
        deck.addView(nowRow)

        // Dolny rząd PLAY + suwak GAIN + procent głośności
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        playPauseBtn = TextView(this).apply {
            text = "► PLAY"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#291A09", "#DF7E0D", dp(11), dp(1))
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener {
                togglePlayback()
            }
        }
        ctrlRow.addView(playPauseBtn, LinearLayout.LayoutParams(
            dp(96),
            dp(36)
        ).apply { marginEnd = dp(10) })

        val gainText = TextView(this).apply {
            text = "GAIN"
            setTextColor(Color.parseColor("#6E7D8E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
        }
        ctrlRow.addView(gainText)

        gainSeekBar = SeekBar(this).apply {
            max = 100
            progress = 85
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    gainPercentText.text = "$progress%"
                    if (fromUser) {
                        applyGainToSystemVolume(progress)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        ctrlRow.addView(gainSeekBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        gainPercentText = TextView(this).apply {
            text = "85%"
            setTextColor(Color.parseColor("#FF8C00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        ctrlRow.addView(gainPercentText)

        deck.addView(ctrlRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        return deck
    }

    private fun buildBottomSectionTabs(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        tabRadiosBtn = createBottomTabButton("STACJE FM") {
            switchPrimarySection(PrimarySection.RADIOS)
        }
        tabPodcastsBtn = createBottomTabButton("PODCASTY") {
            switchPrimarySection(PrimarySection.PODCASTS)
        }
        tabSearchBtn = createBottomTabButton("SZUKAJ HD") {
            switchPrimarySection(PrimarySection.GLOBAL_SEARCH)
        }

        bar.addView(tabRadiosBtn, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        bar.addView(tabPodcastsBtn, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        bar.addView(tabSearchBtn, LinearLayout.LayoutParams(0, dp(38), 1f))
        return bar
    }

    private fun createBottomTabButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.06f
            setOnClickListener { onClick() }
        }
    }

    private fun updateSectionTabVisuals() {
        styleTabBtn(tabRadiosBtn, activeSection == PrimarySection.RADIOS)
        styleTabBtn(tabPodcastsBtn, activeSection == PrimarySection.PODCASTS)
        styleTabBtn(tabSearchBtn, activeSection == PrimarySection.GLOBAL_SEARCH)
    }

    private fun styleTabBtn(btn: TextView, selected: Boolean) {
        if (selected) {
            btn.setTextColor(Color.parseColor("#FF9A1F"))
            btn.background = roundedBg("#18120B", "#D9790B", dp(11), dp(1))
        } else {
            btn.setTextColor(Color.parseColor("#6E7D8C"))
            btn.background = roundedBg("#0B1016", "#1D2733", dp(11), dp(1))
        }
    }

    // =========================================================================
    // POŁĄCZENIE Z PLAYBACKSERVICE (MEDIABROWSER) + DYNAMICZNY KATALOG ONLINE
    // =========================================================================

    private fun connectMediaBrowser() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaBrowser.Builder(this, token)
            .setListener(object : MediaBrowser.Listener {
                override fun onSearchResultChanged(
                    browser: MediaBrowser,
                    query: String,
                    itemCount: Int,
                    params: androidx.media3.session.MediaLibraryService.LibraryParams?
                ) {
                    fetchSearchResultsFromBrowser(browser, query)
                }

                override fun onChildrenChanged(
                    browser: MediaBrowser,
                    parentId: String,
                    itemCount: Int,
                    params: androidx.media3.session.MediaLibraryService.LibraryParams?
                ) {
                    uiHandler.post {
                        val activeChip = if (activeSection == PrimarySection.RADIOS) selectedRadioChipId else selectedPodcastChipId
                        if (parentId == activeChip || parentId == openedSubFolderId) {
                            reloadCurrentView()
                        }
                    }
                }
            })
            .buildAsync()

        browserFuture = future
        future.addListener({
            try {
                val browser = future.get()
                mediaBrowser = browser
                browser.addListener(playerListener)
                isPlayerPlaying = browser.isPlaying
                currentPlayingMediaId = browser.currentMediaItem?.mediaId.orEmpty()
                scopeView.setAudioActive(isPlayerPlaying)
                updateBottomDeckUi()
                discoverLibraryStructure(browser)
            } catch (_: Throwable) {
                loadFallbackStaticCatalog()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun discoverLibraryStructure(browser: MediaBrowser) {
        setLoading(true)
        val rootFut = browser.getLibraryRoot(null)
        rootFut.addListener({
            try {
                val rootRes = rootFut.get()
                val rootId = rootRes.value?.mediaId ?: "ROOT"
                val tabsFut = browser.getChildren(rootId, 0, 20, null)
                tabsFut.addListener({
                    try {
                        val tabs = tabsFut.get().value.orEmpty()
                        for (t in tabs) {
                            val titleNorm = t.mediaMetadata.title?.toString()?.lowercase(Locale.ROOT).orEmpty()
                            when {
                                titleNorm.contains("ulub") -> rootFavRadiosId = t.mediaId
                                titleNorm.contains("ostat") -> rootRecentRadiosId = t.mediaId
                                titleNorm.contains("podcast") -> rootPodcastsId = t.mediaId
                                titleNorm.contains("radio") || titleNorm.contains("stacj") -> rootAllRadiosId = t.mediaId
                            }
                        }
                        buildRadioChipsAndDiscoverSubfolders(browser)
                        buildPodcastChipsAndDiscoverSubfolders(browser)
                    } catch (_: Throwable) {
                        loadFallbackStaticCatalog()
                    }
                }, ContextCompat.getMainExecutor(this))
            } catch (_: Throwable) {
                loadFallbackStaticCatalog()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun buildRadioChipsAndDiscoverSubfolders(browser: MediaBrowser) {
        radioCategoryChips.clear()
        rootFavRadiosId?.let { radioCategoryChips.add(CategoryChip(it, "★ ULUBIONE")) }
        rootRecentRadiosId?.let { radioCategoryChips.add(CategoryChip(it, "↺ OSTATNIO")) }

        val allId = rootAllRadiosId
        if (allId == null) {
            finishInitialChipLoad()
            return
        }

        val subFut = browser.getChildren(allId, 0, 60, null)
        subFut.addListener({
            try {
                val children = subFut.get().value.orEmpty()
                val subFolders = children.filter { it.mediaMetadata.isBrowsable == true }
                if (subFolders.isNotEmpty()) {
                    for (folder in subFolders) {
                        val rawTitle = folder.mediaMetadata.title?.toString()?.trim().orEmpty()
                        if (rawTitle.isNotEmpty()) {
                            radioCategoryChips.add(CategoryChip(folder.mediaId, shortenChipTitle(rawTitle)))
                        }
                    }
                } else {
                    radioCategoryChips.add(CategoryChip(allId, "WSZYSTKIE STACJE"))
                }
            } catch (_: Throwable) {
                radioCategoryChips.add(CategoryChip(allId, "WSZYSTKIE STACJE"))
            }
            if (selectedRadioChipId.isEmpty()) {
                // Domyślnie otwórz bogaty katalog Top PL lub Ulubione
                selectedRadioChipId = radioCategoryChips.firstOrNull {
                    it.label.contains("TOP", ignoreCase = true)
                }?.id ?: radioCategoryChips.firstOrNull()?.id.orEmpty()
            }
            finishInitialChipLoad()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun buildPodcastChipsAndDiscoverSubfolders(browser: MediaBrowser) {
        podcastCategoryChips.clear()
        val podRoot = rootPodcastsId ?: return

        val podFut = browser.getChildren(podRoot, 0, 30, null)
        podFut.addListener({
            try {
                val podMenus = podFut.get().value.orEmpty()
                for (m in podMenus) {
                    val t = m.mediaMetadata.title?.toString()?.lowercase(Locale.ROOT).orEmpty()
                    when {
                        t.contains("ulub") -> {
                            podFavFolderId = m.mediaId
                            podcastCategoryChips.add(CategoryChip(m.mediaId, "★ ULUBIONE"))
                        }
                        t.contains("ostat") || t.contains("wzn") -> {
                            podRecentFolderId = m.mediaId
                            podcastCategoryChips.add(CategoryChip(m.mediaId, "↺ WZNÓW ODCINKI"))
                        }
                        t.contains("katalog") -> {
                            podCatalogFolderId = m.mediaId
                        }
                    }
                }

                val catId = podCatalogFolderId
                if (catId != null) {
                    val catChildrenFut = browser.getChildren(catId, 0, 40, null)
                    catChildrenFut.addListener({
                        try {
                            val catChildren = catChildrenFut.get().value.orEmpty()
                            val subFolders = catChildren.filter { it.mediaMetadata.isBrowsable == true }
                            if (subFolders.isNotEmpty() && catChildren.any {
                                    val n = it.mediaMetadata.title?.toString().orEmpty()
                                    n.contains("Top", true) || n.contains("Nauka", true) || n.contains("Historia", true) || n.contains("Geopolityka", true)
                                }
                            ) {
                                for (sf in subFolders) {
                                    val label = sf.mediaMetadata.title?.toString()?.trim().orEmpty()
                                    if (label.isNotEmpty()) {
                                        podcastCategoryChips.add(CategoryChip(sf.mediaId, shortenChipTitle(label)))
                                    }
                                }
                            } else {
                                podcastCategoryChips.add(CategoryChip(catId, "PEŁNY KATALOG"))
                            }
                        } catch (_: Throwable) {
                            podcastCategoryChips.add(CategoryChip(catId, "PEŁNY KATALOG"))
                        }
                        if (selectedPodcastChipId.isEmpty()) {
                            selectedPodcastChipId = podcastCategoryChips.firstOrNull {
                                it.label.contains("TOP", ignoreCase = true)
                            }?.id ?: podcastCategoryChips.firstOrNull()?.id.orEmpty()
                        }
                        if (activeSection == PrimarySection.PODCASTS) {
                            renderCategoryChips()
                            loadCategoryItems(selectedPodcastChipId)
                        }
                    }, ContextCompat.getMainExecutor(this))
                }
            } catch (_: Throwable) {
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun finishInitialChipLoad() {
        renderCategoryChips()
        if (selectedRadioChipId.isNotEmpty()) {
            loadCategoryItems(selectedRadioChipId)
        } else {
            loadFallbackStaticCatalog()
        }
    }

    private fun shortenChipTitle(raw: String): String {
        val cleaned = raw
            .replace(" — Ranking", "", ignoreCase = true)
            .replace(" i Alternatywa", "", ignoreCase = true)
            .replace(" / Złote Hity", "", ignoreCase = true)
            .replace(" i Klubowe", "", ignoreCase = true)
            .replace(" i Publicystyka", "", ignoreCase = true)
            .replace(" i Klasyka", "", ignoreCase = true)
            .replace("Stacje ", "", ignoreCase = true)
            .trim()
        return cleaned.uppercase(Locale.forLanguageTag("pl-PL"))
    }

    private fun switchPrimarySection(section: PrimarySection) {
        activeSection = section
        openedSubFolderId = null
        openedSubFolderTitle = null
        backBanner.visibility = View.GONE
        updateSectionTabVisuals()

        when (section) {
            PrimarySection.RADIOS -> {
                sectionTitleLabel.text = "KATALOG RADIA // POLSKA HD"
                catalogFilterInput.hint = "Filtruj stacje lub wpisz nazwę stacji online..."
                chipScroll.visibility = View.VISIBLE
                renderCategoryChips()
                if (selectedRadioChipId.isNotEmpty()) {
                    loadCategoryItems(selectedRadioChipId)
                }
            }
            PrimarySection.PODCASTS -> {
                sectionTitleLabel.text = "KATALOG PODCASTÓW // POLSKA HD"
                catalogFilterInput.hint = "Filtruj kanały lub szukaj podcastu..."
                chipScroll.visibility = View.VISIBLE
                renderCategoryChips()
                if (selectedPodcastChipId.isNotEmpty()) {
                    loadCategoryItems(selectedPodcastChipId)
                }
            }
            PrimarySection.GLOBAL_SEARCH -> {
                sectionTitleLabel.text = "WYSZUKIWARKA GLOBALNA // RADIO + PODCASTY"
                catalogFilterInput.hint = "Wpisz np. ZET, RMF, Kryminatorium, Górczyk..."
                chipScroll.visibility = View.GONE
                val currentQ = catalogFilterInput.text?.toString()?.trim().orEmpty()
                if (currentQ.length >= 2) {
                    executeLiveCatalogSearch(currentQ)
                } else {
                    catalogFilterInput.requestFocus()
                    showKeyboard(catalogFilterInput)
                }
            }
        }
    }

    private fun renderCategoryChips() {
        chipRowLayout.removeAllViews()
        val chips = when (activeSection) {
            PrimarySection.RADIOS -> radioCategoryChips
            PrimarySection.PODCASTS -> podcastCategoryChips
            PrimarySection.GLOBAL_SEARCH -> emptyList()
        }
        val activeId = if (activeSection == PrimarySection.RADIOS) selectedRadioChipId else selectedPodcastChipId

        for (chip in chips) {
            val isSelected = chip.id == activeId && openedSubFolderId == null
            val pill = TextView(this).apply {
                text = chip.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                if (isSelected) {
                    setTextColor(Color.parseColor("#FF9E26"))
                    background = roundedBg("#1E150B", "#D9790B", dp(14), dp(1))
                } else {
                    setTextColor(Color.parseColor("#90A0B0"))
                    background = roundedBg("#0D131A", "#222F3D", dp(14), dp(1))
                }
                setOnClickListener {
                    openedSubFolderId = null
                    openedSubFolderTitle = null
                    backBanner.visibility = View.GONE
                    if (activeSection == PrimarySection.RADIOS) {
                        selectedRadioChipId = chip.id
                    } else if (activeSection == PrimarySection.PODCASTS) {
                        selectedPodcastChipId = chip.id
                    }
                    renderCategoryChips()
                    loadCategoryItems(chip.id)
                }
            }
            chipRowLayout.addView(pill, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
        }
    }

    private fun reloadCurrentView() {
        val q = catalogFilterInput.text?.toString()?.trim().orEmpty()
        if (activeSection == PrimarySection.GLOBAL_SEARCH && q.length >= 2) {
            executeLiveCatalogSearch(q)
            return
        }
        val subId = openedSubFolderId
        if (subId != null) {
            loadSubFolderItems(subId, openedSubFolderTitle.orEmpty())
            return
        }
        val chipId = if (activeSection == PrimarySection.RADIOS) selectedRadioChipId else selectedPodcastChipId
        if (chipId.isNotEmpty()) {
            loadCategoryItems(chipId)
        }
    }

    private fun loadCategoryItems(parentId: String) {
        val browser = mediaBrowser
        if (browser == null) {
            loadFallbackStaticCatalog()
            return
        }
        setLoading(true)
        val fut = browser.getChildren(parentId, 0, 150, null)
        fut.addListener({
            try {
                val res = fut.get()
                val items = if (res.resultCode == LibraryResult.RESULT_SUCCESS) {
                    res.value.orEmpty()
                } else {
                    emptyList()
                }
                allLoadedItems.clear()
                allLoadedItems.addAll(items)
                setLoading(false)
                val useEpisodeList = (activeSection == PrimarySection.PODCASTS && parentId == podRecentFolderId)
                applyLocalFilterAndDisplay(forceListMode = useEpisodeList)
            } catch (_: Throwable) {
                setLoading(false)
                applyLocalFilterAndDisplay(forceListMode = false)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun loadSubFolderItems(folderId: String, folderTitle: String) {
        val browser = mediaBrowser ?: return
        openedSubFolderId = folderId
        openedSubFolderTitle = folderTitle
        backBannerTitle.text = folderTitle
        backBanner.visibility = View.VISIBLE
        renderCategoryChips()

        setLoading(true)
        val fut = browser.getChildren(folderId, 0, 150, null)
        fut.addListener({
            try {
                val res = fut.get()
                val items = if (res.resultCode == LibraryResult.RESULT_SUCCESS) {
                    res.value.orEmpty()
                } else {
                    emptyList()
                }
                allLoadedItems.clear()
                allLoadedItems.addAll(items)
                setLoading(false)
                // Jeśli elementy są odcinkami podcastu (playable wewnątrz kanału podcastu), pokaż pełną listę odcinków
                val mostlyEpisodes = activeSection == PrimarySection.PODCASTS &&
                    items.any { it.mediaMetadata.isPlayable == true }
                applyLocalFilterAndDisplay(forceListMode = mostlyEpisodes)
            } catch (_: Throwable) {
                setLoading(false)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun closeSubFolderAndRestoreCategory() {
        openedSubFolderId = null
        openedSubFolderTitle = null
        backBanner.visibility = View.GONE
        renderCategoryChips()
        val chipId = if (activeSection == PrimarySection.RADIOS) selectedRadioChipId else selectedPodcastChipId
        if (chipId.isNotEmpty()) {
            loadCategoryItems(chipId)
        }
    }

    private fun onFilterOrSearchQueryChanged(query: String) {
        searchDebounceRunnable?.let { uiHandler.removeCallbacks(it) }
        if (query.isEmpty()) {
            if (activeSection == PrimarySection.GLOBAL_SEARCH) {
                allLoadedItems.clear()
                applyLocalFilterAndDisplay(forceListMode = true)
            } else {
                applyLocalFilterAndDisplay(forceListMode = openedSubFolderId != null && activeSection == PrimarySection.PODCASTS)
            }
            return
        }

        // Natychmiastowe filtrowanie lokalne załadowanej listy
        applyLocalFilterAndDisplay(
            forceListMode = (activeSection == PrimarySection.GLOBAL_SEARCH) ||
                (openedSubFolderId != null && activeSection == PrimarySection.PODCASTS)
        )

        // Jeśli mało dopasowań lokalnych lub tryb SZUKAJ HD -> dociągnij wyniki online z PlaybackService
        if (query.length >= 2 && (activeSection == PrimarySection.GLOBAL_SEARCH || visibleItems.size < 4)) {
            val r = Runnable { executeLiveCatalogSearch(query) }
            searchDebounceRunnable = r
            uiHandler.postDelayed(r, 420L)
        }
    }

    private fun executeLiveCatalogSearch(query: String) {
        val browser = mediaBrowser ?: return
        setLoading(true)
        val searchFut = browser.search(query, null)
        searchFut.addListener({
            fetchSearchResultsFromBrowser(browser, query)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun fetchSearchResultsFromBrowser(browser: MediaBrowser, query: String) {
        val resFut = browser.getSearchResult(query, 0, 80, null)
        resFut.addListener({
            try {
                val res = resFut.get()
                val items = res.value.orEmpty()
                if (items.isNotEmpty()) {
                    allLoadedItems.clear()
                    allLoadedItems.addAll(items)
                }
                setLoading(false)
                applyLocalFilterAndDisplay(
                    forceListMode = activeSection == PrimarySection.GLOBAL_SEARCH,
                    skipQueryFilter = true
                )
            } catch (_: Throwable) {
                setLoading(false)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun applyLocalFilterAndDisplay(
        forceListMode: Boolean,
        skipQueryFilter: Boolean = false
    ) {
        val q = catalogFilterInput.text?.toString()?.trim()?.lowercase(Locale.forLanguageTag("pl-PL")).orEmpty()
        visibleItems.clear()

        if (q.isEmpty() || skipQueryFilter) {
            visibleItems.addAll(allLoadedItems)
        } else {
            for (item in allLoadedItems) {
                val t = item.mediaMetadata.title?.toString()?.lowercase(Locale.forLanguageTag("pl-PL")).orEmpty()
                val sub = (item.mediaMetadata.subtitle ?: item.mediaMetadata.artist)?.toString()
                    ?.lowercase(Locale.forLanguageTag("pl-PL")).orEmpty()
                if (t.contains(q) || sub.contains(q)) {
                    visibleItems.add(item)
                }
            }
        }

        sectionCountLabel.text = if (visibleItems.isNotEmpty()) "${visibleItems.size} POZ." else ""

        if (visibleItems.isEmpty()) {
            stationGridView.visibility = View.GONE
            episodeListView.visibility = View.GONE
            emptyStateText.visibility = if (loadingSpinner.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        } else {
            emptyStateText.visibility = View.GONE
            if (forceListMode) {
                stationGridView.visibility = View.GONE
                episodeListView.visibility = View.VISIBLE
                listAdapter.notifyDataSetChanged()
            } else {
                episodeListView.visibility = View.GONE
                stationGridView.visibility = View.VISIBLE
                gridAdapter.notifyDataSetChanged()
            }
        }
    }

    private fun loadFallbackStaticCatalog() {
        setLoading(false)
        allLoadedItems.clear()
        for (r in Catalog.radios) {
            val md = MediaMetadata.Builder()
                .setTitle(r.name)
                .setSubtitle(r.subtitle)
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .build()
            allLoadedItems.add(
                MediaItem.Builder()
                    .setMediaId("radio:${r.code}")
                    .setMediaMetadata(md)
                    .build()
            )
        }
        applyLocalFilterAndDisplay(forceListMode = false)
    }

    private fun handleCatalogItemClicked(item: MediaItem) {
        val md = item.mediaMetadata
        if (md.isBrowsable == true && md.isPlayable != true) {
            loadSubFolderItems(item.mediaId, md.title?.toString() ?: "Katalog")
            return
        }

        val browser = mediaBrowser ?: return
        currentPlayingMediaId = item.mediaId
        joiStateBadge.text = "PLAY"
        joiMessageText.text = "Uruchamiam: ${md.title ?: item.mediaId}"

        val playItem = MediaItem.Builder()
            .setMediaId(item.mediaId)
            .setMediaMetadata(md)
            .build()

        browser.setMediaItem(playItem)
        browser.prepare()
        browser.play()
        updateBottomDeckUi()
        gridAdapter.notifyDataSetChanged()
        listAdapter.notifyDataSetChanged()
    }

    private fun togglePlayback() {
        val browser = mediaBrowser ?: return
        if (browser.isPlaying) {
            browser.pause()
        } else {
            if (browser.currentMediaItem == null && visibleItems.isNotEmpty()) {
                val firstPlayable = visibleItems.firstOrNull { it.mediaMetadata.isPlayable == true }
                if (firstPlayable != null) {
                    handleCatalogItemClicked(firstPlayable)
                    return
                }
            }
            browser.play()
        }
    }

    private fun toggleFavoriteOnActiveSession() {
        val browser = mediaBrowser ?: return
        val cmd = SessionCommand("ACTION_TOGGLE_FAVORITE", Bundle.EMPTY)
        val fut = browser.sendCustomCommand(cmd, Bundle.EMPTY)
        fut.addListener({
            joiMessageText.text = "Zaktualizowano listę ★ Ulubione."
            val activeChip = if (activeSection == PrimarySection.RADIOS) selectedRadioChipId else selectedPodcastChipId
            if (activeChip == rootFavRadiosId || activeChip == podFavFolderId) {
                reloadCurrentView()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun updateBottomDeckUi() {
        val browser = mediaBrowser
        val md = browser?.mediaMetadata
        val item = browser?.currentMediaItem

        val title = md?.title?.toString()?.takeIf { it.isNotBlank() }
            ?: item?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() }
            ?: "Wybierz stację lub podcast"

        val subtitle = (md?.subtitle ?: md?.artist ?: md?.station)?.toString()?.takeIf { it.isNotBlank() }
            ?: if (isPlayerPlaying) "NA ŻYWO // ODTWARZANIE" else "GOTOWY // SPINNER K-2049"

        nowPlayingTitle.text = title
        nowPlayingSub.text = subtitle
        playPauseBtn.text = if (isPlayerPlaying) "❚❚ PAUZA" else "► PLAY"

        val mediaId = item?.mediaId.orEmpty()
        val isPodcastTrack = mediaId.contains("pod", ignoreCase = true) ||
            (browser != null && browser.duration > 60_000L && !browser.isCurrentMediaItemLive)

        skipBackBtn.visibility = if (isPodcastTrack) View.VISIBLE else View.GONE
        skipFwdBtn.visibility = if (isPodcastTrack) View.VISIBLE else View.GONE

        HdArtworkEngine.bindArtwork(
            imageView = nowPlayingLogo,
            mediaId = mediaId.ifEmpty { "now:$title" },
            title = title,
            subtitle = subtitle,
            artworkUri = md?.artworkUri ?: item?.mediaMetadata?.artworkUri,
            isPodcast = isPodcastTrack,
            targetPx = dp(40)
        )
    }

    private fun setLoading(loading: Boolean) {
        loadingSpinner.visibility = if (loading) View.VISIBLE else View.GONE
        if (loading) {
            emptyStateText.visibility = View.GONE
        }
    }

    // =========================================================================
    // INTEGRACJA Z JOI (MÓW / TEKST / WYCISZENIE / TRYB NOIR) + GŁOŚNOŚĆ GAIN
    // =========================================================================

    private fun triggerJoiMicSession() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2049)
            joiMessageText.text = "Przyznaj dostęp do mikrofonu i kliknij 🎙️ MÓW ponownie."
            return
        }

        joiStateBadge.text = "NASŁUCH"
        joiStateBadge.setTextColor(Color.parseColor("#00E5FF"))
        joiMessageText.text = "Joi słucha... Powiedz stację, podcast lub komendę."
        scopeView.boostPulse()

        val invoked = JoiReflectiveBridge.invokeMicListen(this)
        if (!invoked) {
            joiMessageText.text = "Asystent Joi aktywowany — wypowiedz polecenie."
        }

        uiHandler.postDelayed({
            joiStateBadge.text = "STANDBY"
            joiStateBadge.setTextColor(Color.parseColor("#6E7B8B"))
        }, 6200L)
    }

    private fun submitTextCommandToJoi(command: String) {
        joiStateBadge.text = "ANALIZA"
        joiStateBadge.setTextColor(Color.parseColor("#FF981A"))
        joiMessageText.text = "» $command"
        scopeView.boostPulse()

        val norm = command.lowercase(Locale.forLanguageTag("pl-PL")).trim()
        when {
            norm == "stop" || norm == "pauza" || norm == "zatrzymaj" -> {
                mediaBrowser?.pause()
                joiMessageText.text = "Wstrzymano odtwarzanie."
                return
            }
            norm == "start" || norm == "wznów" || norm == "graj" -> {
                mediaBrowser?.play()
                joiMessageText.text = "Wznowiono odtwarzanie."
                return
            }
            norm.contains("następn") || norm == "dalej" -> {
                mediaBrowser?.seekToNext()
                return
            }
            norm.contains("poprzedn") -> {
                mediaBrowser?.seekToPrevious()
                return
            }
        }

        val handledByJoi = JoiReflectiveBridge.invokeTextCommand(this, command)
        if (!handledByJoi) {
            switchPrimarySection(PrimarySection.GLOBAL_SEARCH)
            catalogFilterInput.setText(command)
            executeLiveCatalogSearch(command)
        }

        uiHandler.postDelayed({
            joiStateBadge.text = "STANDBY"
            joiStateBadge.setTextColor(Color.parseColor("#6E7B8B"))
        }, 3000L)
    }

    private fun toggleJoiMute() {
        val prefs = getSharedPreferences("majster_prefs", Context.MODE_PRIVATE)
        val nowMuted = !prefs.getBoolean("joi_muted", false)
        prefs.edit().putBoolean("joi_muted", nowMuted).apply()
        JoiReflectiveBridge.invokeSetMuted(nowMuted)
        syncMuteUi()
        joiMessageText.text = if (nowMuted) "Głos Joi wyciszony (tryb cichy)." else "Głos Joi aktywny."
    }

    private fun syncMuteUi() {
        val prefs = getSharedPreferences("majster_prefs", Context.MODE_PRIVATE)
        val muted = prefs.getBoolean("joi_muted", false)
        muteSpeakerBtn.text = if (muted) "🔇" else "🔊"
        muteSpeakerBtn.background = if (muted) {
            roundedBg("#261214", "#A83232", dp(18), dp(1))
        } else {
            roundedBg("#101720", "#3D2B14", dp(18), dp(1))
        }
    }

    private fun toggleVoiceGuardService(enable: Boolean) {
        val prefs = getSharedPreferences("majster_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("voice_guard_enabled", enable).apply()
        val svcIntent = Intent(this, VoiceGuardService::class.java)
        try {
            if (enable) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2050)
                    noirSwitch.isChecked = false
                    return
                }
                ContextCompat.startForegroundService(this, svcIntent)
                noirSubLabel.text = "AKTYWNY"
                noirSubLabel.setTextColor(Color.parseColor("#18C8C8"))
            } else {
                stopService(svcIntent)
                noirSubLabel.text = "WYŁ."
                noirSubLabel.setTextColor(Color.parseColor("#7D8B99"))
            }
        } catch (_: Throwable) {
        }
    }

    private fun syncNoirSwitchState() {
        val prefs = getSharedPreferences("majster_prefs", Context.MODE_PRIVATE)
        val active = prefs.getBoolean("voice_guard_enabled", false)
        noirSwitch.setOnCheckedChangeListener(null)
        noirSwitch.isChecked = active
        noirSubLabel.text = if (active) "AKTYWNY" else "WYŁ."
        noirSubLabel.setTextColor(
            if (active) Color.parseColor("#18C8C8") else Color.parseColor("#7D8B99")
        )
        noirSwitch.setOnCheckedChangeListener { _, isChecked ->
            toggleVoiceGuardService(isChecked)
        }
    }

    private fun syncSystemVolumeToGainBar() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val pct = ((curVol.toFloat() / maxVol.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
        gainSeekBar.progress = pct
        gainPercentText.text = "$pct%"
    }

    private fun applyGainToSystemVolume(percent: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = ((percent / 100f) * maxVol).roundToInt().coerceIn(0, maxVol)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
    }

    // =========================================================================
    // ADAPTERY SIATKI HD (2 KOLUMNY) I LISTY ODCINKÓW HD
    // =========================================================================

    private inner class HdCatalogGridAdapter : BaseAdapter() {
        override fun getCount(): Int = visibleItems.size
        override fun getItem(position: Int): Any = visibleItems[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val holder: GridCardHolder
            val cardView: LinearLayout

            if (convertView == null) {
                cardView = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(9), dp(9), dp(9), dp(9))
                    layoutParams = AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(68)
                    )
                }

                val logoImg = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                cardView.addView(logoImg, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                    marginEnd = dp(9)
                })

                val textCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val titleTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                val subTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor("#E0841B"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                    typeface = Typeface.MONOSPACE
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
                textCol.addView(titleTv)
                textCol.addView(subTv)
                cardView.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                holder = GridCardHolder(cardView, logoImg, titleTv, subTv)
                cardView.tag = holder
            } else {
                cardView = convertView as LinearLayout
                holder = cardView.tag as GridCardHolder
            }

            val item = visibleItems.getOrNull(position) ?: return cardView
            val md = item.mediaMetadata
            val title = md.title?.toString()?.trim().orEmpty().ifEmpty { item.mediaId }
            val sub = (md.subtitle ?: md.artist ?: md.station)?.toString()?.trim().orEmpty()
                .ifEmpty { if (md.isBrowsable == true) "OTWÓRZ KANAŁ »" else "STRUMIEŃ HD" }

            val isPlayingThis = item.mediaId == currentPlayingMediaId && currentPlayingMediaId.isNotEmpty()
            cardView.background = if (isPlayingThis) {
                roundedBg("#19140E", "#FF9419", dp(14), dp(1))
            } else {
                roundedBg("#0E131B", "#1E2A38", dp(14), dp(1))
            }

            holder.titleTv.text = title
            holder.subTv.text = sub.uppercase(Locale.forLanguageTag("pl-PL"))
            holder.subTv.setTextColor(
                HdBrandBadgeRenderer.resolveAccentColor(title, isPlayingThis)
            )

            val isPodcastItem = activeSection == PrimarySection.PODCASTS ||
                item.mediaId.contains("pod", ignoreCase = true)

            HdArtworkEngine.bindArtwork(
                imageView = holder.logoImg,
                mediaId = item.mediaId,
                title = title,
                subtitle = sub,
                artworkUri = md.artworkUri,
                isPodcast = isPodcastItem,
                targetPx = dp(56)
            )

            return cardView
        }
    }

    private data class GridCardHolder(
        val root: LinearLayout,
        val logoImg: ImageView,
        val titleTv: TextView,
        val subTv: TextView
    )

    private inner class HdEpisodeListAdapter : BaseAdapter() {
        override fun getCount(): Int = visibleItems.size
        override fun getItem(position: Int): Any = visibleItems[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val holder: ListRowHolder
            val rowView: LinearLayout

            if (convertView == null) {
                rowView = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                }

                val coverImg = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                rowView.addView(coverImg, LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                    marginEnd = dp(10)
                })

                val textCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val titleTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                val subTv = TextView(this@MainActivity).apply {
                    setTextColor(Color.parseColor("#18C8C8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.MONOSPACE
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
                textCol.addView(titleTv)
                textCol.addView(subTv)
                rowView.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                val playBadge = TextView(this@MainActivity).apply {
                    text = "►"
                    setTextColor(Color.parseColor("#FF981A"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(dp(8), 0, dp(4), 0)
                }
                rowView.addView(playBadge)

                holder = ListRowHolder(rowView, coverImg, titleTv, subTv, playBadge)
                rowView.tag = holder
            } else {
                rowView = convertView as LinearLayout
                holder = rowView.tag as ListRowHolder
            }

            val item = visibleItems.getOrNull(position) ?: return rowView
            val md = item.mediaMetadata
            val title = md.title?.toString()?.trim().orEmpty().ifEmpty { item.mediaId }
            val sub = (md.subtitle ?: md.artist ?: md.description)?.toString()?.trim().orEmpty()
                .ifEmpty { if (md.isBrowsable == true) "KANAŁ PODCASTU — OTWÓRZ ODCINKI" else "ODCINEK AUDIO" }

            val isPlayingThis = item.mediaId == currentPlayingMediaId && currentPlayingMediaId.isNotEmpty()
            rowView.background = if (isPlayingThis) {
                roundedBg("#1A140D", "#FF9419", dp(12), dp(1))
            } else {
                roundedBg("#0D131A", "#1D2936", dp(12), dp(1))
            }

            holder.titleTv.text = title
            holder.subTv.text = sub
            holder.playBadge.text = if (md.isBrowsable == true && md.isPlayable != true) "»" else if (isPlayingThis) "❚❚" else "►"

            val isPodcast = item.mediaId.contains("pod", ignoreCase = true) || activeSection == PrimarySection.PODCASTS
            HdArtworkEngine.bindArtwork(
                imageView = holder.coverImg,
                mediaId = item.mediaId,
                title = openedSubFolderTitle ?: title,
                subtitle = sub,
                artworkUri = md.artworkUri,
                isPodcast = isPodcast,
                targetPx = dp(54)
            )

            return rowView
        }
    }

    private data class ListRowHolder(
        val root: LinearLayout,
        val coverImg: ImageView,
        val titleTv: TextView,
        val subTv: TextView,
        val playBadge: TextView
    )

    // =========================================================================
    // NARZĘDZIA POMOCNICZE UI
    // =========================================================================

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).roundToInt()
    }

    private fun spaceV(heightPx: Int): View {
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx)
        }
    }

    private fun roundedBg(fillHex: String, strokeHex: String, radiusPx: Int, strokePx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(strokePx, Color.parseColor(strokeHex))
        }
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun showKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }
}

// =============================================================================
// BEZPIECZNY MOST DO JOIASSISTANT (WYWOŁANIA BEZ RYZYKA BŁĘDÓW SYGNATURY)
// =============================================================================

private object JoiReflectiveBridge {
    fun invokeMicListen(context: Context): Boolean {
        val cls = JoiAssistant::class.java
        val instance = runCatching { cls.getField("INSTANCE").get(null) }.getOrNull() ?: return false
        val candidateNames = listOf(
            "triggerHeadsetTouchListen",
            "triggerManualListen",
            "startManualListen",
            "startListening",
            "listenOnce",
            "triggerVoiceSession"
        )
        for (name in candidateNames) {
            for (m in cls.methods) {
                if (m.name == name && m.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(m.parameterTypes[0])
                ) {
                    return runCatching {
                        m.invoke(instance, context)
                        true
                    }.getOrDefault(false)
                }
            }
        }
        return false
    }

    fun invokeTextCommand(context: Context, command: String): Boolean {
        val cls = JoiAssistant::class.java
        val instance = runCatching { cls.getField("INSTANCE").get(null) }.getOrNull() ?: return false
        val candidateNames = listOf(
            "handleTextCommand",
            "processTextCommand",
            "executeTextCommand",
            "onUserTextCommand",
            "handleCommand",
            "submitCommand"
        )
        for (name in candidateNames) {
            for (m in cls.methods) {
                val p = m.parameterTypes
                if (m.name == name && p.size == 2 &&
                    Context::class.java.isAssignableFrom(p[0]) &&
                    p == String::class.java
                ) {
                    return runCatching {
                        m.invoke(instance, context, command)
                        true
                    }.getOrDefault(false)
                }
            }
        }
        return false
    }

    fun invokeSetMuted(muted: Boolean) {
        val cls = JoiAssistant::class.java
        val instance = runCatching { cls.getField("INSTANCE").get(null) }.getOrNull() ?: return
        for (m in cls.methods) {
            if ((m.name == "setMuted" || m.name == "setSilent") &&
                m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == Boolean::class.javaPrimitiveType
            ) {
                runCatching { m.invoke(instance, muted) }
                return
            }
        }
    }
}

// =============================================================================
// SILNIK LOGOTYPÓW I OKŁADEK HD (600x600 APPLE/RADIO-BROWSER + WEKTOR HD)
// =============================================================================

private object HdArtworkEngine {
    private val ioPool = Executors.newFixedThreadPool(4)
    private val inFlightKeys = ConcurrentHashMap.newKeySet<String>()
    private val discoveredUrlCache = ConcurrentHashMap<String, String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var diskDir: File? = null

    private val memoryCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    fun init(context: Context) {
        val dir = File(context.cacheDir, "majster_hd_logos_v2")
        if (!dir.exists()) dir.mkdirs()
        diskDir = dir
    }

    fun bindArtwork(
        imageView: ImageView,
        mediaId: String,
        title: String,
        subtitle: String,
        artworkUri: Uri?,
        isPodcast: Boolean,
        targetPx: Int
    ) {
        val renderSize = max(targetPx * 2, 168)
        val cacheKey = "${hashKey(mediaId + "|" + title)}_$renderSize"
        imageView.tag = cacheKey

        memoryCache.get(cacheKey)?.let { cached ->
            imageView.setImageBitmap(cached)
            return
        }

        // Jeżeli to znana polska marka radiowa, od razu wyrenderuj ostry jak brzytwa wektor HD
        val hasKnownBrand = !isPodcast && HdBrandBadgeRenderer.isKnownPolishBrand(title)
        val initialBadge = HdBrandBadgeRenderer.renderBadge(title, subtitle, renderSize)
        imageView.setImageBitmap(initialBadge)

        if (hasKnownBrand) {
            memoryCache.put(cacheKey, initialBadge)
            return
        }

        val httpUrl = extractUpgradedHttpUrl(artworkUri)
        if (!inFlightKeys.add(cacheKey)) return

        ioPool.execute {
            try {
                var rawBmp: Bitmap? = loadFromDisk(cacheKey)
                if (rawBmp == null) {
                    val resolvedUrl = httpUrl ?: lookupHdArtworkUrlOnline(title, isPodcast)
                    if (!resolvedUrl.isNullOrBlank()) {
                        val downloaded = downloadBitmap(resolvedUrl)
                        // Odrzucaj rozmyte mikro-ikonki (< 96px), zostawiając czysty wektor HD
                        if (downloaded != null && downloaded.width >= 96 && downloaded.height >= 96) {
                            rawBmp = roundSquareHdBitmap(downloaded, renderSize)
                            saveToDisk(cacheKey, rawBmp)
                        }
                    }
                }

                val finalBmp = rawBmp ?: initialBadge
                memoryCache.put(cacheKey, finalBmp)

                mainHandler.post {
                    if (imageView.tag == cacheKey) {
                        imageView.setImageBitmap(finalBmp)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                inFlightKeys.remove(cacheKey)
            }
        }
    }

    private fun extractUpgradedHttpUrl(uri: Uri?): String? {
        val raw = uri?.toString()?.trim() ?: return null
        if (!raw.startsWith("http://", true) && !raw.startsWith("https://", true)) return null
        // Podnieś rozdzielczość okładek Apple Podcasts z 100x100/200x200 do pełnego 600x600 HD
        return raw
            .replace("100x100bb", "600x600bb")
            .replace("200x200bb", "600x600bb")
            .replace("300x300bb", "600x600bb")
    }

    private fun lookupHdArtworkUrlOnline(title: String, isPodcast: Boolean): String? {
        val cleanTitle = title.trim()
        if (cleanTitle.length < 2) return null
        val lookupKey = "${if (isPodcast) "P" else "R"}:${cleanTitle.lowercase(Locale.ROOT)}"
        discoveredUrlCache[lookupKey]?.let { return it.ifEmpty { null } }

        val found: String? = if (isPodcast) {
            queryItunesHdCover(cleanTitle)
        } else {
            queryRadioBrowserFavicon(cleanTitle)
        }
        discoveredUrlCache[lookupKey] = found.orEmpty()
        return found
    }

    private fun queryItunesHdCover(query: String): String? {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = URL("https://itunes.apple.com/search?term=$enc&country=PL&media=podcast&limit=1")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 4500
                setRequestProperty("User-Agent", "MajsterRadio/2.0")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val results = JSONObject(body).optJSONArray("results")
            if (results != null && results.length() > 0) {
                val first = results.getJSONObject(0)
                first.optString("artworkUrl600").ifBlank {
                    first.optString("artworkUrl100").replace("100x100bb", "600x600bb")
                }.takeIf { it.isNotBlank() }
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun queryRadioBrowserFavicon(stationName: String): String? {
        return try {
            val enc = URLEncoder.encode(stationName, "UTF-8")
            val url = URL("https://de1.api.radio-browser.info/json/stations/byname/$enc?limit=3&hidebroken=true&order=clickcount&reverse=true")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 4500
                setRequestProperty("User-Agent", "MajsterRadio/2.0")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val fav = arr.getJSONObject(i).optString("favicon").trim()
                if (fav.startsWith("https://", true) || fav.startsWith("http://", true)) {
                    return fav
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun downloadBitmap(urlStr: String): Bitmap? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MajsterRadio/2.0")
            }
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > 3 * 1024 * 1024) break
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            null
        }
    }

    private fun roundSquareHdBitmap(src: Bitmap, sizePx: Int): Bitmap {
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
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
        val radius = sizePx * 0.22f
        canvas.drawRoundRect(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), radius, radius, paint)
        return out
    }

    private fun loadFromDisk(key: String): Bitmap? {
        val dir = diskDir ?: return null
        val file = File(dir, "$key.png")
        if (!file.exists()) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    private fun saveToDisk(key: String, bmp: Bitmap) {
        val dir = diskDir ?: return
        val file = File(dir, "$key.png")
        runCatching {
            FileOutputStream(file).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
        }
    }

    private fun hashKey(raw: String): String {
        val md = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in md.take(10)) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }
}

// =============================================================================
// WEKTOROWY RENDERER ORYGINALNYCH LOGOTYPÓW POLSKICH STACJI W JAKOŚCI RETINA HD
// =============================================================================

private object HdBrandBadgeRenderer {

    fun isKnownPolishBrand(name: String): Boolean {
        val n = name.lowercase(Locale.forLanguageTag("pl-PL"))
        return n.contains("radio zet") || n == "zet" ||
            n.contains("eska") ||
            n.contains("vox") ||
            n.contains("melo") ||
            n.contains("złote przeboje") || n.contains("zlote przeboje") ||
            n.contains("radio plus") || n.startsWith("plus ") ||
            n.contains("357") ||
            n.contains("nowy świat") || n.contains("nowy swiat") || n == "rnś" ||
            n.contains("tok fm") ||
            n.contains("rmf") ||
            n.contains("antyradio") ||
            n.contains("kolor") ||
            n.contains("fama") ||
            n.contains("chillizet") ||
            n.contains("jedynka") || n.contains("trójka") || n.contains("trojka") || n.contains("pr24")
    }

    fun resolveAccentColor(name: String, isPlaying: Boolean): Int {
        if (isPlaying) return Color.parseColor("#FF9E26")
        val n = name.lowercase(Locale.forLanguageTag("pl-PL"))
        return when {
            n.contains("zet") -> Color.parseColor("#E53935")
            n.contains("vox") -> Color.parseColor("#38BDF8")
            n.contains("melo") -> Color.parseColor("#A3E635")
            n.contains("złote") || n.contains("zlote") -> Color.parseColor("#C084FC")
            n.contains("rmf") -> Color.parseColor("#FACC15")
            else -> Color.parseColor("#E0841B")
        }
    }

    fun renderBadge(title: String, subtitle: String, sizePx: Int): Bitmap {
        val s = sizePx.coerceAtLeast(96)
        val f = s.toFloat()
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val r = f * 0.22f
        val rect = RectF(0f, 0f, f, f)
        val n = title.lowercase(Locale.forLanguageTag("pl-PL"))

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textAlign = Paint.Align.CENTER
        }

        when {
            // RADIO ZET — dokładnie jak na przesłanym wzorcu (czerwony kafel, małe "radio" nad ukośnym "ZET")
            n.contains("zet") && !n.contains("chilli") -> {
                bgPaint.shader = LinearGradient(0f, 0f, 0f, f, Color.parseColor("#EF121F"), Color.parseColor("#C80815"), Shader.TileMode.CLAMP)
                c.drawRoundRect(rect, r, r, bgPaint)
                txtPaint.color = Color.WHITE
                txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                txtPaint.textSize = f * 0.17f
                c.drawText("radio", f * 0.48f, f * 0.36f, txtPaint)

                txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
                txtPaint.textSize = f * 0.36f
                c.drawText("ZET", f * 0.49f, f * 0.73f, txtPaint)
            }

            // RADIO ESKA — jasne tło, pionowe RADIO i niebieskie eska z pomarańczowym akcentem
            n.contains("eska") -> {
                val isRock = n.contains("rock")
                bgPaint.color = if (isRock) Color.parseColor("#181A1F") else Color.parseColor("#F4F7FA")
                c.drawRoundRect(rect, r, r, bgPaint)

                c.save()
                c.rotate(-90f, f * 0.18f, f * 0.50f)
                txtPaint.color = if (isRock) Color.parseColor("#CBD5E1") else Color.parseColor("#334155")
                txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                txtPaint.textSize = f * 0.12f
                c.drawText("RADIO", f * 0.18f, f * 0.54f, txtPaint)
                c.restore()

                txtPaint.color = if (isRock) Color.parseColor("#EF4444") else Color.parseColor("#0072CE")
                txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                txtPaint.textSize = f * 0.31f
                c.drawText("eska", f * 0.58f, f * 0.58f, txtPaint)

                if (isRock) {
                    txtPaint.color = Color.WHITE
                    txtPaint.textSize = f * 0.15f
                    c.drawText("ROCK", f * 0.58f, f * 0.78f, txtPaint)
                } else {
                    val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF6B00") }
                    c.drawRoundRect(RectF(f * 0.30f, f * 0.67f, f * 0.84f, f * 0.73f), f * 0.03f, f * 0.03f, accent)
                }
            }

            // VOX FM
            n.contains("vox") -> {
                bgPaint.shader = LinearGradient(0f, 0f, f, f, Color.parseColor("#0B78FF"), Color.parseColor("#0043B8"), Shader.TileMode.CLAMP)
                c.drawRoundRect(rect, r, r, bgPaint)
                txtPaint.color = Color.WHITE
                txtPaint.typeface = Typeface.DEFAULT_BOLD
                txtPaint.textSize = f * 0.14f
                c.drawText("RADIO", f * 0.5f, f * 0.29f, txtPaint)
                txtPaint.textSize = f * 0.34f
                c.drawText("VOX", f * 0.5f, f * 0.62f, txtPaint)
                txtPaint.color = Color.parseColor("#FF4DB8")
                txtPaint.textSize = f * 0.14f
                c.drawText("DANCE", f * 0.5f, f * 0.82f, txtPaint)
            }

            // MELORADIO
            n.contains("melo") -> {
                bgPaint.color = Color.parseColor("#C8F904")
                c.drawRoundRect(rect, r, r, bgPaint)
                txtPaint.color = Color.parseColor("#2E1A86")
                txtPaint.typeface = Typeface.DEFAULT_BOLD
                txtPaint.textSize = f * 0.28f
                c.drawText("melo.", f * 0.5f, f * 0.58f, txtPaint)
                val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2E1A86") }
                c.drawRoundRect(RectF(f * 0.22f, f * 0.66f, f * 0.78f, f * 0.71f), f * 0.02f, f * 0.02f, line)
            }

            // ZŁOTE PRZEBOJE
            n.contains("złote") || n.contains("zlote") -> {
                bgPaint.shader = LinearGradient(0f, 0f, f, f, Color.parseColor("#7E12D4"), Color.parseColor("#510894"), Shader.TileMode.CLAMP)
                c.drawRoundRect(rect, r, r, bgPaint)
                txtPaint.color = Color.WHITE
                txtPaint.typeface = Typeface.DEFAULT_BOLD
                txtPaint.textSize = f * 0.16f
                c.drawText("ZŁOTE", f * 0.5f, f * 0.45f, txtPaint)
                txtPaint.textSize = f * 0.15f
                c.drawText("PRZEBOJE", f * 0.5f, f * 0.66f, txtPaint)
                txtPaint.color = Color.parseColor("#FF2E4C")
                txtPaint.textSize = f * 0.15f
                c.drawText("▶▶", f * 0.5f, f * 0.85f, txtPaint)
            }

            // RADIO PLUS
            n.contains("plus") -> {
                bgPaint.color = Color.parseColor("#F5ECE6")
                c.drawRoundRect(rect, r, r, bgPaint)
                txtPaint.color = Color.parseColor("#D61F26")
                txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
                txtPaint.textSize = f * 0.30f
                c.drawText("Plus", f * 0.5f, f * 0.55f, txtPaint)
                txtPaint.typeface = Typeface.DEFAULT_BOLD
                txtPaint.textSize = f * 0.14f
                c.drawText("RADIO", f * 0.5f, f * 0.76f, txtPaint)
            }

            // RADIO 357
            n.contains("357") -> {
                bgPaint.color = Color.parseColor("#FF6B00")
                c.drawRoundRect(rect, r, r, bgPaint)
                txtPaint.color = Color.WHITE
                txtPaint.typeface = Typeface.DEFAULT_BOLD
                txtPaint.textSize = f * 0.34f
                c.drawText("357", f * 0.5f, f * 0.62f, txtPaint)
            }

            // RADIO NOWY ŚWIAT
            n.contains("nowy świat") || n.contains("nowy swiat") || n == "rnś" -> {
                bgPaint.color = Color.parseColor("#111827")
                c.drawRoundRect(rect, r, r, bgPaint)
                val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E11D48") }
                c.drawRoundRect(RectF(f * 0.18f, f * 0.72f, f * 0.82f, f * 0.79f), f * 0.03f, f * 0.03f, bar)
                txtPaint.color = Color.WHITE
                txtPaint.typeface = Typeface.DEFAULT_BOLD
                txtPaint.textSize = f * 0.31f
                c.drawText("RNŚ", f * 0.5f, f * 0.58f, txtPaint)
            }

            // RMF FM / MAXX / CLASSIC
            n.contains("rmf") -> {
                bgPaint.color = Color.parseColor("#FFD100")
                c.drawRoundRect(rect, r, r, bgPaint)
                txtPaint.color = Color.parseColor("#00338D")
                txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
                txtPaint.textSize = f * 0.31f
                c.drawText("RMF", f * 0.5f, f * 0.54f, txtPaint)
                val subTag = when {
                    n.contains("maxx") || n.contains("max") -> "MAXX"
                    n.contains("classic") -> "CLASSIC"
                    n.contains("24") -> "24"
                    else -> "FM"
                }
                txtPaint.color = Color.parseColor("#D91920")
                txtPaint.textSize = f * 0.17f
                c.drawText(subTag, f * 0.5f, f * 0.78f, txtPaint)
            }

            // TOK FM
            n.contains("tok") -> {
                bgPaint.color = Color.parseColor("#06374A")
                c.drawRoundRect(rect, r, r, bgPaint)
                txtPaint.color = Color.parseColor("#FACC15")
                txtPaint.typeface = Typeface.DEFAULT_BOLD
                txtPaint.textSize = f * 0.30f
                c.drawText("TOK", f * 0.5f, f * 0.54f, txtPaint)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = f * 0.18f
                c.drawText("FM", f * 0.5f, f * 0.78f, txtPaint)
            }

            // ANTYRADIO
            n.contains("antyradio") -> {
                bgPaint.color = Color.parseColor("#141416")
                c.drawRoundRect(rect, r, r, bgPaint)
                txtPaint.color = Color.parseColor("#EF4444")
                txtPaint.typeface = Typeface.DEFAULT_BOLD
                txtPaint.textSize = f * 0.22f
                c.drawText("ANTY", f * 0.5f, f * 0.48f, txtPaint)
                txtPaint.color = Color.WHITE
                txtPaint.textSize = f * 0.19f
                c.drawText("RADIO", f * 0.5f, f * 0.72f, txtPaint)
            }

            // UNIWERSALNA KARTA STUDYJNA HD (DLA POZOSTAŁYCH STACJI I PODCASTÓW ZANIM POBIERZE SIĘ OKŁADKA 600x600)
            else -> {
                val palettes = listOf(
                    intArrayOf(Color.parseColor("#0F2942"), Color.parseColor("#081726"), Color.parseColor("#38BDF8")),
                    intArrayOf(Color.parseColor("#2E1538"), Color.parseColor("#160A1C"), Color.parseColor("#E879F9")),
                    intArrayOf(Color.parseColor("#331E0C"), Color.parseColor("#1A0F06"), Color.parseColor("#FF981A")),
                    intArrayOf(Color.parseColor("#0D2E2A"), Color.parseColor("#071A17"), Color.parseColor("#2DD4BF")),
                    intArrayOf(Color.parseColor("#331219"), Color.parseColor("#1A090D"), Color.parseColor("#FB7185"))
                )
                val pal = palettes[abs(title.hashCode()) % palettes.size]
                bgPaint.shader = LinearGradient(0f, 0f, f, f, pal[0], pal, Shader.TileMode.CLAMP)
                c.drawRoundRect(rect, r, r, bgPaint)

                val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = f * 0.03f
                    color = pal
                    alpha = 150
                }
                c.drawRoundRect(
                    RectF(f * 0.04f, f * 0.04f, f * 0.96f, f * 0.96f),
                    r * 0.9f,
                    r * 0.9f,
                    stroke
                )

                val words = title.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                val monogram = when {
                    words.size >= 2 -> "${words[0].first()}${words.first()}".uppercase(Locale.forLanguageTag("pl-PL"))
                    title.length >= 3 -> title.take(3).uppercase(Locale.forLanguageTag("pl-PL"))
                    else -> title.uppercase(Locale.forLanguageTag("pl-PL"))
                }

                txtPaint.color = Color.WHITE
                txtPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                txtPaint.textSize = f * 0.33f
                c.drawText(monogram, f * 0.5f, f * 0.58f, txtPaint)

                val shortSub = subtitle.take(8).uppercase(Locale.forLanguageTag("pl-PL"))
                txtPaint.color = pal
                txtPaint.typeface = Typeface.MONOSPACE
                txtPaint.textSize = f * 0.12f
                c.drawText(shortSub, f * 0.5f, f * 0.81f, txtPaint)
            }
        }

        return bmp
    }
}

// =============================================================================
// KOMPAKTOWY OSCYLOSKOP VOIGHT-KAMPFF (ZMNIEJSZONY PIONOWO, PODWÓJNA FALA CRT)
// =============================================================================

private class CompactVoightKampffView(context: Context) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#06080C")
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.parseColor("#1A2430")
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = Color.parseColor("#111B24")
    }
    private val cyanWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        color = Color.parseColor("#00D8E8")
    }
    private val amberWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = Color.parseColor("#FF8C00")
    }

    private val pathAmber = Path()
    private val pathCyan = Path()
    private val boxRect = RectF()

    private var phase = 0f
    private var boostEnergy = 0f
    private var audioActive = false
    private var animating = true

    private val frameTick = object : Runnable {
        override fun run() {
            if (!animating) return
            phase += if (audioActive || boostEnergy > 0.05f) 0.18f else 0.07f
            boostEnergy *= 0.93f
            invalidate()
            postDelayed(this, 33L)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        removeCallbacks(frameTick)
        post(frameTick)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameTick)
        super.onDetachedFromWindow()
    }

    fun setAnimating(enabled: Boolean) {
        animating = enabled
        removeCallbacks(frameTick)
        if (enabled) post(frameTick)
    }

    fun setAudioActive(active: Boolean) {
        audioActive = active
    }

    fun boostPulse() {
        boostEnergy = 1f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val rad = h * 0.24f
        boxRect.set(1f, 1f, w - 1f, h - 1f)
        canvas.drawRoundRect(boxRect, rad, rad, bgPaint)

        // Siatka oscyloskopu CRT
        val cols = 10
        for (i in 1 until cols) {
            val x = (w / cols) * i
            canvas.drawLine(x, 2f, x, h - 2f, gridPaint)
        }
        canvas.drawLine(2f, h * 0.5f, w - 2f, h * 0.5f, gridPaint)

        val midY = h * 0.5f
        val baseAmp = if (audioActive) h * 0.23f else h * 0.09f
        val amp = min(h * 0.40f, baseAmp + boostEnergy * h * 0.24f)

        pathCyan.reset()
        pathAmber.reset()
        val steps = 48
        for (i in 0..steps) {
            val t = i.toFloat() / steps.toFloat()
            val x = 4f + t * (w - 8f)
            val env = sin(t * Math.PI).toFloat()
            val yCyan = midY + sin((t * 7.2f + phase * 1.15f).toDouble()).toFloat() * amp * 0.82f * env
            val yAmber = midY + sin((t * 5.6f - phase).toDouble()).toFloat() * amp * env
            if (i == 0) {
                pathCyan.moveTo(x, yCyan)
                pathAmber.moveTo(x, yAmber)
            } else {
                pathCyan.lineTo(x, yCyan)
                pathAmber.lineTo(x, yAmber)
            }
        }

        canvas.drawPath(pathCyan, cyanWavePaint)
        canvas.drawPath(pathAmber, amberWavePaint)
        canvas.drawRoundRect(boxRect, rad, rad, borderPaint)
    }
}

// =============================================================================
// TŁO CRT K-2049 (LINIE SKANOWANIA CRT + DELIKATNY DESZCZ BLADE RUNNER NOIR)
// =============================================================================

private class CrtNoirBackdropView(context: Context) : View(context) {
    private val scanlinePaint = Paint().apply {
        color = Color.argb(18, 0, 255, 230)
        strokeWidth = 1f
    }
    private val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(26, 70, 210, 235)
        strokeWidth = 1.4f
    }
    private var bgGradient: LinearGradient? = null
    private val bgPaint = Paint()

    private val dropsX = FloatArray(18) { ((it * 97) % 100) / 100f }
    private val dropsY = FloatArray(18) { ((it * 53) % 100) / 100f }
    private var animating = true

    private val rainRunnable = object : Runnable {
        override fun run() {
            if (!animating) return
            for (i in dropsY.indices) {
                dropsY[i] += 0.018f
                if (dropsY[i] > 1.08f) dropsY[i] = -0.08f
            }
            invalidate()
            postDelayed(this, 65L)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        removeCallbacks(rainRunnable)
        post(rainRunnable)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(rainRunnable)
        super.onDetachedFromWindow()
    }

    fun setAnimating(enabled: Boolean) {
        animating = enabled
        removeCallbacks(rainRunnable)
        if (enabled) post(rainRunnable)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            bgGradient = LinearGradient(
                0f, 0f, w * 0.35f, h.toFloat(),
                intArrayOf(
                    Color.parseColor("#0A1318"),
                    Color.parseColor("#071920"),
                    Color.parseColor("#05090D")
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            bgPaint.shader = bgGradient
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // Subtelne smugi deszczu w tle
        for (i in dropsX.indices) {
            val x = dropsX[i] * w
            val y = dropsY[i] * h
            canvas.drawLine(x, y, x - 8f, y + 36f, rainPaint)
        }

        // Poziome linie skanowania monitora CRT
        var sy = 0f
        while (sy < h) {
            canvas.drawLine(0f, sy, w, sy, scanlinePaint)
            sy += 6f
        }
    }
}
