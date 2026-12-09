package pl.majsterradio

import android.Manifest
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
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
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.sin

private enum class MainTab { RADIO, PODCASTS, SEARCH }

class K2049LensButtonView(context: Context) : View(context) {
    var activeState: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private var pulsePhase = 0f
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val animator = object : Runnable {
        override fun run() {
            if (activeState && isAttachedToWindow) {
                pulsePhase += 0.18f
                invalidate()
                postDelayed(this, 45L)
            }
        }
    }

    fun refreshAnimation() {
        removeCallbacks(animator)
        if (activeState) post(animator)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(animator)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val rMax = minOf(width, height) * 0.45f
        val boost = if (activeState) (sin(pulsePhase) * 0.06f + 0.06f) else 0f

        corePaint.color = Color.parseColor(if (activeState) "#162636" else "#0C131D")
        canvas.drawCircle(cx, cy, rMax, corePaint)

        ringPaint.strokeWidth = rMax * 0.13f
        ringPaint.color = Color.parseColor(if (activeState) "#00E5FF" else "#00B8D4")
        canvas.drawCircle(cx, cy, rMax * (0.90f + boost * 0.3f), ringPaint)

        ringPaint.strokeWidth = rMax * 0.10f
        ringPaint.color = Color.parseColor(if (activeState) "#FFAB00" else "#FF8A00")
        canvas.drawCircle(cx, cy, rMax * 0.58f, ringPaint)

        corePaint.color = Color.parseColor(if (activeState) "#FFD54F" else "#FF8A00")
        canvas.drawCircle(cx, cy, rMax * (0.24f + boost), corePaint)
    }
}

class K2049WaveView(context: Context) : View(context) {
    var active: Boolean = false
        set(value) {
            field = value
            removeCallbacks(tick)
            if (value) post(tick) else invalidate()
        }

    private var phase = 0f
    private val pathCyan = Path()
    private val pathAmber = Path()
    private val paintCyan = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        color = Color.parseColor("#00DCEB")
    }
    private val paintAmber = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
        color = Color.parseColor("#FF8A00")
    }
    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = Color.parseColor("#1E2D3D")
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            phase += if (active) 0.34f else 0.08f
            invalidate()
            if (active) postDelayed(this, 36L)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val midY = h * 0.5f
        canvas.drawLine(0f, midY, w, midY, baselinePaint)

        if (!active) return
        pathCyan.reset()
        pathAmber.reset()
        val steps = 48
        val amp = h * 0.36f
        for (i in 0..steps) {
            val t = i.toFloat() / steps.toFloat()
            val x = t * w
            val env = sin(t * Math.PI).toFloat()
            val y1 = midY + sin(t * 14f + phase) * amp * env
            val y2 = midY + sin(t * 10f - phase * 1.3f) * (amp * 0.68f) * env
            if (i == 0) {
                pathCyan.moveTo(x, y1)
                pathAmber.moveTo(x, y2)
            } else {
                pathCyan.lineTo(x, y1)
                pathAmber.lineTo(x, y2)
            }
        }
        canvas.drawPath(pathAmber, paintAmber)
        canvas.drawPath(pathCyan, paintCyan)
    }
}

