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
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.json.JSONObject

class MainActivity : Activity() {

    private val uiHandler = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newFixedThreadPool(4)

    private enum class MainTab { RADIO, PODCASTS, SEARCH }

    private data class NavChip(val id: String, val label: String)
    private data class BreadcrumbEntry(val parentId: String, val title: String)

    private var browserFuture: ListenableFuture<MediaBrowser>? = null
    private var browser: MediaBrowser? = null

    private var activeTab: MainTab = MainTab.RADIO
    private var rootTabs: List<MediaItem> = emptyList()
    private var radioChips: List<NavChip> = emptyList()
    private var podcastChips: List<NavChip> = emptyList()
    private var selectedRadioChipId: String = ""
    private var selectedPodcastChipId: String = ""
    private val subStack = ArrayList<BreadcrumbEntry>()

    private var joiExpanded: Boolean = false
    private var fullPlayerOpen: Boolean = false
    private var draggingTimeline: Boolean = false
    private var loadToken: Int = 0
    private var currentSpeedIdx: Int = 0
    private val speedSteps = floatArrayOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 0.85f)
    private var sleepDeadlineMs: Long = 0L
    private val liveTrackHistory = ArrayList<String>()
    private var lastObservedLiveLine: String = ""
    private var lastBoundArtworkSig: String = ""
    private var activeEpisodeFullDesc: String = ""

    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var guardPillBtn: TextView
    private lateinit var joiLensBtn: K2049JoiLensView

    private lateinit var joiDrawerCard: LinearLayout
    private lateinit var joiStatusTv: TextView
    private lateinit var joiScopeView: K2049ScopeCanvasView
    private lateinit var joiInputEt: EditText

    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var chipRow: LinearLayout
    private lateinit var searchBox: LinearLayout
    private lateinit var searchEt: EditText

    private lateinit var contentScroll: ScrollView
    private lateinit var contentCol: LinearLayout

    private lateinit var miniCard: LinearLayout
    private lateinit var miniCoverIv: ImageView
    private lateinit var miniTitleTv: TextView
    private lateinit var miniSubTv: TextView
    private lateinit var miniFavBtn: TextView
    private lateinit var miniPlayBtn: TextView
    private lateinit var miniProgress: ProgressBar

    private lateinit var tabRadioBtn: TextView
    private lateinit var tabPodcastBtn: TextView
    private lateinit var tabSearchBtn: TextView

    private lateinit var fpOverlay: FrameLayout
    private lateinit var fpHeaderKindTv: TextView
    private lateinit var fpHeaderShowTv: TextView
    private lateinit var fpFavBtn: TextView
    private lateinit var fpCoverIv: ImageView
    private lateinit var fpTitleTv: TextView
    private lateinit var fpSubtitleTv: TextView
    private lateinit var fpSeekBar: SeekBar
    private lateinit var fpPosTv: TextView
    private lateinit var fpCenterLiveTv: TextView
    private lateinit var fpDurTv: TextView
    private lateinit var fpSpeedBtn: TextView
    private lateinit var fpPrevBtn: TextView
    private lateinit var fpPlayBtn: TextView
    private lateinit var fpNextBtn: TextView
    private lateinit var fpSleepBtn: TextView
    private lateinit var fpDescHeaderTv: TextView
    private lateinit var fpDescBodyTv: TextView

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            refreshPlayerUi()
        }
    }

    private val guardReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshGuardUi()
        }
    }

    private val uiTick = object : Runnable {
        override fun run() {
            checkSleepTimerTick()
            refreshPlayerUi()
            uiHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestAudioAndNotifPerms()
        buildUi()
        registerGuardBroadcast()
        connectMediaBrowser()
    }

    override fun onResume() {
        super.onResume()
        refreshGuardUi()
        uiHandler.removeCallbacks(uiTick)
        uiHandler.post(uiTick)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(uiTick)
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(guardReceiver) } catch (_: Throwable) {}
        browser?.removeListener(playerListener)
        browserFuture?.let { MediaBrowser.releaseFuture(it) }
        browser = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            fullPlayerOpen -> setFullPlayerOpen(false)
            joiExpanded -> setJoiDrawerOpen(false)
            subStack.isNotEmpty() -> {
                subStack.removeAt(subStack.size - 1)
                reloadCurrentView()
            }
            else -> super.onBackPressed()
        }
    }

    private fun requestAudioAndNotifPerms() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val req = ArrayList<String>()
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                req.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (req.isNotEmpty()) requestPermissions(req.toTypedArray(), 2049)
        }
    }

    private fun registerGuardBroadcast() {
        val f = IntentFilter("pl.majsterradio.VOICE_GUARD_CHANGED")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(guardReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(guardReceiver, f)
            }
        } catch (_: Throwable) {}
    }

    private fun connectMediaBrowser() {
        try {
            startService(Intent(this, PlaybackService::class.java))
        } catch (_: Throwable) {}
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val fut = MediaBrowser.Builder(this, token).buildAsync()
        browserFuture = fut
        fut.addListener({
            try {
                val b = fut.get()
                browser = b
                b.addListener(playerListener)
                bootstrapLibraryTree(b)
                refreshPlayerUi()
            } catch (_: Throwable) {
                showEmptyNotice("Łączenie z silnikiem audio MajsterRadio…")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bootstrapLibraryTree(b: MediaBrowser) {
        val rootFut = b.getLibraryRoot(null)
        rootFut.addListener({
            val rootId = try { rootFut.get().value?.mediaId } catch (_: Throwable) { null } ?: "ROOT"
            val topFut = b.getChildren(rootId, 0, 20, null)
            topFut.addListener({
                val tabs = try { topFut.get().value?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
                rootTabs = tabs
                val favRadioTab = tabs.getOrNull(0)
                val recRadioTab = tabs.getOrNull(1)
                val allRadioTab = tabs.getOrNull(2)
                val podRootTab = tabs.getOrNull(3)

                if (allRadioTab != null) {
                    val rCatFut = b.getChildren(allRadioTab.mediaId, 0, 30, null)
                    rCatFut.addListener({
                        val subCats = try { rCatFut.get().value?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
                        val built = ArrayList<NavChip>()
                        if (favRadioTab != null) built.add(NavChip(favRadioTab.mediaId, "★ Ulubione"))
                        if (recRadioTab != null) built.add(NavChip(recRadioTab.mediaId, "↺ Ostatnio"))
                        for (sc in subCats) {
                            if (sc.mediaMetadata.isBrowsable == true) {
                                built.add(NavChip(sc.mediaId, sc.mediaMetadata.title?.toString() ?: sc.mediaId))
                            }
                        }
                        if (built.size <= 2) built.add(NavChip(allRadioTab.mediaId, "Wszystkie stacje"))
                        radioChips = built
                        if (selectedRadioChipId.isBlank() && built.isNotEmpty()) {
                            selectedRadioChipId = built.get(0).id
                        }
                        if (activeTab == MainTab.RADIO) {
                            renderChipsBar()
                            reloadCurrentView()
                        }
                    }, ContextCompat.getMainExecutor(this))
                }

                if (podRootTab != null) {
                    val pSubFut = b.getChildren(podRootTab.mediaId, 0, 20, null)
                    pSubFut.addListener({
                        val pMenu = try { pSubFut.get().value?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
                        val pFav = pMenu.getOrNull(0)
                        val pRec = pMenu.getOrNull(1)
                        val pCat = pMenu.getOrNull(2)
                        if (pCat != null) {
                            val pGenresFut = b.getChildren(pCat.mediaId, 0, 30, null)
                            pGenresFut.addListener({
                                val genres = try { pGenresFut.get().value?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
                                val built = ArrayList<NavChip>()
                                if (pFav != null) built.add(NavChip(pFav.mediaId, "★ Ulubione"))
                                if (pRec != null) built.add(NavChip(pRec.mediaId, "↺ Wznów odcinki"))
                                for (g in genres) {
                                    if (g.mediaMetadata.isBrowsable == true) {
                                        built.add(NavChip(g.mediaId, g.mediaMetadata.title?.toString() ?: g.mediaId))
                                    }
                                }
                                if (built.size <= 2) built.add(NavChip(pCat.mediaId, "Katalog"))
                                podcastChips = built
                                if (selectedPodcastChipId.isBlank() && built.isNotEmpty()) {
                                    selectedPodcastChipId = built.get(0).id
                                }
                                if (activeTab == MainTab.PODCASTS) {
                                    renderChipsBar()
                                    reloadCurrentView()
                                }
                            }, ContextCompat.getMainExecutor(this))
                        }
                    }, ContextCompat.getMainExecutor(this))
                }
            }, ContextCompat.getMainExecutor(this))
        }, ContextCompat.getMainExecutor(this))
    }

    // ========================================================================
    // BUDOWA INTERFEJSU CRT + HD + PEŁNY ODTWARZACZ Z LINIĄ CZASU
    // ========================================================================

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun boxBg(fill: String, stroke: String? = null, radDp: Int = 14, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radDp).toFloat()
            setColor(Color.parseColor(fill))
            if (stroke != null) setStroke(max(1, dp(strokeDp)), Color.parseColor(stroke))
        }

    private fun ovalBg(fill: String, stroke: String? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(fill))
            if (stroke != null) setStroke(max(1, dp(1)), Color.parseColor(stroke))
        }

    private fun buildUi() {
        window?.statusBarColor = Color.parseColor("#050A0E")
        window?.navigationBarColor = Color.parseColor("#050A0E")

        rootFrame = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#050A0E")) }
        rootFrame.addView(K2049CrtBackdropView(this), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }

        mainColumn.addView(buildHeaderBar())
        joiDrawerCard = buildJoiDrawer()
        mainColumn.addView(joiDrawerCard)

        chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(6), 0, dp(6))
        }
        chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chipScroll.addView(chipRow)
        mainColumn.addView(chipScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        searchBox = buildSearchBox()
        mainColumn.addView(searchBox)

        contentScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        contentCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }
        contentScroll.addView(contentCol)
        mainColumn.addView(contentScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        miniCard = buildMiniPlayerBar()
        mainColumn.addView(miniCard)
        mainColumn.addView(buildBottomTabsBar())

        rootFrame.addView(mainColumn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        fpOverlay = buildFullPlayerScreen()
        fpOverlay.visibility = View.GONE
        rootFrame.addView(fpOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        rootFrame.setOnApplyWindowInsetsListener { _, insets ->
            val topIn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) insets.getInsets(WindowInsets.Type.statusBars()).top
            else @Suppress("DEPRECATION") insets.systemWindowInsetTop
            val botIn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            else @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            mainColumn.setPadding(dp(12), max(dp(10), topIn + dp(6)), dp(12), max(dp(8), botIn + dp(6)))
            fpOverlay.setPadding(dp(16), max(dp(12), topIn + dp(8)), dp(16), max(dp(12), botIn + dp(10)))
            insets
        }

        setContentView(rootFrame)
        selectMainTab(MainTab.RADIO)
    }

    private fun buildHeaderBar(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(4))
        }
        val marker = View(this).apply { background = boxBg("#FF8C00", null, 4) }
        row.addView(marker, LinearLayout.LayoutParams(dp(6), dp(18)).apply { rightMargin = dp(8) })

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "K-2049 // AUDIO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setSingleLine(true)
        })
        titleCol.addView(TextView(this).apply {
            text = "CRT HUD • HD STREAM"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
        })
        row.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        guardPillBtn = TextView(this).apply {
            text = "○ TŁO"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = boxBg("#0E151D", "#263544", 16)
            setTextColor(Color.parseColor("#94A3B8"))
            setOnClickListener { toggleVoiceGuardService() }
        }
        row.addView(guardPillBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(10)
        })

        // Autorska ikona soczewki Joi — oscyloskop pokazuje się dopiero po jej naciśnięciu
        joiLensBtn = K2049JoiLensView(this).apply {
            setOnClickListener {
                setJoiDrawerOpen(true)
                triggerJoiMic()
            }
        }
        row.addView(joiLensBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        return row
    }

    private fun buildJoiDrawer(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxBg("#0C1219", "#D97706", 14, 1)
            setPadding(dp(12), dp(8), dp(12), dp(10))
            visibility = View.GONE
        }
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        joiStatusTv = TextView(this).apply {
            text = "JOI // GOTOWA DO ROZMOWY"
            setTextColor(Color.parseColor("#FF9E2C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        hdr.addView(joiStatusTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        hdr.addView(TextView(this).apply {
            text = "✕ ZAMKNIJ"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener { setJoiDrawerOpen(false) }
        })
        box.addView(hdr)

        joiScopeView = K2049ScopeCanvasView(this)
        box.addView(joiScopeView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)).apply {
            topMargin = dp(6)
            bottomMargin = dp(8)
        })

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        inputRow.addView(TextView(this).apply {
            text = "◎ MÓW"
            setTextColor(Color.parseColor("#FF9E2C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            background = boxBg("#19130A", "#FF8C00", 10)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { triggerJoiMic() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })

        joiInputEt = EditText(this).apply {
            hint = "Napisz do Joi (stacja, podcast, głośniej, przewiń)…"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = boxBg("#111923", "#283848", 10)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setOnEditorActionListener { _, actionId, ev ->
                if (actionId == EditorInfo.IME_ACTION_SEND || (ev != null && ev.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_DOWN)) {
                    val q = text?.toString()?.trim().orEmpty()
                    if (q.isNotBlank()) {
                        setText("")
                        hideKeyboard(this)
                        sendTextToJoi(q)
                    }
                    true
                } else false
            }
        }
        inputRow.addView(joiInputEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(inputRow)
        return box
    }

    private fun buildSearchBox(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = boxBg("#0E151E", "#293A4B", 12)
            setPadding(dp(12), dp(4), dp(8), dp(4))
            visibility = View.GONE
        }
        bar.addView(TextView(this).apply {
            text = "🔍"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, dp(8), 0)
        })
        searchEt = EditText(this).apply {
            hint = "Szukaj stacji lub podcastu…"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            setPadding(0, dp(8), dp(8), dp(8))
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEARCH) {
                    hideKeyboard(this)
                    performBrowserSearch(text?.toString().orEmpty())
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                private var pending: Runnable? = null
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    pending?.let { uiHandler.removeCallbacks(it) }
                    val q = s?.toString()?.trim().orEmpty()
                    if (activeTab == MainTab.SEARCH && q.length >= 2) {
                        val r = Runnable { performBrowserSearch(q) }
                        pending = r
                        uiHandler.postDelayed(r, 400L)
                    }
                }
            })
        }
        bar.addView(searchEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener {
                searchEt.setText("")
                contentCol.removeAllViews()
            }
        })
        return bar
    }

    private fun buildMiniPlayerBar(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxBg("#101720", "#D97706", 14, 1)
            setOnClickListener { setFullPlayerOpen(true) }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        miniCoverIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = boxBg("#18222E", null, 10)
        }
        row.addView(miniCoverIv, LinearLayout.LayoutParams(dp(46), dp(46)).apply { rightMargin = dp(10) })

        val txtCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        miniTitleTv = TextView(this).apply {
            text = "Wybierz stację lub podcast"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        miniSubTv = TextView(this).apply {
            text = "Dotknij, aby rozwinąć pełny odtwarzacz z linią czasu"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        txtCol.addView(miniTitleTv)
        txtCol.addView(miniSubTv)
        row.addView(txtCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        miniFavBtn = TextView(this).apply {
            text = "★"
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { sendFavoriteToggle() }
        }
        row.addView(miniFavBtn)

        miniPlayBtn = TextView(this).apply {
            text = "▶"
            setTextColor(Color.parseColor("#080C10"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = ovalBg("#FF9E2C")
            setOnClickListener { togglePlayPause() }
        }
        row.addView(miniPlayBtn, LinearLayout.LayoutParams(dp(38), dp(38)).apply { leftMargin = dp(4) })
        card.addView(row)

        miniProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            progressDrawable = GradientDrawable().apply { setColor(Color.parseColor("#FF9E2C")) }
            setBackgroundColor(Color.parseColor("#1E293B"))
        }
        card.addView(miniProgress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))
        return card
    }

    private fun buildBottomTabsBar(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
        }
        fun navBtn(label: String, tab: MainTab): TextView = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            setOnClickListener { selectMainTab(tab) }
        }
        tabRadioBtn = navBtn("RADIO", MainTab.RADIO)
        tabPodcastBtn = navBtn("PODCASTY", MainTab.PODCASTS)
        tabSearchBtn = navBtn("🔍 SZUKAJ", MainTab.SEARCH)

        row.addView(tabRadioBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        row.addView(tabPodcastBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        row.addView(tabSearchBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun buildFullPlayerScreen(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#070D13"))
            isClickable = true
            isFocusable = true
        }
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        topRow.addView(TextView(this).apply {
            text = "⌄"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setPadding(dp(8), 0, dp(12), dp(4))
            setOnClickListener { setFullPlayerOpen(false) }
        })

        val hdrCenter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        fpHeaderKindTv = TextView(this).apply {
            text = "ODTWARZANIE"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        fpHeaderShowTv = TextView(this).apply {
            text = "MajsterRadio"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        hdrCenter.addView(fpHeaderKindTv)
        hdrCenter.addView(fpHeaderShowTv)
        topRow.addView(hdrCenter, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        topRow.addView(K2049JoiLensView(this).apply {
            setOnClickListener {
                setFullPlayerOpen(false)
                setJoiDrawerOpen(true)
                triggerJoiMic()
            }
        }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(6) })

        fpFavBtn = TextView(this).apply {
            text = "★"
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { sendFavoriteToggle() }
        }
        topRow.addView(fpFavBtn)
        col.addView(topRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val artSide = min(dp(268), (resources.displayMetrics.widthPixels * 0.72f).toInt())
        fpCoverIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = boxBg("#121B26", "#263648", 18)
        }
        col.addView(fpCoverIv, LinearLayout.LayoutParams(artSide, artSide).apply {
            topMargin = dp(8)
            bottomMargin = dp(16)
        })

        fpTitleTv = TextView(this).apply {
            text = "Wybierz stację lub odcinek"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(fpTitleTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        fpSubtitleTv = TextView(this).apply {
            text = "HD Audio"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, dp(12))
        }
        col.addView(fpSubtitleTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        fpSeekBar = SeekBar(this).apply {
            max = 1000
            progress = 0
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val b = browser ?: return
                    if (fromUser && b.duration > 0L && !b.isCurrentMediaItemLive) {
                        fpPosTv.text = formatClock((b.duration * p) / 1000L)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { draggingTimeline = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    draggingTimeline = false
                    val b = browser ?: return
                    val p = sb?.progress ?: 0
                    if (b.duration > 0L && !b.isCurrentMediaItemLive) {
                        b.seekTo((b.duration * p) / 1000L)
                    }
                }
            })
        }
        col.addView(fpSeekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val timesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(14))
        }
        fpPosTv = TextView(this).apply {
            text = "0:00"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
        }
        fpCenterLiveTv = TextView(this).apply {
            text = "● NA ŻYWO"
            setTextColor(Color.parseColor("#FF9E2C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setOnClickListener {
                val b = browser ?: return@setOnClickListener
                if (b.isCurrentMediaItemLive || b.duration <= 0L) {
                    b.seekToDefaultPosition()
                    b.play()
                    Toast.makeText(this@MainActivity, "Powrót do punktu NA ŻYWO", Toast.LENGTH_SHORT).show()
                }
            }
        }
        fpDurTv = TextView(this).apply {
            text = "LIVE"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END
        }
        timesRow.addView(fpPosTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timesRow.addView(fpCenterLiveTv)
        timesRow.addView(fpDurTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(timesRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(18))
        }
        fpSpeedBtn = TextView(this).apply {
            text = "1.0×"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            background = boxBg("#111A24", "#28394B", 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { cyclePlaybackSpeed() }
        }
        ctrlRow.addView(fpSpeedBtn)

        fpPrevBtn = TextView(this).apply {
            text = "↺ 15"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { stepBackwardOrPrev() }
        }
        ctrlRow.addView(fpPrevBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(8); rightMargin = dp(10)
        })

        fpPlayBtn = TextView(this).apply {
            text = "▶"
            setTextColor(Color.parseColor("#080C10"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = ovalBg("#FFFFFF")
            setOnClickListener { togglePlayPause() }
        }
        ctrlRow.addView(fpPlayBtn, LinearLayout.LayoutParams(dp(64), dp(64)))

        fpNextBtn = TextView(this).apply {
            text = "30 ↻"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { stepForwardOrNext() }
        }
        ctrlRow.addView(fpNextBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(10); rightMargin = dp(8)
        })

        fpSleepBtn = TextView(this).apply {
            text = "⏱ Sen"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            background = boxBg("#111A24", "#28394B", 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { cycleSleepTimer() }
        }
        ctrlRow.addView(fpSleepBtn)
        col.addView(ctrlRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val infoCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxBg("#0F1822", "#223344", 16)
            setPadding(dp(14), dp(14), dp(14), dp(18))
        }
        fpDescHeaderTv = TextView(this).apply {
            text = "SZCZEGÓŁY AUDYCJI"
            setTextColor(Color.parseColor("#FF9E2C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        fpDescBodyTv = TextView(this).apply {
            text = "Wybierz odcinek podcastu lub stację radiową, aby zobaczyć pełny opis lub historię utworów na antenie."
            setTextColor(Color.parseColor("#DCE5F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(dp(3).toFloat(), 1.08f)
            setPadding(0, dp(8), 0, 0)
        }
        infoCard.addView(fpDescHeaderTv)
        infoCard.addView(fpDescBodyTv)
        col.addView(infoCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(20)
        })

        scroll.addView(col)
        overlay.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return overlay
    }

    // ========================================================================
    // NAWIGACJA, KARTY STACJI I KARTY ODCINKÓW Z OPISAMI
    // ========================================================================

    private fun selectMainTab(tab: MainTab) {
        activeTab = tab
        subStack.clear()
        fun paintTab(tv: TextView, on: Boolean) {
            tv.background = if (on) boxBg("#1D160D", "#FF9E2C", 12, 1) else boxBg("#0D131B", "#1F2D3A", 12, 1)
            tv.setTextColor(if (on) Color.parseColor("#FF9E2C") else Color.parseColor("#94A3B8"))
        }
        paintTab(tabRadioBtn, tab == MainTab.RADIO)
        paintTab(tabPodcastBtn, tab == MainTab.PODCASTS)
        paintTab(tabSearchBtn, tab == MainTab.SEARCH)

        searchBox.visibility = if (tab == MainTab.SEARCH) View.VISIBLE else View.GONE
        chipScroll.visibility = if (tab == MainTab.SEARCH) View.GONE else View.VISIBLE
        renderChipsBar()
        reloadCurrentView()
    }

    private fun renderChipsBar() {
        chipRow.removeAllViews()
        val list = if (activeTab == MainTab.RADIO) radioChips else if (activeTab == MainTab.PODCASTS) podcastChips else emptyList()
        val curId = if (activeTab == MainTab.RADIO) selectedRadioChipId else selectedPodcastChipId
        for (c in list) {
            val selected = c.id == curId && subStack.isEmpty()
            val chip = TextView(this).apply {
                text = c.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create(Typeface.SANS_SERIF, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selected) Color.parseColor("#080C10") else Color.parseColor("#E2E8F0"))
                background = if (selected) boxBg("#FF9E2C", null, 18) else boxBg("#111A24", "#253545", 18)
                setPadding(dp(14), dp(7), dp(14), dp(7))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(8)
                }
                setOnClickListener {
                    subStack.clear()
                    if (activeTab == MainTab.RADIO) selectedRadioChipId = c.id else selectedPodcastChipId = c.id
                    renderChipsBar()
                    reloadCurrentView()
                }
            }
            chipRow.addView(chip)
        }
    }

    private fun reloadCurrentView() {
        val tok = ++loadToken
        contentCol.removeAllViews()
        contentScroll.scrollTo(0, 0)
        val b = browser
        if (b == null) {
            showEmptyNotice("Inicjalizacja katalogu HD…")
            return
        }
        if (activeTab == MainTab.SEARCH) {
            val q = searchEt.text?.toString()?.trim().orEmpty()
            if (q.length >= 2) performBrowserSearch(q)
            else showEmptyNotice("Wpisz nazwę stacji (np. Radio 357, Antyradio) lub podcastu (np. Górczyk, Astrofaza)…")
            return
        }
        val targetParentId = if (subStack.isNotEmpty()) subStack.get(subStack.size - 1).parentId
        else if (activeTab == MainTab.RADIO) selectedRadioChipId
        else selectedPodcastChipId

        if (targetParentId.isBlank()) {
            showEmptyNotice("Ładowanie kategorii…")
            return
        }
        showEmptyNotice("⏳ Pobieram pozycje HD…")
        val fut = b.getChildren(targetParentId, 0, 120, null)
        fut.addListener({
            if (tok != loadToken) return@addListener
            val items = try { fut.get().value?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
            renderMediaItemsList(items)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun performBrowserSearch(raw: String) {
        val q = raw.trim()
        if (q.length < 2) return
        val b = browser ?: return
        val tok = ++loadToken
        showEmptyNotice("⏳ Szukam „$q”…")
        val sFut = b.search(q, null)
        sFut.addListener({
            val rFut = b.getSearchResult(q, 0, 60, null)
            rFut.addListener({
                if (tok != loadToken) return@addListener
                val items = try { rFut.get().value?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
                renderMediaItemsList(items)
            }, ContextCompat.getMainExecutor(this))
        }, ContextCompat.getMainExecutor(this))
    }

    private fun renderMediaItemsList(items: List<MediaItem>) {
        contentCol.removeAllViews()
        if (subStack.isNotEmpty()) {
            val topCrumb = subStack.get(subStack.size - 1)
            val backBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = boxBg("#101823", "#26384A", 14)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
                setOnClickListener {
                    subStack.removeAt(subStack.size - 1)
                    renderChipsBar()
                    reloadCurrentView()
                }
            }
            backBar.addView(TextView(this).apply {
                text = "←  ${topCrumb.title}"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            })
            contentCol.addView(backBar)
        }

        if (items.isEmpty()) {
            showEmptyNotice("Brak pozycji w tej sekcji.")
            return
        }

        val episodeCards = ArrayList<MediaItem>()
        val tileCards = ArrayList<MediaItem>()
        for (it in items) {
            val isPlayable = it.mediaMetadata.isPlayable == true
            val isBrowsable = it.mediaMetadata.isBrowsable == true
            val idLow = it.mediaId.lowercase(Locale.ROOT)
            val looksLikeEpisode = isPlayable && !isBrowsable &&
                (activeTab == MainTab.PODCASTS || idLow.contains("ep") || idLow.contains("pod") || !it.mediaMetadata.description.isNullOrBlank())
            if (looksLikeEpisode) episodeCards.add(it) else tileCards.add(it)
        }

        var idx = 0
        while (idx < tileCards.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            row.addView(buildCompactTile(tileCards.get(idx)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(4) })
            val rightItem = tileCards.getOrNull(idx + 1)
            if (rightItem != null) {
                row.addView(buildCompactTile(rightItem), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(4) })
            } else {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(4) })
            }
            contentCol.addView(row)
            idx += 2
        }

        for (ep in episodeCards) {
            contentCol.addView(buildRichEpisodeRow(ep))
        }
    }

    private fun buildCompactTile(item: MediaItem): LinearLayout {
        val md = item.mediaMetadata
        val title = md.title?.toString() ?: "Pozycja"
        val sub = md.subtitle?.toString() ?: md.artist?.toString().orEmpty()
        val artUri = md.artworkUri?.toString().orEmpty()
        val isPod = activeTab == MainTab.PODCASTS || item.mediaId.contains("pod", ignoreCase = true)

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = boxBg("#0F161F", "#1E2C3A", 12, 1)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { handleItemClick(item, "") }

            val iv = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            K2049HdArtworkEngine.bindArtwork(this@MainActivity, iv, artUri, title, isPod, dp(48))
            addView(iv, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(9) })

            val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this@MainActivity).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            if (sub.isNotBlank()) {
                col.addView(TextView(this@MainActivity).apply {
                    text = sub
                    setTextColor(Color.parseColor(if (isPod) "#38BDF8" else "#94A3B8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun buildRichEpisodeRow(item: MediaItem): LinearLayout {
        val md = item.mediaMetadata
        val title = md.title?.toString() ?: "Odcinek"
        val showName = md.artist?.toString() ?: md.albumTitle?.toString()
            ?: subStack.lastOrNull()?.title.orEmpty()
        val metaLine = md.subtitle?.toString().orEmpty()
        val fullDesc = md.extras?.getString("full_description")
            ?: md.description?.toString().orEmpty()
        val shortDesc = md.extras?.getString("short_description")
            ?: fullDesc.take(200)
        val artUri = md.artworkUri?.toString().orEmpty()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxBg("#0E151E", "#1F2E3D", 14)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
            setOnClickListener {
                handleItemClick(item, fullDesc.ifBlank { shortDesc })
                setFullPlayerOpen(true)
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        K2049HdArtworkEngine.bindArtwork(this, iv, artUri, showName.ifBlank { title }, true, dp(56))
        topRow.addView(iv, LinearLayout.LayoutParams(dp(56), dp(56)).apply { rightMargin = dp(12) })

        val tCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (showName.isNotBlank()) {
            tCol.addView(TextView(this).apply {
                text = showName
                setTextColor(Color.parseColor("#38BDF8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        tCol.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        topRow.addView(tCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(topRow)

        if (shortDesc.isNotBlank()) {
            card.addView(TextView(this).apply {
                text = shortDesc
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(8), 0, dp(4))
            })
        }

        val botRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        botRow.addView(TextView(this).apply {
            text = metaLine.ifBlank { "Odcinek podcastu" }
            setTextColor(if (metaLine.contains("↺")) Color.parseColor("#FF9E2C") else Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        botRow.addView(TextView(this).apply {
            text = "▶"
            setTextColor(Color.parseColor("#080C10"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = ovalBg("#FFFFFF")
            setOnClickListener { handleItemClick(item, fullDesc.ifBlank { shortDesc }) }
        }, LinearLayout.LayoutParams(dp(36), dp(36)))

        card.addView(botRow)
        return card
    }

    private fun handleItemClick(item: MediaItem, knownDesc: String) {
        val md = item.mediaMetadata
        if (md.isBrowsable == true && md.isPlayable != true) {
            subStack.add(BreadcrumbEntry(item.mediaId, md.title?.toString() ?: "Katalog"))
            renderChipsBar()
            reloadCurrentView()
            return
        }
        activeEpisodeFullDesc = knownDesc.ifBlank {
            md.extras?.getString("full_description") ?: md.description?.toString().orEmpty()
        }
        val b = browser ?: return
        val playItem = MediaItem.Builder()
            .setMediaId(item.mediaId)
            .setMediaMetadata(md)
            .setRequestMetadata(item.requestMetadata)
            .build()
        b.setMediaItem(playItem)
        b.prepare()
        b.play()
        uiHandler.postDelayed({ refreshPlayerUi() }, 200L)
    }

    private fun showEmptyNotice(msg: String) {
        contentCol.removeAllViews()
        contentCol.addView(TextView(this).apply {
            text = msg
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(36), dp(20), dp(36))
        })
    }

    // ========================================================================
    // STEROWANIE ODTWARZACZEM, LINIA CZASU I SYNCHRONIZACJA UI
    // ========================================================================

    private fun togglePlayPause() {
        val b = browser ?: return
        if (b.isPlaying) b.pause() else {
            if (b.playbackState == Player.STATE_IDLE) b.prepare()
            b.play()
        }
        uiHandler.postDelayed({ refreshPlayerUi() }, 120L)
    }

    private fun stepBackwardOrPrev() {
        val b = browser ?: return
        if (!b.isCurrentMediaItemLive && b.duration > 0L) {
            b.seekTo(max(0L, b.currentPosition - 15_000L))
        } else {
            b.seekToPrevious()
        }
    }

    private fun stepForwardOrNext() {
        val b = browser ?: return
        if (!b.isCurrentMediaItemLive && b.duration > 0L) {
            b.seekTo(min(b.duration, b.currentPosition + 30_000L))
        } else {
            b.seekToNext()
        }
    }

    private fun sendFavoriteToggle() {
        val b = browser ?: return
        try {
            b.sendCustomCommand(SessionCommand("ACTION_TOGGLE_FAVORITE", Bundle.EMPTY), Bundle.EMPTY)
            Toast.makeText(this, "Zaktualizowano listę Ulubionych ★", Toast.LENGTH_SHORT).show()
            if ((activeTab == MainTab.RADIO && selectedRadioChipId.contains("FAV", ignoreCase = true)) ||
                (activeTab == MainTab.PODCASTS && selectedPodcastChipId.contains("FAV", ignoreCase = true))
            ) {
                uiHandler.postDelayed({ reloadCurrentView() }, 250L)
            }
        } catch (_: Throwable) {}
    }

    private fun cyclePlaybackSpeed() {
        val b = browser ?: return
        if (b.isCurrentMediaItemLive || b.duration <= 0L) {
            b.seekToDefaultPosition()
            b.play()
            Toast.makeText(this, "Doskoczono do transmisji NA ŻYWO", Toast.LENGTH_SHORT).show()
            return
        }
        currentSpeedIdx = (currentSpeedIdx + 1) % speedSteps.size
        val spd = speedSteps.get(currentSpeedIdx)
        b.playbackParameters = PlaybackParameters(spd)
        fpSpeedBtn.text = String.format(Locale.US, "%.2g×", spd)
    }

    private fun cycleSleepTimer() {
        val now = System.currentTimeMillis()
        val remMin = if (sleepDeadlineMs > now) ((sleepDeadlineMs - now) / 60_000L).toInt() else 0
        val nextMin = when {
            remMin == 0 -> 15
            remMin <= 15 -> 30
            remMin <= 30 -> 45
            remMin <= 45 -> 60
            else -> 0
        }
        sleepDeadlineMs = if (nextMin > 0) now + nextMin * 60_000L else 0L
        fpSleepBtn.text = if (nextMin > 0) "⏱ ${nextMin}m" else "⏱ Sen"
        Toast.makeText(
            this,
            if (nextMin > 0) "Wyłącznik czasowy za $nextMin min" else "Wyłącznik czasowy wyłączony",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun checkSleepTimerTick() {
        if (sleepDeadlineMs > 0L && System.currentTimeMillis() >= sleepDeadlineMs) {
            sleepDeadlineMs = 0L
            browser?.pause()
            fpSleepBtn.text = "⏱ Sen"
        }
    }

    private fun refreshPlayerUi() {
        val b = browser
        val playing = b?.isPlaying == true
        val md = b?.mediaMetadata ?: MediaMetadata.EMPTY
        val dur = b?.duration ?: C.TIME_UNSET
        val pos = max(0L, b?.currentPosition ?: 0L)
        val isPodcast = dur > 0L && dur != C.TIME_UNSET && b?.isCurrentMediaItemLive != true

        val rawTitle = md.title?.toString().orEmpty()
        val stationOrShow = md.station?.toString()
            ?: md.artist?.toString()
            ?: md.albumTitle?.toString().orEmpty()
        val subLine = md.subtitle?.toString().orEmpty()
        val artUri = md.artworkUri?.toString().orEmpty()

        if (!isPodcast && rawTitle.isNotBlank() && rawTitle != stationOrShow && rawTitle != lastObservedLiveLine) {
            lastObservedLiveLine = rawTitle
            liveTrackHistory.add(0, rawTitle)
            while (liveTrackHistory.size > 8) liveTrackHistory.removeAt(liveTrackHistory.size - 1)
        }

        joiLensBtn.setActiveState(joiExpanded)
        joiScopeView.setActiveWave(playing || joiExpanded)

        val displayTitle = rawTitle.ifBlank { stationOrShow.ifBlank { "Wybierz stację lub podcast" } }
        miniTitleTv.text = displayTitle
        miniPlayBtn.text = if (playing) "❚❚" else "▶"

        if (isPodcast) {
            val leftMin = max(0L, (dur - pos) / 60_000L)
            miniSubTv.text = "${stationOrShow.ifBlank { "Podcast" }} • pozostało $leftMin min"
            miniProgress.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
        } else {
            miniSubTv.text = stationOrShow.ifBlank { subLine.ifBlank { "Radio internetowe • Na żywo" } }
            miniProgress.progress = if (playing) 1000 else 0
        }

        val sig = "$isPodcast|$stationOrShow|$displayTitle|$artUri"
        if (sig != lastBoundArtworkSig && (stationOrShow.isNotBlank() || rawTitle.isNotBlank())) {
            lastBoundArtworkSig = sig
            val brandName = stationOrShow.ifBlank { displayTitle }
            K2049HdArtworkEngine.bindArtwork(this, miniCoverIv, artUri, brandName, isPodcast, dp(48))
            K2049HdArtworkEngine.bindArtwork(this, fpCoverIv, artUri, brandName, isPodcast, dp(264))
        }

        if (!fullPlayerOpen) return

        fpHeaderKindTv.text = if (isPodcast) "ODTWARZANIE Z PODCASTU" else "STACJA RADIOWA NA ŻYWO"
        fpHeaderShowTv.text = stationOrShow.ifBlank { "MajsterRadio HD" }
        fpTitleTv.text = displayTitle
        fpSubtitleTv.text = if (isPodcast) stationOrShow.ifBlank { subLine } else subLine.ifBlank { stationOrShow }
        fpPlayBtn.text = if (playing) "❚❚" else "▶"

        if (isPodcast) {
            if (!draggingTimeline) {
                fpSeekBar.isEnabled = true
                fpSeekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            }
            fpPosTv.text = formatClock(pos)
            fpDurTv.text = formatClock(dur)
            fpCenterLiveTv.text = "Odcinek podcastu"
            fpPrevBtn.text = "↺ 15"
            fpNextBtn.text = "30 ↻"
            val spd = b?.playbackParameters?.speed ?: 1.0f
            fpSpeedBtn.text = String.format(Locale.US, "%.2g×", spd)
            fpDescHeaderTv.text = "OPIS ODCINKA"
            val desc = activeEpisodeFullDesc.ifBlank {
                md.extras?.getString("full_description") ?: md.description?.toString().orEmpty()
            }
            fpDescBodyTv.text = desc.ifBlank { "Brak dodatkowego opisu tekstowego w kanale RSS tego odcinka." }
        } else {
            fpSeekBar.isEnabled = false
            fpSeekBar.progress = if (playing) 1000 else 0
            fpPosTv.text = formatClock(pos)
            fpDurTv.text = "LIVE"
            fpCenterLiveTv.text = "● NA ŻYWO"
            fpPrevBtn.text = "⏮"
            fpNextBtn.text = "⏭"
            fpSpeedBtn.text = "LIVE"
            fpDescHeaderTv.text = "NA ANTENIE // HISTORIA UTWORÓW"
            fpDescBodyTv.text = if (liveTrackHistory.isNotEmpty()) {
                liveTrackHistory.joinToString("\n• ", prefix = "• ")
            } else {
                "Transmisja strumieniowa HD na żywo (${stationOrShow.ifBlank { displayTitle }})."
            }
        }
    }

    private fun setFullPlayerOpen(open: Boolean) {
        fullPlayerOpen = open
        fpOverlay.visibility = if (open) View.VISIBLE else View.GONE
        if (open) refreshPlayerUi()
    }

    private fun setJoiDrawerOpen(open: Boolean) {
        joiExpanded = open
        joiDrawerCard.visibility = if (open) View.VISIBLE else View.GONE
        joiLensBtn.setActiveState(open)
    }

    private fun triggerJoiMic() {
        joiStatusTv.text = "JOI // NASŁUCHUJĘ POLECENIA…"
        val ok = K2049JoiReflectiveBridge.triggerVoiceListen(this)
        if (!ok) {
            joiStatusTv.text = "JOI // WPISZ POLECENIE PONIŻEJ"
        }
    }

    private fun sendTextToJoi(cmd: String) {
        joiStatusTv.text = "JOI // PRZETWARZAM: $cmd"
        val handled = K2049JoiReflectiveBridge.sendTextCommand(this, cmd)
        if (!handled) {
            selectMainTab(MainTab.SEARCH)
            searchEt.setText(cmd)
            performBrowserSearch(cmd)
        }
    }

    private fun toggleVoiceGuardService() {
        val prefs = getSharedPreferences("majster_prefs", Context.MODE_PRIVATE)
        val cur = prefs.getBoolean("voice_guard_active", false)
        try {
            if (cur) {
                stopService(Intent(this, VoiceGuardService::class.java))
                prefs.edit().putBoolean("voice_guard_active", false).apply()
            } else {
                ContextCompat.startForegroundService(this, Intent(this, VoiceGuardService::class.java))
                prefs.edit().putBoolean("voice_guard_active", true).apply()
            }
        } catch (_: Throwable) {}
        uiHandler.postDelayed({ refreshGuardUi() }, 180L)
    }

    private fun refreshGuardUi() {
        val on = getSharedPreferences("majster_prefs", Context.MODE_PRIVATE).getBoolean("voice_guard_active", false)
        guardPillBtn.text = if (on) "● TŁO AKTYWNE" else "○ TŁO"
        guardPillBtn.setTextColor(if (on) Color.parseColor("#FF9E2C") else Color.parseColor("#94A3B8"))
        guardPillBtn.background = if (on) boxBg("#1B140B", "#FF9E2C", 16) else boxBg("#0E151D", "#263544", 16)
    }

    private fun hideKeyboard(v: View) {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(v.windowToken, 0)
        } catch (_: Throwable) {}
    }

    private fun formatClock(ms: Long): String {
        val totalSec = max(0L, ms / 1000L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    // ========================================================================
    // WIDOKI CRT + AUTORSKA SOCZEWKA JOI + OSCYLOSKOP + SILNIK OKŁADEK HD
    // ========================================================================

    private class K2049CrtBackdropView(ctx: Context) : View(ctx) {
        private val scanPaint = Paint().apply {
            color = Color.argb(18, 0, 229, 255)
            strokeWidth = 1f
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            glowPaint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(Color.parseColor("#071319"), Color.parseColor("#050A0E"), Color.parseColor("#0B0F14")),
                null, Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, glowPaint)
            var y = 0f
            val step = max(4f, resources.displayMetrics.density * 3f)
            while (y < h) {
                canvas.drawLine(0f, y, w, y, scanPaint)
                y += step
            }
        }
    }

    private class K2049JoiLensView(ctx: Context) : View(ctx) {
        private val ringOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density * 1.8f
            color = Color.parseColor("#38BDF8")
        }
        private val ringInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density * 1.5f
            color = Color.parseColor("#FF9E2C")
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#FF9E2C")
        }
        private val bgFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#101A24")
        }
        private var active = false

        fun setActiveState(on: Boolean) {
            if (active != on) {
                active = on
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = min(cx, cy) - resources.displayMetrics.density * 2f
            if (r <= 0f) return
            bgFill.color = if (active) Color.parseColor("#1F170D") else Color.parseColor("#101A24")
            canvas.drawCircle(cx, cy, r, bgFill)
            canvas.drawCircle(cx, cy, r, ringOuter)
            canvas.drawCircle(cx, cy, r * 0.64f, ringInner)
            canvas.drawCircle(cx, cy, r * (if (active) 0.30f else 0.22f), corePaint)
        }
    }

    private class K2049ScopeCanvasView(ctx: Context) : View(ctx) {
        private val gridPaint = Paint().apply {
            color = Color.argb(28, 148, 163, 184)
            strokeWidth = 1f
        }
        private val amberWave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density * 1.8f
            color = Color.parseColor("#FF9E2C")
        }
        private val cyanWave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density * 1.4f
            color = Color.parseColor("#38BDF8")
        }
        private val pathA = Path()
        private val pathB = Path()
        private var phase = 0.0
        private var active = false

        fun setActiveWave(on: Boolean) {
            active = on
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val mid = h / 2f
            canvas.drawLine(0f, mid, w, mid, gridPaint)

            pathA.reset()
            pathB.reset()
            val amp = if (active) h * 0.34f else h * 0.09f
            var x = 0f
            val step = max(4f, w / 64f)
            while (x <= w) {
                val nx = x / w
                val env = sin(nx * Math.PI).toFloat()
                val y1 = mid + (sin(nx * 10.0 + phase) * amp * env).toFloat()
                val y2 = mid + (cos(nx * 8.0 - phase * 1.3) * amp * 0.72f * env).toFloat()
                if (x == 0f) {
                    pathA.moveTo(x, y1)
                    pathB.moveTo(x, y2)
                } else {
                    pathA.lineTo(x, y1)
                    pathB.lineTo(x, y2)
                }
                x += step
            }
            canvas.drawPath(pathB, cyanWave)
            canvas.drawPath(pathA, amberWave)
            if (visibility == VISIBLE) {
                phase += if (active) 0.28 else 0.08
                postInvalidateDelayed(45L)
            }
        }
    }

    private object K2049HdArtworkEngine {
        private data class StudioPalette(val topColor: Int, val bottomColor: Int, val accentColor: Int)

        private val memCache = object : LruCache<String, Bitmap>(48) {}
        private val netPool = Executors.newFixedThreadPool(3)
        private val mainHandler = Handler(Looper.getMainLooper())

        fun bindArtwork(ctx: Context, target: ImageView, rawUrl: String, brandTitle: String, isPodcast: Boolean, sizePx: Int) {
            val px = max(160, sizePx)
            val hdUrl = upgradeArtworkUrlToHd(rawUrl)
            val cacheKey = "${hdUrl}|${brandTitle}|$px"
            target.tag = cacheKey

            memCache.get(cacheKey)?.let {
                target.setImageBitmap(it)
                return
            }

            // Natychmiastowy ostry logotyp wektorowy HD jako baza
            val fallbackBmp = renderBrandBitmap(brandTitle, isPodcast, px)
            target.setImageBitmap(fallbackBmp)

            val appCtx = ctx.applicationContext
            netPool.execute {
                val resolvedUrl = when {
                    hdUrl.startsWith("http", ignoreCase = true) -> hdUrl
                    isPodcast && brandTitle.isNotBlank() -> lookupItunesHdCover(brandTitle)
                    else -> ""
                }
                if (resolvedUrl.isBlank()) return@execute

                val downloaded = fetchAndCacheBitmap(appCtx, resolvedUrl, px)
                if (downloaded != null && downloaded.width >= 96 && downloaded.height >= 96) {
                    val rounded = roundSquareBitmap(downloaded, px)
                    memCache.put(cacheKey, rounded)
                    mainHandler.post {
                        if (target.tag == cacheKey) target.setImageBitmap(rounded)
                    }
                }
            }
        }

        private fun upgradeArtworkUrlToHd(url: String): String {
            if (url.isBlank()) return ""
            return url
                .replace("100x100bb", "600x600bb")
                .replace("200x200bb", "600x600bb")
                .replace("300x300bb", "600x600bb")
        }

        private fun lookupItunesHdCover(showTitle: String): String {
            return try {
                val q = URLEncoder.encode(showTitle, "UTF-8")
                val u = URL("https://itunes.apple.com/search?term=$q&country=pl&media=podcast&limit=1")
                val conn = (u.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4500
                    readTimeout = 4500
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONObject(body).optJSONArray("results")
                if (arr != null && arr.length() > 0) {
                    upgradeArtworkUrlToHd(arr.getJSONObject(0).optString("artworkUrl600", ""))
                } else ""
            } catch (_: Throwable) {
                ""
            }
        }

        private fun fetchAndCacheBitmap(ctx: Context, url: String, reqPx: Int): Bitmap? {
            return try {
                val dir = File(ctx.cacheDir, "k2049_hd_art").apply { if (!exists()) mkdirs() }
                val file = File(dir, "art_${abs(url.hashCode())}.png")
                if (file.exists() && file.length() > 512L) {
                    BitmapFactory.decodeFile(file.absolutePath)?.let { return it }
                }
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "MajsterRadio/2.0")
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
                val targetSide = min(600, max(reqPx, 256))
                val scaled = Bitmap.createScaledBitmap(raw, targetSide, targetSide, true)
                FileOutputStream(file).use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
                scaled
            } catch (_: Throwable) {
                null
            }
        }

        private fun roundSquareBitmap(src: Bitmap, sidePx: Int): Bitmap {
            val out = Bitmap.createBitmap(sidePx, sidePx, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            val shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val m = Matrix()
            val scale = max(sidePx.toFloat() / src.width, sidePx.toFloat() / src.height)
            m.setScale(scale, scale)
            shader.setLocalMatrix(m)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader }
            val r = sidePx * 0.16f
            c.drawRoundRect(RectF(0f, 0f, sidePx.toFloat(), sidePx.toFloat()), r, r, p)
            return out
        }

        fun renderBrandBitmap(title: String, isPodcast: Boolean, sidePx: Int): Bitmap {
            val s = max(160, sidePx)
            val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val fs = s.toFloat()
            val rad = fs * 0.16f
            val low = title.lowercase(Locale.ROOT)

            val pal = when {
                low.contains("zet") && !low.contains("chilli") ->
                    StudioPalette(Color.parseColor("#E11D2E"), Color.parseColor("#B80D1D"), Color.WHITE)
                low.contains("eska") ->
                    StudioPalette(Color.parseColor("#F8FAFC"), Color.parseColor("#E2E8F0"), Color.parseColor("#0066CC"))
                low.contains("złote") || low.contains("zlote") ->
                    StudioPalette(Color.parseColor("#6D12B8"), Color.parseColor("#4A0882"), Color.parseColor("#FF2E4C"))
                low.contains("vox") ->
                    StudioPalette(Color.parseColor("#0066FF"), Color.parseColor("#00359E"), Color.parseColor("#FF3B9A"))
                low.contains("melo") ->
                    StudioPalette(Color.parseColor("#D4FF00"), Color.parseColor("#AEEA00"), Color.parseColor("#1E1B4B"))
                low.contains("357") ->
                    StudioPalette(Color.parseColor("#1C1917"), Color.parseColor("#0C0A09"), Color.parseColor("#FF6B00"))
                low.contains("rmf") ->
                    StudioPalette(Color.parseColor("#FFD600"), Color.parseColor("#F5B800"), Color.parseColor("#003399"))
                low.contains("tok") ->
                    StudioPalette(Color.parseColor("#003B4F"), Color.parseColor("#002230"), Color.parseColor("#FACC15"))
                low.contains("plus") ->
                    StudioPalette(Color.parseColor("#F5ECE6"), Color.parseColor("#E8DDD5"), Color.parseColor("#D91E2A"))
                isPodcast ->
                    StudioPalette(Color.parseColor("#132334"), Color.parseColor("#0B141E"), Color.parseColor("#38BDF8"))
                else ->
                    StudioPalette(Color.parseColor("#1A2430"), Color.parseColor("#0E151E"), Color.parseColor("#FF9E2C"))
            }

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(0f, 0f, fs, fs, pal.topColor, pal.bottomColor, Shader.TileMode.CLAMP)
            }
            c.drawRoundRect(RectF(0f, 0f, fs, fs), rad, rad, bgPaint)

            val label = when {
                low.contains("zet") && !low.contains("chilli") -> "ZET"
                low.contains("eska") -> "eska"
                low.contains("vox") -> "VOX"
                low.contains("melo") -> "melo."
                low.contains("357") -> "357"
                low.contains("nowy świat") || low.contains("nowy swiat") -> "RNŚ"
                low.contains("rmf") -> "RMF"
                low.contains("tok") -> "TOK"
                low.contains("plus") -> "Plus"
                else -> title.trim().split(Regex("\\s+")).take(2).joinToString(" ") { w ->
                    if (w.length <= 5) w.uppercase(Locale.ROOT) else w.take(4).uppercase(Locale.ROOT)
                }.ifBlank { "HD" }
            }

            val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = pal.accentColor
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
                textSize = if (label.length <= 4) fs * 0.34f else fs * 0.21f
            }
            val yPos = fs * 0.54f - (txtPaint.descent() + txtPaint.ascent()) / 2f
            c.drawText(label, fs * 0.5f, yPos, txtPaint)
            return bmp
        }
    }

    private object K2049JoiReflectiveBridge {
        fun triggerVoiceListen(ctx: Context): Boolean {
            return try {
                val cls = JoiAssistant::class.java
                val inst = cls.getField("INSTANCE").get(null)
                val candidates = listOf(
                    "triggerManualListen",
                    "triggerInteractiveListen",
                    "triggerHeadsetTouchListen",
                    "startListening",
                    "listenOnce"
                )
                for (name in candidates) {
                    val m = cls.methods.firstOrNull {
                        it.name == name && it.parameterTypes.size == 1 &&
                            Context::class.java.isAssignableFrom(it.parameterTypes.get(0))
                    }
                    if (m != null) {
                        m.invoke(inst, ctx)
                        return true
                    }
                }
                false
            } catch (_: Throwable) {
                false
            }
        }

        fun sendTextCommand(ctx: Context, command: String): Boolean {
            return try {
                val cls = JoiAssistant::class.java
                val inst = cls.getField("INSTANCE").get(null)
                val m = cls.methods.firstOrNull {
                    it.parameterTypes.size == 2 &&
                        Context::class.java.isAssignableFrom(it.parameterTypes.get(0)) &&
                        it.parameterTypes.get(1) == String::class.java &&
                        (it.name.contains("Command", ignoreCase = true) ||
                            it.name.contains("Text", ignoreCase = true) ||
                            it.name.contains("Query", ignoreCase = true) ||
                            it.name.contains("handle", ignoreCase = true))
                }
                if (m != null) {
                    m.invoke(inst, ctx, command)
                    true
                } else false
            } catch (_: Throwable) {
                false
            }
        }
    }
}