class MainActivity : ComponentActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var browserFuture: ListenableFuture<MediaBrowser>? = null
    private val browser: MediaBrowser?
        get() = if (browserFuture?.isDone == true) runCatching { browserFuture?.get() }.getOrNull() else null

    private var activeTab: MainTab = MainTab.RADIO
    private var currentItems: List<MediaItem> = emptyList()
    private var selectedChipId: String = ""
    private var lastPodcastCategoryParentId: String = ""
    private var insidePodcastChannelEpisodes: Boolean = false

    private var joiPanelExpanded: Boolean = false
    private var userDraggingSeek: Boolean = false
    private var searchDebounceJob: Job? = null
    private var sleepTimerDeadlineMs: Long = 0L
    private var sleepTimerRunnable: Runnable? = null

    private val bmpMemCache = object : LruCache<String, Bitmap>(96) {}

    // Widoki głównego ekranu
    private lateinit var guardPillBtn: TextView
    private lateinit var topLensBtn: K2049LensButtonView
    private lateinit var joiDrawerContainer: LinearLayout
    private lateinit var joiWaveView: K2049WaveView
    private lateinit var joiStatusTv: TextView
    private lateinit var joiCommandInput: EditText
    private lateinit var joiMuteVoiceBtn: TextView

    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var chipContainer: LinearLayout
    private lateinit var searchBarContainer: LinearLayout
    private lateinit var searchEditText: EditText
    private lateinit var emptyStateTv: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var catalogAdapter: K2049CatalogAdapter

    // Dolny mini-player i nawigacja
    private lateinit var miniPlayerCard: LinearLayout
    private lateinit var miniArtIv: ImageView
    private lateinit var miniTitleTv: TextView
    private lateinit var miniSubTv: TextView
    private lateinit var miniStarBtn: TextView
    private lateinit var miniPlayBtn: TextView
    private lateinit var miniProgressFill: View

    private lateinit var tabRadioBtn: TextView
    private lateinit var tabPodcastsBtn: TextView
    private lateinit var tabSearchBtn: TextView

    // Pełnoekranowy odtwarzacz (Overlay)
    private lateinit var fullPlayerOverlay: FrameLayout
    private lateinit var fullHeaderTypeTv: TextView
    private lateinit var fullHeaderStationTv: TextView
    private lateinit var fullLensBtn: K2049LensButtonView
    private lateinit var fullStarBtn: TextView
    private lateinit var fullArtIv: ImageView
    private lateinit var fullTitleTv: TextView
    private lateinit var fullSubtitleTv: TextView
    private lateinit var fullSeekBar: SeekBar
    private lateinit var fullPosTv: TextView
    private lateinit var fullModeBadgeTv: TextView
    private lateinit var fullDurTv: TextView
    private lateinit var fullQualityOrSpeedBtn: TextView
    private lateinit var fullPrevBtn: TextView
    private lateinit var fullPlayPauseBtn: TextView
    private lateinit var fullNextBtn: TextView
    private lateinit var fullSleepBtn: TextView
    private lateinit var fullDescHeaderTv: TextView
    private lateinit var fullDescBodyTv: TextView

    private val progressTickRunnable = object : Runnable {
        override fun run() {
            updateTimelineOnly()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val uiBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncUiWithState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RadioCommander.init(this)
        JoiAssistant.init(this)

        window.statusBarColor = Color.parseColor("#060A10")
        window.navigationBarColor = Color.parseColor("#060A10")

        setContentView(buildRootLayout())

        RadioCommander.onStateChanged = {
            runOnUiThread { syncUiWithState() }
        }

        // Po wykonaniu komendy glosowej szufladka chowa sie automatycznie,
        // wiec kolejne klikniecie ikony [◎] od razu otwiera mikrofon bez klikania MÓW
        JoiAssistant.onAutoCloseDrawerRequested = {
            mainHandler.postDelayed({
                if (!JoiAssistant.isSessionActive) {
                    setJoiDrawerExpanded(false)
                }
            }, 650L)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    fullPlayerOverlay.visibility == View.VISIBLE -> {
                        fullPlayerOverlay.visibility = View.GONE
                    }
                    joiPanelExpanded -> {
                        JoiAssistant.cancelActiveSession(this@MainActivity)
                        setJoiDrawerExpanded(false)
                    }
                    activeTab == MainTab.PODCASTS && insidePodcastChannelEpisodes && lastPodcastCategoryParentId.isNotBlank() -> {
                        insidePodcastChannelEpisodes = false
                        loadChildrenIntoGrid(lastPodcastCategoryParentId)
                    }
                    activeTab != MainTab.RADIO -> {
                        switchMainTab(MainTab.RADIO)
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        connectMediaBrowser()
        syncUiWithState()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(RadioCommander.ACTION_UI_UPDATE)
            addAction("pl.majsterradio.VOICE_GUARD_CHANGED")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(uiBroadcastReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(uiBroadcastReceiver, filter)
        }
        mainHandler.post(progressTickRunnable)
        syncUiWithState()
    }

    override fun onStop() {
        mainHandler.removeCallbacks(progressTickRunnable)
        runCatching { unregisterReceiver(uiBroadcastReceiver) }
        super.onStop()
    }

    override fun onDestroy() {
        if (JoiAssistant.onAutoCloseDrawerRequested != null) {
            JoiAssistant.onAutoCloseDrawerRequested = null
        }
        browserFuture?.let { MediaBrowser.releaseFuture(it) }
        uiScope.cancel()
        super.onDestroy()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun roundBg(fillHex: String, strokeHex: String? = null, radiusDp: Int = 16, strokeWidthDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) {
                setStroke(dp(strokeWidthDp).coerceAtLeast(1), Color.parseColor(strokeHex))
            }
        }

    private fun buildRootLayout(): View {
        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#060A10"))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // 1. Pasek nagłówka K-2049 // AUDIO + TŁO + [◎]
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(8))
        }

        val amberAccentBar = View(this).apply {
            background = roundBg("#FF8A00", null, 4)
            layoutParams = LinearLayout.LayoutParams(dp(5), dp(28)).apply { rightMargin = dp(10) }
        }
        headerRow.addView(amberAccentBar)

        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        brandCol.addView(TextView(this).apply {
            text = "K-2049 // AUDIO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.04f
        })
        brandCol.addView(TextView(this).apply {
            text = "CRT HUD • HD STREAM"
            setTextColor(Color.parseColor("#00BCD4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            letterSpacing = 0.08f
        })
        headerRow.addView(brandCol)

        guardPillBtn = TextView(this).apply {
            text = "◦ TŁO"
            setTextColor(Color.parseColor("#B0BEC5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = roundBg("#0D1520", "#223244", 18)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(10)
            }
            setOnClickListener { toggleBackgroundVoiceGuard() }
        }
        headerRow.addView(guardPillBtn)

        topLensBtn = K2049LensButtonView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            setOnClickListener { onLensButtonTapped() }
        }
        headerRow.addView(topLensBtn)
        mainCol.addView(headerRow)

        // 2. Kompaktowa szufladka asystentki JOI (domyślnie zwinięta)
        joiDrawerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundBg("#0B131E", "#00DCEB", 16, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(12), dp(2), dp(12), dp(6))
            }
        }

        val joiTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        joiStatusTv = TextView(this).apply {
            text = "JOI GOTOWA • MÓW POLECENIE"
            setTextColor(Color.parseColor("#00E5FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        joiTopRow.addView(joiStatusTv)

        val speakAgainBtn = TextView(this).apply {
            text = "🎤 MÓW"
            setTextColor(Color.parseColor("#060A10"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundBg("#00DCEB", null, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { startJoiListeningWithPermCheck() }
        }
        joiTopRow.addView(speakAgainBtn)

        joiMuteVoiceBtn = TextView(this).apply {
            text = if (RadioCommander.ttsMuted) "🔇 GŁOS" else "🔊 GŁOS"
            setTextColor(Color.parseColor("#CFD8DC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = roundBg("#14202E", "#283A4E", 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(6)
            }
            setOnClickListener {
                RadioCommander.setVoiceMuted(!RadioCommander.ttsMuted)
                syncUiWithState()
            }
        }
        joiTopRow.addView(joiMuteVoiceBtn)

        val closeDrawerBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#90A4AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                JoiAssistant.cancelActiveSession(this@MainActivity)
                setJoiDrawerExpanded(false)
            }
        }
        joiTopRow.addView(closeDrawerBtn)
        joiDrawerContainer.addView(joiTopRow)

        joiWaveView = K2049WaveView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
        }
        joiDrawerContainer.addView(joiWaveView)

        val joiInputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        joiCommandInput = EditText(this).apply {
            hint = "Wpisz polecenie dla Joi (np. włącz Radio 357, Górczyk 615)..."
            setHintTextColor(Color.parseColor("#607D8B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundBg("#070D14", "#1E2F42", 12)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    submitJoiTypedCommand()
                    true
                } else false
            }
        }
        joiInputRow.addView(joiCommandInput)

        val sendCmdBtn = TextView(this).apply {
            text = "WYŚLIJ"
            setTextColor(Color.parseColor("#060A10"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundBg("#FF9800", null, 12)
            setOnClickListener { submitJoiTypedCommand() }
        }
        joiInputRow.addView(sendCmdBtn)
        joiDrawerContainer.addView(joiInputRow)
        mainCol.addView(joiDrawerContainer)

        // 3. Poziomy pasek kategorii (Chipy)
        chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(10), dp(4), dp(10), dp(6))
        }
        chipContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chipScroll.addView(chipContainer)
        mainCol.addView(chipScroll)

        // 4. Pasek wyszukiwarki dla zakładki SZUKAJ
        searchBarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        searchEditText = EditText(this).apply {
            hint = "Szukaj polskich stacji radiowych i podcastów..."
            setHintTextColor(Color.parseColor("#607D8B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundBg("#0D1520", "#26384C", 16)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (activeTab == MainTab.SEARCH) {
                        val q = s?.toString()?.trim().orEmpty()
                        searchDebounceJob?.cancel()
                        searchDebounceJob = uiScope.launch {
                            kotlinx.coroutines.delay(320L)
                            executeLibrarySearch(q)
                        }
                    }
                }
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    hideKeyboard(this)
                    executeLibrarySearch(text?.toString()?.trim().orEmpty())
                    true
                } else false
            }
        }
        searchBarContainer.addView(searchEditText)
        mainCol.addView(searchBarContainer)

        // 5. Lista / Siatka kart stacji i podcastów
        val listFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        catalogAdapter = K2049CatalogAdapter()
        val gridLm = GridLayoutManager(this, 2).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    val item = currentItems.getOrNull(position) ?: return 1
                    if (activeTab == MainTab.SEARCH) return 2
                    return if (isPodcastEpisodeItem(item)) 2 else 1
                }
            }
        }
        recyclerView = RecyclerView(this).apply {
            layoutManager = gridLm
            adapter = catalogAdapter
            clipToPadding = false
            setPadding(dp(10), dp(4), dp(10), dp(12))
        }
        listFrame.addView(recyclerView)

        emptyStateTv = TextView(this).apply {
            text = "Ładowanie katalogu..."
            setTextColor(Color.parseColor("#78909C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        listFrame.addView(emptyStateTv)
        mainCol.addView(listFrame)

        // 6. Dolny Mini-Player z osią czasu i gwiazdką ulubionych
        miniPlayerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#0D1520", "#FF8A00", 18, 1)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(10), dp(4), dp(10), dp(8))
            }
            setOnClickListener { openFullPlayerOverlay() }
        }

        val miniRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(8))
        }

        miniArtIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundBg("#162230", null, 10)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply { rightMargin = dp(10) }
        }
        miniRow.addView(miniArtIv)

        val miniTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        miniTitleTv = TextView(this).apply {
            text = "Terminal K-2049"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        miniSubTv = TextView(this).apply {
            text = "Wybierz stację lub podcast"
            setTextColor(Color.parseColor("#90A4AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        miniTextCol.addView(miniTitleTv)
        miniTextCol.addView(miniSubTv)
        miniRow.addView(miniTextCol)

        miniStarBtn = TextView(this).apply {
            text = "☆"
            setTextColor(Color.parseColor("#FFB300"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                val fav = RadioCommander.toggleCurrentItemFavorite(this@MainActivity)
                Toast.makeText(this@MainActivity, if (fav) "Dodano do Ulubionych" else "Usunięto z Ulubionych", Toast.LENGTH_SHORT).show()
                syncUiWithState()
                if (selectedChipId == "tab_fav_radios" || selectedChipId == "pod_sub_favorites") {
                    loadChildrenIntoGrid(selectedChipId)
                }
            }
        }
        miniRow.addView(miniStarBtn)

        miniPlayBtn = TextView(this).apply {
            text = "▶"
            setTextColor(Color.parseColor("#060A10"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundBg("#FF9800", null, 22)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(4) }
            setOnClickListener { RadioCommander.togglePlayPause(this@MainActivity) }
        }
        miniRow.addView(miniPlayBtn)
        miniPlayerCard.addView(miniRow)

        val miniProgTrack = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#1A2636"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
                setMargins(dp(12), 0, dp(12), dp(2))
            }
        }
        miniProgressFill = View(this).apply {
            setBackgroundColor(Color.parseColor("#FF9800"))
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        miniProgTrack.addView(miniProgressFill)
        miniPlayerCard.addView(miniProgTrack)
        mainCol.addView(miniPlayerCard)

        // 7. Dolny pasek 3 zakładek: RADIO | PODCASTY | SZUKAJ
        val bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(2), dp(10), dp(10))
        }
        tabRadioBtn = buildBottomTabButton("RADIO") { switchMainTab(MainTab.RADIO) }
        tabPodcastsBtn = buildBottomTabButton("PODCASTY") { switchMainTab(MainTab.PODCASTS) }
        tabSearchBtn = buildBottomTabButton("🔍 SZUKAJ") { switchMainTab(MainTab.SEARCH) }
        bottomNav.addView(tabRadioBtn)
        bottomNav.addView(tabPodcastsBtn)
        bottomNav.addView(tabSearchBtn)
        mainCol.addView(bottomNav)

        rootFrame.addView(mainCol)
        rootFrame.addView(buildFullPlayerOverlay())

        updateBottomTabStyles()
        return rootFrame
    }

    private fun buildBottomTabButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(11), dp(8), dp(11))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(4), 0, dp(4), 0)
            }
            setOnClickListener { onClick() }
        }

    private fun buildFullPlayerOverlay(): FrameLayout {
        fullPlayerOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setBackgroundColor(Color.parseColor("#060A10"))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(24))
        }

        // Nagłówek pełnego ekranu
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val collapseBtn = TextView(this).apply {
            text = "∨"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(14), dp(4))
            setOnClickListener { fullPlayerOverlay.visibility = View.GONE }
        }
        topBar.addView(collapseBtn)

        val headerCenter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fullHeaderTypeTv = TextView(this).apply {
            text = "STACJA RADIOWA NA ŻYWO"
            setTextColor(Color.parseColor("#78909C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.06f
        }
        fullHeaderStationTv = TextView(this).apply {
            text = "MajsterRadio"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        headerCenter.addView(fullHeaderTypeTv)
        headerCenter.addView(fullHeaderStationTv)
        topBar.addView(headerCenter)

        fullLensBtn = K2049LensButtonView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { rightMargin = dp(8) }
            setOnClickListener {
                fullPlayerOverlay.visibility = View.GONE
                onLensButtonTapped()
            }
        }
        topBar.addView(fullLensBtn)

        fullStarBtn = TextView(this).apply {
            text = "☆"
            setTextColor(Color.parseColor("#FFB300"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener {
                val fav = RadioCommander.toggleCurrentItemFavorite(this@MainActivity)
                Toast.makeText(this@MainActivity, if (fav) "Dodano do Ulubionych" else "Usunięto z Ulubionych", Toast.LENGTH_SHORT).show()
                syncUiWithState()
            }
        }
        topBar.addView(fullStarBtn)
        col.addView(topBar)

        // Duża okładka
        val artWrap = FrameLayout(this).apply {
            background = roundBg("#0F1824", "#1F2F42", 26, 1)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(dp(276), dp(276)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(18)
                bottomMargin = dp(18)
            }
        }
        fullArtIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundBg("#0F1824", null, 22)
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        artWrap.addView(fullArtIv)
        col.addView(artWrap)

        // Tytuł i podtytuł
        fullTitleTv = TextView(this).apply {
            text = "Terminal K-2049"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(fullTitleTv)

        fullSubtitleTv = TextView(this).apply {
            text = "Gotowy do odbioru"
            setTextColor(Color.parseColor("#00BCD4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(12)
            }
        }
        col.addView(fullSubtitleTv)

        // Suwak osi czasu
        fullSeekBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && RadioCommander.isPodcastMode) {
                        val dur = RadioCommander.getDurationMs()
                        if (dur > 0L) {
                            fullPosTv.text = formatClockMs((dur * progress) / 1000L)
                        }
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    userDraggingSeek = true
                }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    userDraggingSeek = false
                    if (RadioCommander.isPodcastMode) {
                        val dur = RadioCommander.getDurationMs()
                        val prog = seekBar?.progress ?: 0
                        if (dur > 0L) RadioCommander.seekToMs((dur * prog) / 1000L)
                    }
                }
            })
        }
        col.addView(fullSeekBar)

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(14))
        }
        fullPosTv = TextView(this).apply {
            text = "0:00"
            setTextColor(Color.parseColor("#90A4AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fullModeBadgeTv = TextView(this).apply {
            text = "● NA ŻYWO"
            setTextColor(Color.parseColor("#FF9800"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fullDurTv = TextView(this).apply {
            text = "LIVE"
            setTextColor(Color.parseColor("#90A4AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        timeRow.addView(fullPosTv)
        timeRow.addView(fullModeBadgeTv)
        timeRow.addView(fullDurTv)
        col.addView(timeRow)

        // Rząd kontrolek odtwarzacza (Jakość/Prędkość | Cofnij | Play/Pause | Dalej | Sen)
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(20)
            }
        }

        fullQualityOrSpeedBtn = TextView(this).apply {
            text = "AUTO HD"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundBg("#101A26", "#26384C", 18)
            setOnClickListener { onQualityOrSpeedButtonClicked() }
        }
        controlsRow.addView(fullQualityOrSpeedBtn)

        fullPrevBtn = TextView(this).apply {
            text = "⏮"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(-15_000L)
                else RadioCommander.prevRadioPreset(speakConfirm = false)
            }
        }
        controlsRow.addView(fullPrevBtn)

        fullPlayPauseBtn = TextView(this).apply {
            text = "▶"
            setTextColor(Color.parseColor("#060A10"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundBg("#FFFFFF", null, 34)
            layoutParams = LinearLayout.LayoutParams(dp(68), dp(68)).apply {
                setMargins(dp(10), 0, dp(10), 0)
            }
            setOnClickListener { RadioCommander.togglePlayPause(this@MainActivity) }
        }
        controlsRow.addView(fullPlayPauseBtn)

        fullNextBtn = TextView(this).apply {
            text = "⏭"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(30_000L)
                else RadioCommander.nextRadioPreset(speakConfirm = false)
            }
        }
        controlsRow.addView(fullNextBtn)

        fullSleepBtn = TextView(this).apply {
            text = "⏱ Sen"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundBg("#101A26", "#26384C", 18)
            setOnClickListener { showSleepTimerDialog() }
        }
        controlsRow.addView(fullSleepBtn)
        col.addView(controlsRow)

        // Karta dolna: Ramówka stacji (EPG) w trybie Radia LUB Opis odcinka w trybie Podcastu
        val infoCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#0B131E", "#1C2B3D", 18, 1)
            setPadding(dp(16), dp(14), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        fullDescHeaderTv = TextView(this).apply {
            text = "RAMÓWKA STACJI (EPG) // NA ANTENIE"
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.05f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        fullDescBodyTv = TextView(this).apply {
            text = "Wybierz stację, aby wyświetlić aktualną ramówkę oraz utwory na antenie."
            setTextColor(Color.parseColor("#CFD8DC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.28f)
        }
        infoCard.addView(fullDescHeaderTv)
        infoCard.addView(fullDescBodyTv)
        col.addView(infoCard)

        scroll.addView(col)
        fullPlayerOverlay.addView(scroll)
        return fullPlayerOverlay
    }

    // --- OBSŁUGA PRZYCISKU SOCZEWKI JOI [◎] BEZ KONIECZNOŚCI KLIKANIA „MÓW” ---
    private fun onLensButtonTapped() {
        if (JoiAssistant.isSessionActive) {
            // Jeśli Joi aktualnie słucha lub mówi -> przerywamy i chowamy szufladkę
            JoiAssistant.cancelActiveSession(this)
            setJoiDrawerExpanded(false)
        } else {
            // Zawsze otwiera szufladkę (lub utrzymuje otwartą) i NATYCHMIAST włącza nasłuch mikrofonu
            setJoiDrawerExpanded(true)
            startJoiListeningWithPermCheck()
        }
    }

    private fun setJoiDrawerExpanded(expanded: Boolean) {
        joiPanelExpanded = expanded
        joiDrawerContainer.visibility = if (expanded) View.VISIBLE else View.GONE
        joiWaveView.active = expanded && (JoiAssistant.isListening || JoiAssistant.isSpeaking)
        if (!expanded) {
            hideKeyboard(joiCommandInput)
        }
    }

    private fun startJoiListeningWithPermCheck() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 2049)
            return
        }
        setJoiDrawerExpanded(true)
        JoiAssistant.startManualListening(this)
        syncUiWithState()
    }

    private fun submitJoiTypedCommand() {
        val cmd = joiCommandInput.text?.toString()?.trim().orEmpty()
        if (cmd.isBlank()) return
        joiCommandInput.setText("")
        hideKeyboard(joiCommandInput)
        JoiAssistant.handleTextCommand(this, cmd)
    }

    private fun toggleBackgroundVoiceGuard() {
        if (VoiceGuardService.guardEnabled) {
            stopService(Intent(this, VoiceGuardService::class.java))
            VoiceGuardService.guardEnabled = false
            Toast.makeText(this, "Tryb Tło wyłączony", Toast.LENGTH_SHORT).show()
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 2050)
                return
            }
            val intent = Intent(this, VoiceGuardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
            Toast.makeText(this, "Tryb Tło aktywny — powiedz „Joi”", Toast.LENGTH_SHORT).show()
        }
        syncUiWithState()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults.get(0) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        if (requestCode == 2049) startJoiListeningWithPermCheck()
        else if (requestCode == 2050) toggleBackgroundVoiceGuard()
    }

    // --- WYBÓR JAKOŚCI STRUMIENIA (RADIO) LUB PRĘDKOŚCI (PODCAST) ---
    private fun onQualityOrSpeedButtonClicked() {
        if (RadioCommander.isPodcastMode) {
            val speeds = listOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 0.85f)
            val cur = RadioCommander.playbackSpeed
            val idx = speeds.indexOfFirst { kotlin.math.abs(it - cur) < 0.04f }
            val next = speeds.get((idx + 1) % speeds.size)
            RadioCommander.setPlaybackSpeed(next)
            syncUiWithState()
            return
        }

        val variants = RadioCommander.getAvailableQualitiesForCurrentRadio()
        if (variants.size <= 1) {
            val currentLabel = RadioCommander.getActiveStreamQualityLabel()
            Toast.makeText(this, "Aktywny strumień nadawcy: $currentLabel (brak innych wariantów dla tej stacji)", Toast.LENGTH_SHORT).show()
            return
        }

        val activeLabel = RadioCommander.getActiveStreamQualityLabel()
        val labels = variants.map { v ->
            if (v.label == activeLabel) "● ${v.label} (aktywny)" else "○ ${v.label}"
        }.toTypedArray()

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Wybierz jakość strumienia (${RadioCommander.currentStationTitle})")
            .setItems(labels) { _, which ->
                val chosen = RadioCommander.selectStreamQualityIndex(which)
                Toast.makeText(this, "Przełączono na: $chosen", Toast.LENGTH_SHORT).show()
                syncUiWithState()
            }
            .setNegativeButton("Anuluj", null)
            .show()
    }

    private fun showSleepTimerDialog() {
        val options = arrayOf("Wyłącz wyłącznik czasowy", "Za 15 minut", "Za 30 minut", "Za 45 minut", "Za 60 minut", "Za 90 minut")
        val mins = intArrayOf(0, 15, 30, 45, 60, 90)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Wyłącznik czasowy (Sen)")
            .setItems(options) { _, which ->
                sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
                val m = mins.get(which)
                if (m <= 0) {
                    sleepTimerDeadlineMs = 0L
                    Toast.makeText(this, "Wyłącznik czasowy wyłączony", Toast.LENGTH_SHORT).show()
                } else {
                    sleepTimerDeadlineMs = System.currentTimeMillis() + m * 60_000L
                    val r = Runnable {
                        sleepTimerDeadlineMs = 0L
                        RadioCommander.pause(this)
                        syncUiWithState()
                    }
                    sleepTimerRunnable = r
                    mainHandler.postDelayed(r, m * 60_000L)
                    Toast.makeText(this, "Odtwarzanie zatrzyma się za $m min", Toast.LENGTH_SHORT).show()
                }
                syncUiWithState()
            }
            .show()
    }

    // --- POŁĄCZENIE Z MEDIA BROWSER I CZYSTA NAWIGACJA KATEGORII ---
    private fun connectMediaBrowser() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaBrowser.Builder(this, token).buildAsync()
        browserFuture = future
        future.addListener({
            val b = browser ?: return@addListener
            b.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = syncUiWithState()
                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = syncUiWithState()
                override fun onIsPlayingChanged(isPlaying: Boolean) = syncUiWithState()
            })
            loadTabContent(activeTab)
            syncUiWithState()
        }, MoreExecutors.directExecutor())
    }

    private fun switchMainTab(tab: MainTab) {
        activeTab = tab
        insidePodcastChannelEpisodes = false
        updateBottomTabStyles()
        if (tab == MainTab.SEARCH) {
            chipScroll.visibility = View.GONE
            searchBarContainer.visibility = View.VISIBLE
            val q = searchEditText.text?.toString()?.trim().orEmpty()
            executeLibrarySearch(q)
        } else {
            searchBarContainer.visibility = View.GONE
            hideKeyboard(searchEditText)
            chipScroll.visibility = View.VISIBLE
            loadTabContent(tab)
        }
    }

    private fun updateBottomTabStyles() {
        fun style(btn: TextView, selected: Boolean) {
            btn.setTextColor(Color.parseColor(if (selected) "#FF9800" else "#CFD8DC"))
            btn.background = roundBg(
                if (selected) "#131D2B" else "#0B121C",
                if (selected) "#FF8A00" else "#1E2D3E",
                16,
                1
            )
        }
        style(tabRadioBtn, activeTab == MainTab.RADIO)
        style(tabPodcastsBtn, activeTab == MainTab.PODCASTS)
        style(tabSearchBtn, activeTab == MainTab.SEARCH)
    }

    private fun loadTabContent(tab: MainTab) {
        val b = browser ?: return
        chipContainer.removeAllViews()

        if (tab == MainTab.RADIO) {
            // Chipy dla Radia: Ulubione, Ostatnio + 7 kategorii z katalogu polskich stacji online
            val chips = mutableListOf<Pair<String, String>>()
            chips.add("tab_fav_radios" to "★ Ulubione")
            chips.add("tab_recent_radios" to "↺ Ostatnio")
            OnlineCatalogRepository.radioCategories.forEach { cat ->
                chips.add("radio_cat:${cat.id}" to cat.title)
            }
            populateChipsBar(chips, defaultChipId = "tab_fav_radios")
            return
        }

        if (tab == MainTab.PODCASTS) {
            // Chipy dla Podcastów: TYLKO ★ Ulubione, ↺ Ostatnio oraz 8 czystych kategorii tematycznych!
            // (Żadne pojedyncze podcasty nie są doklejane na koniec paska kategorii!)
            val chips = mutableListOf<Pair<String, String>>()
            chips.add("pod_sub_favorites" to "★ Ulubione")
            chips.add("pod_sub_recent" to "↺ Ostatnio")
            OnlineCatalogRepository.podcastCategories.forEach { cat ->
                chips.add("pod_cat:${cat.id}" to cat.title)
            }
            populateChipsBar(chips, defaultChipId = "pod_cat:p_top_pl")
        }
    }

    private fun populateChipsBar(chips: List<Pair<String, String>>, defaultChipId: String) {
        chipContainer.removeAllViews()
        val chosenId = chips.firstOrNull { it.first == selectedChipId }?.first ?: defaultChipId
        selectedChipId = chosenId

        chips.forEach { (id, title) ->
            val pill = TextView(this).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(16), dp(9), dp(16), dp(9))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(4), dp(2), dp(4), dp(2))
                }
                setOnClickListener {
                    selectedChipId = id
                    insidePodcastChannelEpisodes = false
                    if (activeTab == MainTab.PODCASTS) lastPodcastCategoryParentId = id
                    refreshChipHighlightStates(chips)
                    loadChildrenIntoGrid(id)
                }
            }
            pill.tag = id
            chipContainer.addView(pill)
        }

        refreshChipHighlightStates(chips)
        if (activeTab == MainTab.PODCASTS) lastPodcastCategoryParentId = chosenId
        loadChildrenIntoGrid(chosenId)
    }

    private fun refreshChipHighlightStates(chips: List<Pair<String, String>>) {
        for (i in 0 until chipContainer.childCount) {
            val tv = chipContainer.getChildAt(i) as? TextView ?: continue
            val id = tv.tag as? String ?: continue
            val active = (id == selectedChipId)
            tv.setTextColor(Color.parseColor(if (active) "#060A10" else "#E0E6ED"))
            tv.background = roundBg(
                if (active) "#FFAB2E" else "#0E1722",
                if (active) null else "#243548",
                20,
                1
            )
        }
    }

    private fun loadChildrenIntoGrid(parentId: String) {
        val b = browser ?: return
        emptyStateTv.visibility = View.VISIBLE
        emptyStateTv.text = "Pobieranie listy..."
        val fut = b.getChildren(parentId, 0, 100, null)
        fut.addListener({
            val res: LibraryResult<com.google.common.collect.ImmutableList<MediaItem>>? = runCatching { fut.get() }.getOrNull()
            val list = res?.value?.toList().orEmpty()
            currentItems = list
            catalogAdapter.notifyDataSetChanged()
            recyclerView.scrollToPosition(0)
            emptyStateTv.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            if (list.isEmpty()) emptyStateTv.text = "Brak pozycji w tej sekcji."
        }, MoreExecutors.directExecutor())
    }

    private fun executeLibrarySearch(query: String) {
        val b = browser ?: return
        if (query.isBlank()) {
            loadChildrenIntoGrid("tab_fav_radios")
            return
        }
        emptyStateTv.visibility = View.VISIBLE
        emptyStateTv.text = "Szukam „$query”..."
        val searchFut = b.search(query, null)
        searchFut.addListener({
            val resFut = b.getSearchResult(query, 0, 50, null)
            resFut.addListener({
                val list = runCatching { resFut.get()?.value?.toList() }.getOrNull().orEmpty()
                currentItems = list
                catalogAdapter.notifyDataSetChanged()
                emptyStateTv.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                if (list.isEmpty()) emptyStateTv.text = "Brak wyników dla „$query”."
            }, MoreExecutors.directExecutor())
        }, MoreExecutors.directExecutor())
    }

    // Twarde, jednoznaczne rozpoznanie karty odcinka podcastu:
    // Nigdy nie łapie stacji radiowych (np. Radio Republika / Złote Przeboje)!
    private fun isPodcastEpisodeItem(item: MediaItem): Boolean {
        if (activeTab == MainTab.RADIO) return false
        val id = item.mediaId
        return id.startsWith("pod_ep:") || id.startsWith("saved:")
    }

    private fun onCatalogItemClicked(item: MediaItem) {
        val meta = item.mediaMetadata
        if (meta.isBrowsable == true && meta.isPlayable != true) {
            if (activeTab == MainTab.SEARCH) {
                activeTab = MainTab.PODCASTS
                updateBottomTabStyles()
                searchBarContainer.visibility = View.GONE
                chipScroll.visibility = View.VISIBLE
            }
            insidePodcastChannelEpisodes = item.mediaId.startsWith("pod_chan:")
            loadChildrenIntoGrid(item.mediaId)
            return
        }
        playMediaItemFromBrowser(item)
    }

    private fun playMediaItemFromBrowser(item: MediaItem) {
        val b = browser ?: return
        b.setMediaItem(item)
        b.prepare()
        b.play()
        syncUiWithState()
    }

    private fun openFullPlayerOverlay() {
        fullPlayerOverlay.visibility = View.VISIBLE
        syncUiWithState()
    }

    // --- SYNCHRONIZACJA INTERFEJSU, RAMÓWKI EPG I JAKOŚCI STRUMIENIA ---
    private fun syncUiWithState() {
        val joiActive = JoiAssistant.isSessionActive
        topLensBtn.activeState = joiActive
        topLensBtn.refreshAnimation()
        fullLensBtn.activeState = joiActive
        fullLensBtn.refreshAnimation()

        joiWaveView.active = joiPanelExpanded && (JoiAssistant.isListening || JoiAssistant.isSpeaking)
        val transcriptPart = JoiAssistant.lastTranscript.takeIf { it.isNotBlank() }?.let { " • „$it”" }.orEmpty()
        joiStatusTv.text = "${JoiAssistant.statusMessage}$transcriptPart"
        joiMuteVoiceBtn.text = if (RadioCommander.ttsMuted) "🔇 GŁOS" else "🔊 GŁOS"

        val guardOn = VoiceGuardService.guardEnabled
        guardPillBtn.text = if (guardOn) "● TŁO AKTYWNE" else "◦ TŁO"
        guardPillBtn.setTextColor(Color.parseColor(if (guardOn) "#00E5FF" else "#B0BEC5"))
        guardPillBtn.background = roundBg(
            if (guardOn) "#0D2430" else "#0D1520",
            if (guardOn) "#00DCEB" else "#223244",
            18
        )

        val isPod = RadioCommander.isPodcastMode
        val playing = RadioCommander.isPlaying
        val isFav = RadioCommander.isCurrentItemFavorite(this)

        miniStarBtn.text = if (isFav) "★" else "☆"
        fullStarBtn.text = if (isFav) "★" else "☆"
        miniPlayBtn.text = if (playing) "⏸" else "▶"
        fullPlayPauseBtn.text = if (playing) "⏸" else "▶"

        val sleepRemainingMin = if (sleepTimerDeadlineMs > System.currentTimeMillis()) {
            ((sleepTimerDeadlineMs - System.currentTimeMillis()) / 60_000L + 1L).toInt()
        } else 0
        fullSleepBtn.text = if (sleepRemainingMin > 0) "⏱ ${sleepRemainingMin}m" else "⏱ Sen"

        if (isPod) {
            val pod = RadioCommander.currentPodcastPreset
            val ep = RadioCommander.currentEpisode
            val epTitle = ep?.title ?: RadioCommander.channelTitle
            val podName = pod?.name ?: "Polski Podcast"
            val artUrl = ep?.artworkUrl?.ifBlank { pod?.artworkUrl.orEmpty() }.orEmpty()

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
                .replace(".00x", ".0x")
                .replace("25x", "25×")
                .replace("50x", "5×")
                .replace("75x", "75×")
                .replace(".0x", ".0×")
            fullQualityOrSpeedBtn.text = spd

            fullDescHeaderTv.text = "OPIS ODCINKA"
            fullDescBodyTv.text = ep?.description?.takeIf { it.isNotBlank() }
                ?: "Brak dodatkowego opisu tekstowego w kanale RSS dla tego odcinka."

            bindArtworkToImageView(miniArtIv, artUrl, null, podName)
            bindArtworkToImageView(fullArtIv, artUrl, null, podName)
        } else {
            val stTitle = RadioCommander.currentStationTitle
            val stSub = RadioCommander.currentStationSubtitle
            val artUrl = RadioCommander.currentArtworkUrl

            miniTitleTv.text = stTitle
            miniSubTv.text = RadioCommander.statusDetail.ifBlank { stSub }

            fullHeaderTypeTv.text = "STACJA RADIOWA NA ŻYWO"
            fullHeaderStationTv.text = stTitle
            fullTitleTv.text = stTitle
            fullSubtitleTv.text = stSub

            fullSeekBar.isEnabled = false
            fullSeekBar.progress = 1000
            fullModeBadgeTv.text = "● NA ŻYWO"
            fullPrevBtn.text = "⏮"
            fullNextBtn.text = "⏭"

            // Przycisk wyboru jakości strumienia (np. 320k MP3 / 128k MP3 / 64k AAC)
            val qCount = RadioCommander.getAvailableQualitiesForCurrentRadio().size
            val qLabel = RadioCommander.getActiveStreamQualityLabel()
            fullQualityOrSpeedBtn.text = if (qCount > 1) "$qLabel ▾" else qLabel

            // W oknie radia ZAWSZE wyświetlamy czystą ramówkę EPG i RDS stacji (nigdy opis z podcastu!)
            fullDescHeaderTv.text = "RAMÓWKA STACJI (EPG) // NA ANTENIE"
            fullDescBodyTv.text = RadioCommander.getCurrentRadioEpgCard()

            val presetMatch = Catalog.radios.firstOrNull { it.name.equals(stTitle, ignoreCase = true) }
            val fallbackBytes = if (presetMatch != null) CarArtGenerator.getRadioLogoBytes(presetMatch)
            else CarArtGenerator.getOnlineStationFallbackBytes(stTitle)
            bindArtworkToImageView(miniArtIv, artUrl, fallbackBytes, stTitle)
            bindArtworkToImageView(fullArtIv, artUrl, fallbackBytes, stTitle)
        }

        updateTimelineOnly()
    }

    private fun updateTimelineOnly() {
        val isPod = RadioCommander.isPodcastMode
        if (isPod) {
            val pos = RadioCommander.getPositionMs()
            val dur = RadioCommander.getDurationMs()
            if (!userDraggingSeek) {
                fullPosTv.text = formatClockMs(pos)
                fullDurTv.text = if (dur > 0L) formatClockMs(dur) else "--:--"
                fullSeekBar.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
            }
            val parentW = (miniProgressFill.parent as? View)?.width ?: 0
            if (parentW > 0) {
                val frac = if (dur > 0L) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
                val lp = miniProgressFill.layoutParams
                lp.width = (parentW * frac).toInt()
                miniProgressFill.layoutParams = lp
            }
        } else {
            val posSec = (RadioCommander.getPositionMs() / 1000L).coerceAtLeast(0L)
            fullPosTv.text = String.format(Locale.US, "%d:%02d", posSec / 60L, posSec % 60L)
            fullDurTv.text = "LIVE"
            val parentW = (miniProgressFill.parent as? View)?.width ?: 0
            if (parentW > 0) {
                val lp = miniProgressFill.layoutParams
                lp.width = if (RadioCommander.isPlaying) parentW else 0
                miniProgressFill.layoutParams = lp
            }
        }
    }

    private fun bindArtworkToImageView(iv: ImageView, artUrl: String, fallbackBytes: ByteArray?, seedTitle: String) {
        val tagKey = artUrl.ifBlank { "FALLBACK_$seedTitle" }
        iv.tag = tagKey

        bmpMemCache.get(tagKey)?.let { cached ->
            iv.setImageBitmap(cached)
            return
        }

        if (artUrl.startsWith("http")) {
            val diskCached = OnlineArtworkCache.getCachedBytes(this, artUrl)
            if (diskCached != null) {
                BitmapFactory.decodeByteArray(diskCached, 0, diskCached.size)?.let { bmp ->
                    bmpMemCache.put(tagKey, bmp)
                    iv.setImageBitmap(bmp)
                    return
                }
            }
        }

        val immediateBytes = fallbackBytes ?: CarArtGenerator.getOnlineStationFallbackBytes(seedTitle)
        BitmapFactory.decodeByteArray(immediateBytes, 0, immediateBytes.size)?.let { bmp ->
            iv.setImageBitmap(bmp)
        }

        if (artUrl.startsWith("http")) {
            uiScope.launch {
                val fetched = withContext(Dispatchers.IO) { OnlineArtworkCache.fetchAndCacheBytes(this@MainActivity, artUrl, 256) }
                if (fetched != null) {
                    val bmp = BitmapFactory.decodeByteArray(fetched, 0, fetched.size)
                    if (bmp != null) {
                        bmpMemCache.put(tagKey, bmp)
                        if (iv.tag == tagKey) iv.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    private fun formatClockMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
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

    // --- ADAPTER SIATKI I KART ODCINKÓW ---
    private inner class K2049CatalogAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val TYPE_GRID = 1
        private val TYPE_EPISODE = 2
        private val TYPE_SEARCH_ROW = 3

        override fun getItemCount(): Int = currentItems.size

        override fun getItemViewType(position: Int): Int {
            val item = currentItems.get(position)
            if (activeTab == MainTab.SEARCH) return TYPE_SEARCH_ROW
            return if (isPodcastEpisodeItem(item)) TYPE_EPISODE else TYPE_GRID
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return when (viewType) {
                TYPE_EPISODE -> EpisodeCardHolder(buildEpisodeCardView())
                TYPE_SEARCH_ROW -> SearchRowHolder(buildSearchRowView())
                else -> GridCardHolder(buildGridCardView())
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = currentItems.get(position)
            when (holder) {
                is GridCardHolder -> holder.bind(item)
                is EpisodeCardHolder -> holder.bind(item)
                is SearchRowHolder -> holder.bind(item)
            }
        }

        private fun buildGridCardView(): LinearLayout {
            val card = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundBg("#0D1520", "#1C2A3B", 18, 1)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(82)).apply {
                    setMargins(dp(5), dp(5), dp(5), dp(5))
                }
            }
            val iv = ImageView(this@MainActivity).apply {
                id = 1001
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundBg("#152232", null, 12)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { rightMargin = dp(10) }
            }
            card.addView(iv)

            val col = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this@MainActivity).apply {
                id = 1002
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val sub = TextView(this@MainActivity).apply {
                id = 1003
                setTextColor(Color.parseColor("#00BCD4"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                }
            }
            col.addView(title)
            col.addView(sub)
            card.addView(col)
            return card
        }

        private fun buildEpisodeCardView(): LinearLayout {
            val card = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                background = roundBg("#0D1520", "#1E2E42", 20, 1)
                setPadding(dp(14), dp(14), dp(14), dp(12))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(5), dp(6), dp(5), dp(6))
                }
            }

            val topRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val iv = ImageView(this@MainActivity).apply {
                id = 2001
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundBg("#162334", null, 12)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { rightMargin = dp(12) }
            }
            topRow.addView(iv)

            val titleCol = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val showTv = TextView(this@MainActivity).apply {
                id = 2002
                setTextColor(Color.parseColor("#00BCD4"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val epTitleTv = TextView(this@MainActivity).apply {
                id = 2003
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            titleCol.addView(showTv)
            titleCol.addView(epTitleTv)
            topRow.addView(titleCol)
            card.addView(topRow)

            val descTv = TextView(this@MainActivity).apply {
                id = 2004
                setTextColor(Color.parseColor("#9EB0C2"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.2f)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                    bottomMargin = dp(8)
                }
            }
            card.addView(descTv)

            val botRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val metaTv = TextView(this@MainActivity).apply {
                id = 2005
                setTextColor(Color.parseColor("#CFD8DC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val playCircle = TextView(this@MainActivity).apply {
                id = 2006
                text = "▶"
                setTextColor(Color.parseColor("#060A10"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = roundBg("#FFFFFF", null, 21)
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            }
            botRow.addView(metaTv)
            botRow.addView(playCircle)
            card.addView(botRow)
            return card
        }

        private fun buildSearchRowView(): LinearLayout {
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundBg("#0D1520", "#1D2C3F", 16, 1)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(5), dp(4), dp(5), dp(4))
                }
            }
            val iv = ImageView(this@MainActivity).apply {
                id = 3001
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundBg("#162334", null, 12)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply { rightMargin = dp(12) }
            }
            row.addView(iv)

            val col = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this@MainActivity).apply {
                id = 3002
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val sub = TextView(this@MainActivity).apply {
                id = 3003
                setTextColor(Color.parseColor("#00BCD4"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(title)
            col.addView(sub)
            row.addView(col)

            val playBadge = TextView(this@MainActivity).apply {
                text = "▶"
                setTextColor(Color.parseColor("#060A10"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = roundBg("#FF9800", null, 18)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { leftMargin = dp(8) }
            }
            row.addView(playBadge)
            return row
        }

        inner class GridCardHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val iv = view.findViewById<ImageView>(1001)
            private val title = view.findViewById<TextView>(1002)
            private val sub = view.findViewById<TextView>(1003)

            fun bind(item: MediaItem) {
                val m = item.mediaMetadata
                val t = m.title?.toString().orEmpty()
                title.text = t
                sub.text = m.subtitle?.toString().orEmpty()
                val artUrl = m.artworkUri?.toString().orEmpty()
                bindArtworkToImageView(iv, artUrl, m.artworkData, t)
                itemView.setOnClickListener { onCatalogItemClicked(item) }
            }
        }

        inner class EpisodeCardHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val iv = view.findViewById<ImageView>(2001)
            private val showTv = view.findViewById<TextView>(2002)
            private val titleTv = view.findViewById<TextView>(2003)
            private val descTv = view.findViewById<TextView>(2004)
            private val metaTv = view.findViewById<TextView>(2005)
            private val playBtn = view.findViewById<TextView>(2006)

            fun bind(item: MediaItem) {
                val m = item.mediaMetadata
                val t = m.title?.toString().orEmpty()
                showTv.text = m.artist?.toString().orEmpty()
                titleTv.text = t
                val shortDesc = m.extras?.getString("short_description")
                    ?.takeIf { it.isNotBlank() }
                    ?: m.description?.toString().orEmpty()
                descTv.visibility = if (shortDesc.isBlank()) View.GONE else View.VISIBLE
                descTv.text = shortDesc
                metaTv.text = m.subtitle?.toString().orEmpty()
                val artUrl = m.artworkUri?.toString().orEmpty()
                bindArtworkToImageView(iv, artUrl, m.artworkData, t)
                itemView.setOnClickListener { onCatalogItemClicked(item) }
                playBtn.setOnClickListener { onCatalogItemClicked(item) }
            }
        }

        inner class SearchRowHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val iv = view.findViewById<ImageView>(3001)
            private val title = view.findViewById<TextView>(3002)
            private val sub = view.findViewById<TextView>(3003)

            fun bind(item: MediaItem) {
                val m = item.mediaMetadata
                val t = m.title?.toString().orEmpty()
                title.text = t
                sub.text = m.subtitle?.toString().orEmpty()
                val artUrl = m.artworkUri?.toString().orEmpty()
                bindArtworkToImageView(iv, artUrl, m.artworkData, t)
                itemView.setOnClickListener { onCatalogItemClicked(item) }
            }
        }
    }
}
