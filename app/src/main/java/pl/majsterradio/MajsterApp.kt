package pl.majsterradio

import android.Manifest
import android.content.BroadcastReceiver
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
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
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
import android.view.MotionEvent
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import okhttp3.Request
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.sin

object K2049Palette {
    val BG_DEEP = Color.parseColor("#060A10")
    val BG_PANEL = Color.parseColor("#0D1520")
    val BG_CARD = Color.parseColor("#111C2B")
    val BG_CARD_ACTIVE = Color.parseColor("#17283E")
    val CYAN = Color.parseColor("#00E5FF")
    val CYAN_DIM = Color.parseColor("#3300E5FF")
    val AMBER = Color.parseColor("#FFB300")
    val AMBER_GLOW = Color.parseColor("#44FFB300")
    val MAGENTA = Color.parseColor("#FF2E93")
    val TEXT_PRIMARY = Color.parseColor("#EAF6FF")
    val TEXT_SECONDARY = Color.parseColor("#8CA6C2")
    val TEXT_MUTED = Color.parseColor("#546E8A")
    val STROKE_SUBTLE = Color.parseColor("#1F334D")
    val GREEN_OK = Color.parseColor("#00E676")
}

object K2049ImageLoader {
    private val cache = object : LruCache<String, Bitmap>(48) {}
    private val pool = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())

    fun load(view: ImageView, url: String, fallbackLabel: String, accentColor: Int) {
        view.tag = url
        if (url.isBlank() || !url.startsWith("http")) {
            view.setImageBitmap(buildFallbackBitmap(fallbackLabel, accentColor))
            return
        }
        val cached = cache.get(url)
        if (cached != null) {
            view.setImageBitmap(cached)
            return
        }
        view.setImageBitmap(buildFallbackBitmap(fallbackLabel, accentColor))
        pool.execute {
            try {
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.5").build()
                RadioCommander.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val bytes = resp.body?.bytes() ?: return@use
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@use
                    cache.put(url, bmp)
                    main.post {
                        if (view.tag == url) view.setImageBitmap(bmp)
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun buildFallbackBitmap(label: String, accentColor: Int): Bitmap {
        val size = 160
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                K2049Palette.BG_PANEL, K2049Palette.BG_CARD_ACTIVE, Shader.TileMode.CLAMP
            )
        }
        c.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 22f, 22f, bg)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
        }
        c.drawRoundRect(RectF(4f, 4f, size - 4f, size - 4f), 20f, 20f, stroke)
        val initials = label.split(" ")
            .filter { it.isNotBlank() }
            .take(2)
            .joinToString("") { it.take(1).uppercase(Locale.ROOT) }
            .ifBlank { "K9" }
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = K2049Palette.TEXT_PRIMARY
            textSize = 50f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        c.drawText(initials, size / 2f, size / 2f + 18f, tp)
        return bmp
    }
}

object K2049NoirSynth {
    private val active = AtomicBoolean(false)
    private var worker: Thread? = null

    fun isActive(): Boolean = active.get()

    fun toggle(): Boolean {
        return if (active.get()) {
            stop()
            false
        } else {
            start()
            true
        }
    }

    fun start() {
        if (!active.compareAndSet(false, true)) return
        worker = Thread({
            val sr = 22050
            val bufSize = AudioTrack.getMinBufferSize(
                sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)
            var track: AudioTrack? = null
            try {
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                val rng = Random()
                val pcm = ShortArray(2048)
                var lp = 0.0
                var phaseA = 0.0
                var phaseB = 0.0
                while (active.get()) {
                    for (i in 0 until pcm.size) {
                        val white = rng.nextDouble() * 2.0 - 1.0
                        lp = lp * 0.93 + white * 0.07
                        phaseA += 2.0 * Math.PI * 110.0 / sr.toDouble()
                        phaseB += 2.0 * Math.PI * 164.81 / sr.toDouble()
                        val pad = (sin(phaseA) * 0.025 + sin(phaseB) * 0.018)
                        val sample = ((lp * 0.22 + pad) * 14000.0).toInt().coerceIn(-32000, 32000).toShort()
                        pcm.set(i, sample)
                    }
                    track.write(pcm, 0, pcm.size)
                }
            } catch (_: Throwable) {
            } finally {
                try { track?.stop() } catch (_: Throwable) {}
                try { track?.release() } catch (_: Throwable) {}
            }
        }, "K2049NoirRain").apply { start() }
    }

    fun stop() {
        active.set(false)
        worker?.interrupt()
        worker = null
    }
}

class K2049CrtOverlayView(ctx: Context) : View(ctx) {
    private val linePaint = Paint().apply {
        color = Color.argb(18, 0, 229, 255)
        strokeWidth = 1f
    }
    private val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            vignettePaint.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(Color.argb(42, 0, 0, 0), Color.TRANSPARENT, Color.argb(65, 0, 0, 0)),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        val step = (resources.displayMetrics.density * 3.5f).coerceAtLeast(3f)
        var y = 0f
        val w = width.toFloat()
        val h = height.toFloat()
        while (y < h) {
            canvas.drawLine(0f, y, w, y, linePaint)
            y += step
        }
        canvas.drawRect(0f, 0f, w, h, vignettePaint)
    }

    override fun dispatchTouchEvent(event: MotionEvent?): Boolean = false
}

class K2049JoiLensButton(ctx: Context) : View(ctx) {
    var active: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.resources.displayMetrics.density * 1.8f
    }
    private val irisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = ctx.resources.displayMetrics.scaledDensity * 11.5f
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        rect.set(d, d, width - d, height - d)
        val col = if (active) K2049Palette.MAGENTA else K2049Palette.CYAN
        bgPaint.color = if (active) Color.argb(58, 255, 46, 147) else Color.argb(32, 0, 229, 255)
        ringPaint.color = col
        irisPaint.color = col
        textPaint.color = K2049Palette.TEXT_PRIMARY

        val r = height / 2f
        canvas.drawRoundRect(rect, r, r, bgPaint)
        canvas.drawRoundRect(rect, r, r, ringPaint)

        val cx = d * 17f
        val cy = height / 2f
        canvas.drawCircle(cx, cy, d * 6.5f, ringPaint)
        canvas.drawCircle(cx, cy, if (active) d * 3.4f else d * 2.2f, irisPaint)

        val label = if (active) "JOI WYŁ" else "JOI"
        val ty = cy - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, d * 28f, ty, textPaint)
    }
}

class K2049StarView(ctx: Context) : View(ctx) {
    var isFavorite: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.resources.displayMetrics.density * 2.1f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = K2049Palette.AMBER
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = K2049Palette.AMBER_GLOW
    }
    private val starPath = Path()

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val outerR = (minOf(width, height) * 0.39f).coerceAtLeast(10f)
        val innerR = outerR * 0.44f

        starPath.reset()
        for (i in 0 until 10) {
            val angleRad = Math.toRadians((i * 36 - 90).toDouble())
            val radius = if (i % 2 == 0) outerR else innerR
            val x = (cx + radius * cos(angleRad)).toFloat()
            val y = (cy + radius * sin(angleRad)).toFloat()
            if (i == 0) starPath.moveTo(x, y) else starPath.lineTo(x, y)
        }
        starPath.close()

        if (isFavorite) {
            canvas.drawCircle(cx, cy, outerR * 1.18f, glowPaint)
            canvas.drawPath(starPath, fillPaint)
            strokePaint.color = K2049Palette.AMBER
            canvas.drawPath(starPath, strokePaint)
        } else {
            strokePaint.color = K2049Palette.TEXT_SECONDARY
            canvas.drawPath(starPath, strokePaint)
        }
    }
}

class K2049OscilloscopeBar(ctx: Context) : View(ctx) {
    var active: Boolean = false
        set(value) {
            field = value
            if (value) postInvalidateOnAnimation() else invalidate()
        }
    var statusLabel: String = "JOI NASŁUCHUJE..."
        set(value) {
            field = value
            invalidate()
        }

    private var phase = 0f
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = K2049Palette.CYAN
        style = Paint.Style.STROKE
        strokeWidth = ctx.resources.displayMetrics.density * 1.8f
    }
    private val wavePaint2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = K2049Palette.MAGENTA
        style = Paint.Style.STROKE
        strokeWidth = ctx.resources.displayMetrics.density * 1.2f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = K2049Palette.TEXT_PRIMARY
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = ctx.resources.displayMetrics.scaledDensity * 11f
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = K2049Palette.CYAN_DIM
        style = Paint.Style.STROKE
        strokeWidth = ctx.resources.displayMetrics.density * 1f
    }
    private val path1 = Path()
    private val path2 = Path()
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        rect.set(d, d, width - d, height - d)
        canvas.drawRoundRect(rect, d * 8f, d * 8f, borderPaint)

        val waveStart = d * 12f
        val waveEnd = (width * 0.44f).coerceAtLeast(waveStart + d * 40f)
        val cy = height / 2f
        val amp = height * 0.28f

        path1.reset()
        path2.reset()
        var x = waveStart
        var first = true
        while (x <= waveEnd) {
            val norm = (x - waveStart) / (waveEnd - waveStart)
            val env = sin(norm * Math.PI).toFloat()
            val y1 = cy + sin((norm * 14f + phase).toDouble()).toFloat() * amp * env
            val y2 = cy + cos((norm * 10f - phase * 1.3f).toDouble()).toFloat() * (amp * 0.65f) * env
            if (first) {
                path1.moveTo(x, y1)
                path2.moveTo(x, y2)
                first = false
            } else {
                path1.lineTo(x, y1)
                path2.lineTo(x, y2)
            }
            x += d * 3f
        }
        canvas.drawPath(path2, wavePaint2)
        canvas.drawPath(path1, wavePaint)

        val tx = waveEnd + d * 12f
        val ty = cy - (labelPaint.descent() + labelPaint.ascent()) / 2f
        val maxChars = ((width - tx - d * 10f) / (d * 6.8f)).toInt().coerceAtLeast(10)
        val clipped = if (statusLabel.length > maxChars) statusLabel.take(maxChars - 1) + "…" else statusLabel
        canvas.drawText(clipped, tx, ty, labelPaint)

        if (active) {
            phase += 0.24f
            postInvalidateDelayed(36L)
        }
    }
}

class MainActivity : AppCompatActivity() {

    private val uiHandler = Handler(Looper.getMainLooper())

    private var mainSection: Int = 0 // 0 = RADIO, 1 = PODCASTY
    private var radioSubTab: Int = 0 // 0 = KATALOG, 1 = ULUBIONE, 2 = OSTATNIO
    private var podcastSubTab: String = "top_pl" // "fav", "recent", or category id
    private var radioSearchQuery: String = ""
    private var podcastSearchQuery: String = ""

    private var openedPodcast: PodcastPreset? = null
    private var openedEpisodes: List<EpisodeItem> = emptyList()
    private var currentSpeed: Float = 1.0f
    private var sleepDeadlineMs: Long = 0L
    private var userSeeking: Boolean = false

    private lateinit var rootStack: FrameLayout
    private lateinit var joiBtn: K2049JoiLensButton
    private lateinit var bgGuardBtn: TextView
    private lateinit var noirBtn: TextView
    private lateinit var oscContainer: FrameLayout
    private lateinit var oscView: K2049OscilloscopeBar
    private lateinit var statusTicker: TextView

    private lateinit var tabRadioBtn: TextView
    private lateinit var tabPodcastBtn: TextView
    private lateinit var searchInput: EditText
    private lateinit var searchClearBtn: TextView
    private lateinit var subTabsRow: LinearLayout
    private lateinit var listContainer: LinearLayout
    private lateinit var listScroll: ScrollView

    private lateinit var miniPlayerBox: LinearLayout
    private lateinit var miniArt: ImageView
    private lateinit var miniTitle: TextView
    private lateinit var miniSubtitle: TextView
    private lateinit var miniStar: K2049StarView
    private lateinit var miniPlayBtn: TextView
    private lateinit var miniProgress: View

    private lateinit var fullPlayerOverlay: LinearLayout
    private lateinit var fullArt: ImageView
    private lateinit var fullTitle: TextView
    private lateinit var fullSubtitle: TextView
    private lateinit var fullStar: K2049StarView
    private lateinit var fullSeekBar: SeekBar
    private lateinit var fullTimeLeft: TextView
    private lateinit var fullTimeRight: TextView
    private lateinit var fullPlayPauseBtn: TextView
    private lateinit var fullSpeedRow: LinearLayout
    private lateinit var fullSleepRow: LinearLayout
    private lateinit var fullDescription: TextView

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "pl.majsterradio.STATUS" -> {
                    val msg = intent.getStringExtra("msg").orEmpty()
                    if (msg.isNotBlank()) {
                        statusTicker.text = msg
                        oscView.statusLabel = msg
                    }
                    syncTopControls()
                    syncPlayersUi()
                }
                "pl.majsterradio.UI_STATE" -> {
                    statusTicker.text = RadioCommander.statusMessage
                    oscView.statusLabel = RadioCommander.statusMessage
                    syncTopControls()
                    syncPlayersUi()
                }
            }
        }
    }

    private val uiTickRunnable = object : Runnable {
        override fun run() {
            syncTopControls()
            syncPlayersUi()
            checkSleepTimer()
            uiHandler.postDelayed(this, 750L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RadioCommander.init(this)
        JoiAssistant.init(this)

        buildScreenHierarchy()
        registerBroadcasts()
        refreshSubTabs()
        reloadCurrentList()
        syncTopControls()
        syncPlayersUi()
    }

    override fun onResume() {
        super.onResume()
        uiHandler.removeCallbacks(uiTickRunnable)
        uiHandler.post(uiTickRunnable)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(uiTickRunnable)
    }

    override fun onDestroy() {
        try { unregisterReceiver(stateReceiver) } catch (_: Throwable) {}
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (fullPlayerOverlay.visibility == View.VISIBLE) {
            fullPlayerOverlay.visibility = View.GONE
            return
        }
        if (mainSection == 1 && openedPodcast != null) {
            openedPodcast = null
            openedEpisodes = emptyList()
            reloadCurrentList()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun registerBroadcasts() {
        val filter = IntentFilter().apply {
            addAction("pl.majsterradio.STATUS")
            addAction("pl.majsterradio.UI_STATE")
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stateReceiver, filter)
        }
    }

    private fun buildScreenHierarchy() {
        rootStack = FrameLayout(this).apply {
            setBackgroundColor(K2049Palette.BG_DEEP)
        }

        val mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. TOP HEADER BAR
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(K2049Palette.BG_PANEL)
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }

        val brandBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val brandTitle = TextView(this).apply {
            text = "MAJSTER // K-2049"
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        statusTicker = TextView(this).apply {
            text = RadioCommander.statusMessage
            setTextColor(K2049Palette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        brandBox.addView(brandTitle)
        brandBox.addView(statusTicker)
        header.addView(brandBox)

        noirBtn = makeChipButton("NOIR", false).apply {
            setOnClickListener {
                val on = K2049NoirSynth.toggle()
                styleChipButton(this, "NOIR", on, K2049Palette.AMBER)
                showQuickNotice(if (on) "Deszcz Noir włączony" else "Deszcz Noir wyłączony")
            }
        }
        header.addView(noirBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
            marginEnd = dp(6)
        })

        bgGuardBtn = makeChipButton("○ TŁO", VoiceGuardService.guardEnabled).apply {
            setOnClickListener { toggleBackgroundGuard() }
        }
        header.addView(bgGuardBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
            marginEnd = dp(6)
        })

        joiBtn = K2049JoiLensButton(this).apply {
            setOnClickListener { toggleJoiManual() }
        }
        header.addView(joiBtn, LinearLayout.LayoutParams(dp(86), dp(34)))
        mainColumn.addView(header)

        // 2. COLLAPSIBLE COMPACT OSCILLOSCOPE (NO X BUTTON — TOGGLED BY JOI LENS BUTTON)
        oscContainer = FrameLayout(this).apply {
            setBackgroundColor(K2049Palette.BG_PANEL)
            setPadding(dp(12), dp(2), dp(12), dp(6))
            visibility = View.GONE
        }
        oscView = K2049OscilloscopeBar(this)
        oscContainer.addView(oscView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)))
        mainColumn.addView(oscContainer)

        // 3. PRIMARY SECTION SWITCHER (RADIO | PODCASTY)
        val mainTabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(K2049Palette.BG_PANEL)
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        tabRadioBtn = TextView(this).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setOnClickListener { switchMainSection(0) }
        }
        tabPodcastBtn = TextView(this).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setOnClickListener { switchMainSection(1) }
        }
        mainTabsRow.addView(tabRadioBtn, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        mainTabsRow.addView(tabPodcastBtn, LinearLayout.LayoutParams(0, dp(38), 1f))
        mainColumn.addView(mainTabsRow)

        // 4. CONTEXTUAL SEARCH BAR (SEARCHES ONLY RADIOS IN RADIO TAB, ONLY PODCASTS IN PODCAST TAB)
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = roundedBox(K2049Palette.BG_CARD, K2049Palette.STROKE_SUBTLE, dp(10))
        }
        val searchIcon = TextView(this).apply {
            text = "⌕"
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(0, 0, dp(8), 0)
        }
        searchInput = EditText(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(K2049Palette.TEXT_PRIMARY)
            setHintTextColor(K2049Palette.TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    hideKeyboard()
                    triggerContextualSearch()
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val txt = s?.toString().orEmpty()
                    searchClearBtn.visibility = if (txt.isNotEmpty()) View.VISIBLE else View.GONE
                    if (mainSection == 0) radioSearchQuery = txt else podcastSearchQuery = txt
                    uiHandler.removeCallbacks(delayedSearchRunnable)
                    uiHandler.postDelayed(delayedSearchRunnable, 380L)
                }
            })
        }
        searchClearBtn = TextView(this).apply {
            text = "WYCZYŚĆ"
            setTextColor(K2049Palette.AMBER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(4), dp(4))
            visibility = View.GONE
            setOnClickListener {
                searchInput.setText("")
                hideKeyboard()
                reloadCurrentList()
            }
        }
        searchBox.addView(searchIcon)
        searchBox.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchBox.addView(searchClearBtn)

        val searchWrap = FrameLayout(this).apply {
            setPadding(dp(12), dp(6), dp(12), dp(4))
            addView(searchBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        mainColumn.addView(searchWrap)

        // 5. HORIZONTAL SUB-TABS / CATEGORIES
        val subScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(12), dp(4), dp(12), dp(6))
        }
        subTabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        subScroll.addView(subTabsRow)
        mainColumn.addView(subScroll)

        // 6. MAIN SCROLLABLE LIST
        listScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(18))
        }
        listScroll.addView(listContainer)
        mainColumn.addView(listScroll)

        // 7. BOTTOM MINI-PLAYER WITH LIVE TIMELINE & FAVORITE STAR
        miniPlayerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(K2049Palette.BG_PANEL)
            setOnClickListener { openFullPlayer() }
        }
        val miniTimelineTrack = FrameLayout(this).apply {
            setBackgroundColor(K2049Palette.STROKE_SUBTLE)
        }
        miniProgress = View(this).apply {
            setBackgroundColor(K2049Palette.CYAN)
        }
        miniTimelineTrack.addView(miniProgress, FrameLayout.LayoutParams(0, dp(3)))
        miniPlayerBox.addView(miniTimelineTrack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        val miniRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(10), dp(10))
        }
        miniArt = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        miniRow.addView(miniArt, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(10) })

        val miniTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        miniTitle = TextView(this).apply {
            setTextColor(K2049Palette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        miniSubtitle = TextView(this).apply {
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        miniTextCol.addView(miniTitle)
        miniTextCol.addView(miniSubtitle)
        miniRow.addView(miniTextCol)

        miniStar = K2049StarView(this).apply {
            setOnClickListener { toggleCurrentPlayingFavorite() }
        }
        miniRow.addView(miniStar, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(4) })

        miniPlayBtn = TextView(this).apply {
            text = "▶"
            gravity = Gravity.CENTER
            setTextColor(K2049Palette.BG_DEEP)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBox(K2049Palette.CYAN, K2049Palette.CYAN, dp(21))
            setOnClickListener { RadioCommander.togglePlayPause(this@MainActivity) }
        }
        miniRow.addView(miniPlayBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        miniPlayerBox.addView(miniRow)
        mainColumn.addView(miniPlayerBox)

        rootStack.addView(mainColumn)

        // 8. EXPANDABLE FULL-SCREEN PLAYER OVERLAY
        buildFullPlayerOverlay()
        rootStack.addView(fullPlayerOverlay)

        // 9. SUBTLE CRT SCANLINE OVERLAY
        rootStack.addView(
            K2049CrtOverlayView(this),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        setContentView(rootStack)
        styleMainSectionButtons()
        updateSearchHint()
    }

    private fun buildFullPlayerOverlay() {
        fullPlayerOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(K2049Palette.BG_DEEP)
            setPadding(dp(18), dp(14), dp(18), dp(18))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val collapseBtn = makeChipButton("▼ ZWIŃ", false).apply {
            setOnClickListener { fullPlayerOverlay.visibility = View.GONE }
        }
        val modeLabel = TextView(this).apply {
            text = "ODTWARZACZ K-2049"
            gravity = Gravity.CENTER
            setTextColor(K2049Palette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fullStar = K2049StarView(this).apply {
            setOnClickListener { toggleCurrentPlayingFavorite() }
        }
        topBar.addView(collapseBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
        topBar.addView(modeLabel)
        topBar.addView(fullStar, LinearLayout.LayoutParams(dp(44), dp(44)))
        fullPlayerOverlay.addView(topBar)

        val contentScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(14), 0, dp(14))
        }

        fullArt = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        body.addView(fullArt, LinearLayout.LayoutParams(dp(190), dp(190)).apply { bottomMargin = dp(14) })

        fullTitle = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(K2049Palette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 3
        }
        body.addView(fullTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        fullSubtitle = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(12))
        }
        body.addView(fullSubtitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        fullSeekBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && RadioCommander.isPodcastMode) {
                        val dur = readSafeDurationMs()
                        if (dur > 0L) {
                            val target = (dur * progress.toLong()) / 1000L
                            fullTimeLeft.text = formatMs(target)
                        }
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) { userSeeking = true }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    userSeeking = false
                    if (RadioCommander.isPodcastMode && seekBar != null) {
                        val dur = readSafeDurationMs()
                        if (dur > 0L) {
                            val target = (dur * seekBar.progress.toLong()) / 1000L
                            RadioCommander.seekToMs(this@MainActivity, target)
                        }
                    }
                }
            })
        }
        body.addView(fullSeekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), 0, dp(4), dp(12))
        }
        fullTimeLeft = TextView(this).apply {
            text = "00:00"
            setTextColor(K2049Palette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fullTimeRight = TextView(this).apply {
            text = "NA ŻYWO"
            gravity = Gravity.END
            setTextColor(K2049Palette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        timeRow.addView(fullTimeLeft)
        timeRow.addView(fullTimeRight)
        body.addView(timeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Transport Controls
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(14))
        }
        val prevBtn = makeChipButton("⏮ / -15s", false).apply {
            setOnClickListener { RadioCommander.prevStation(this@MainActivity) }
        }
        fullPlayPauseBtn = TextView(this).apply {
            text = "▶"
            gravity = Gravity.CENTER
            setTextColor(K2049Palette.BG_DEEP)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBox(K2049Palette.CYAN, K2049Palette.CYAN, dp(28))
            setOnClickListener { RadioCommander.togglePlayPause(this@MainActivity) }
        }
        val nextBtn = makeChipButton("+30s / ⏭", false).apply {
            setOnClickListener { RadioCommander.nextStation(this@MainActivity) }
        }
        controlsRow.addView(prevBtn, LinearLayout.LayoutParams(dp(92), dp(40)).apply { marginEnd = dp(14) })
        controlsRow.addView(fullPlayPauseBtn, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(14) })
        controlsRow.addView(nextBtn, LinearLayout.LayoutParams(dp(92), dp(40)))
        body.addView(controlsRow)

        // Speed selector
        fullSpeedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(8))
        }
        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        for (sp in speeds) {
            val chip = makeChipButton("${sp}x", sp == currentSpeed).apply {
                setOnClickListener {
                    currentSpeed = sp
                    RadioCommander.setPlaybackSpeed(sp)
                    refreshSpeedChips()
                }
            }
            fullSpeedRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                marginEnd = dp(6)
            })
        }
        body.addView(fullSpeedRow)

        // Sleep timer row
        fullSleepRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(12))
        }
        val sleepOptions = listOf(0 to "SEN: WYŁ", 15 to "15m", 30 to "30m", 60 to "60m")
        for (pair in sleepOptions) {
            val mins = pair.first
            val label = pair.second
            val chip = makeChipButton(label, mins == 0).apply {
                setOnClickListener {
                    sleepDeadlineMs = if (mins > 0) System.currentTimeMillis() + mins * 60_000L else 0L
                    showQuickNotice(if (mins > 0) "Wyłącznik snu: $mins min" else "Wyłącznik snu wyłączony")
                }
            }
            fullSleepRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                marginEnd = dp(6)
            })
        }
        body.addView(fullSleepRow)

        fullDescription = TextView(this).apply {
            setTextColor(K2049Palette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(0f, 1.22f)
            background = roundedBox(K2049Palette.BG_CARD, K2049Palette.STROKE_SUBTLE, dp(10))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        body.addView(fullDescription, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        contentScroll.addView(body)
        fullPlayerOverlay.addView(contentScroll)
    }

    private fun refreshSpeedChips() {
        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        for (i in 0 until fullSpeedRow.childCount) {
            val tv = fullSpeedRow.getChildAt(i) as? TextView ?: continue
            val sp = speeds.getOrNull(i) ?: 1.0f
            styleChipButton(tv, "${sp}x", sp == currentSpeed, K2049Palette.CYAN)
        }
    }

    private val delayedSearchRunnable = Runnable {
        triggerContextualSearch()
    }

    private fun switchMainSection(section: Int) {
        if (mainSection == section) return
        mainSection = section
        openedPodcast = null
        openedEpisodes = emptyList()
        styleMainSectionButtons()
        updateSearchHint()
        val currentQ = if (mainSection == 0) radioSearchQuery else podcastSearchQuery
        if (searchInput.text?.toString() != currentQ) {
            searchInput.setText(currentQ)
            searchInput.setSelection(currentQ.length)
        }
        refreshSubTabs()
        reloadCurrentList()
    }

    private fun styleMainSectionButtons() {
        val rActive = mainSection == 0
        tabRadioBtn.text = "📻 STACJE RADIOWE"
        tabRadioBtn.setTextColor(if (rActive) K2049Palette.BG_DEEP else K2049Palette.TEXT_PRIMARY)
        tabRadioBtn.background = roundedBox(
            if (rActive) K2049Palette.CYAN else K2049Palette.BG_CARD,
            if (rActive) K2049Palette.CYAN else K2049Palette.STROKE_SUBTLE,
            dp(9)
        )

        val pActive = mainSection == 1
        tabPodcastBtn.text = "🎙 PODCASTY PL"
        tabPodcastBtn.setTextColor(if (pActive) K2049Palette.BG_DEEP else K2049Palette.TEXT_PRIMARY)
        tabPodcastBtn.background = roundedBox(
            if (pActive) K2049Palette.AMBER else K2049Palette.BG_CARD,
            if (pActive) K2049Palette.AMBER else K2049Palette.STROKE_SUBTLE,
            dp(9)
        )
    }

    private fun updateSearchHint() {
        searchInput.hint = if (mainSection == 0) {
            "Szukaj wyłącznie w radiach (np. 357, rock, jazz)..."
        } else {
            "Szukaj wyłącznie w podcastach (np. Górczyk, Szewko)..."
        }
    }

    private fun refreshSubTabs() {
        subTabsRow.removeAllViews()
        if (mainSection == 0) {
            val items = listOf(0 to "KATALOG PL", 1 to "★ ULUBIONE", 2 to "OSTATNIO")
            for (pair in items) {
                val idx = pair.first
                val title = pair.second
                val active = radioSubTab == idx && radioSearchQuery.isBlank()
                val btn = makeChipButton(title, active, K2049Palette.CYAN).apply {
                    setOnClickListener {
                        radioSubTab = idx
                        if (radioSearchQuery.isNotBlank()) searchInput.setText("")
                        refreshSubTabs()
                        reloadCurrentList()
                    }
                }
                subTabsRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                    marginEnd = dp(6)
                })
            }
        } else {
            val entries = ArrayList<Pair<String, String>>()
            entries.add("top_pl" to "🔥 TOP POLSKA")
            entries.add("fav" to "★ ULUBIONE")
            entries.add("recent" to "OSTATNIO")
            for (cat in OnlineCatalogRepository.categories) {
                if (cat.id != "top_pl") entries.add(cat.id to cat.title.uppercase(Locale.ROOT))
            }
            for (pair in entries) {
                val id = pair.first
                val title = pair.second
                val active = podcastSubTab == id && podcastSearchQuery.isBlank() && openedPodcast == null
                val btn = makeChipButton(title, active, K2049Palette.AMBER).apply {
                    setOnClickListener {
                        podcastSubTab = id
                        openedPodcast = null
                        openedEpisodes = emptyList()
                        if (podcastSearchQuery.isNotBlank()) searchInput.setText("")
                        refreshSubTabs()
                        reloadCurrentList()
                    }
                }
                subTabsRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                    marginEnd = dp(6)
                })
            }
        }
    }

    private fun triggerContextualSearch() {
        refreshSubTabs()
        reloadCurrentList()
    }

    private fun reloadCurrentList() {
        if (mainSection == 0) {
            loadRadiosView()
        } else {
            val pod = openedPodcast
            if (pod != null) {
                loadPodcastEpisodesView(pod)
            } else {
                loadPodcastsCatalogView()
            }
        }
    }

    private fun loadRadiosView() {
        val q = radioSearchQuery.trim()
        if (q.isNotBlank()) {
            showLoadingRow("Szukam stacji radiowych dla „$q”...")
            RadioCommander.ioExecutor.execute {
                val results = OnlineCatalogRepository.searchRadiosOnline(q)
                uiHandler.post {
                    if (mainSection == 0 && radioSearchQuery.trim() == q) {
                        renderRadioCards(results, "Brak stacji radiowych dla „$q”.")
                    }
                }
            }
            return
        }

        val list = when (radioSubTab) {
            1 -> FavoritesAndRecentsStore.getFavoriteRadios(this)
            2 -> FavoritesAndRecentsStore.getRecentRadios(this)
            else -> Catalog.radios
        }
        val emptyMsg = when (radioSubTab) {
            1 -> "Brak ulubionych stacji. Kliknij gwiazdkę przy wybranym radiu."
            2 -> "Brak ostatnio słuchanych stacji."
            else -> "Brak stacji w katalogu."
        }
        renderRadioCards(list, emptyMsg)
    }

    private fun renderRadioCards(radios: List<RadioPreset>, emptyMsg: String) {
        listContainer.removeAllViews()
        if (radios.isEmpty()) {
            listContainer.addView(makeEmptyStateView(emptyMsg))
            return
        }
        for (preset in radios) {
            val isCurrent = !RadioCommander.isPodcastMode &&
                normalizePl(RadioCommander.currentStationTitle) == normalizePl(preset.name)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(8), dp(10))
                background = roundedBox(
                    if (isCurrent) K2049Palette.BG_CARD_ACTIVE else K2049Palette.BG_CARD,
                    if (isCurrent) K2049Palette.CYAN else K2049Palette.STROKE_SUBTLE,
                    dp(12)
                )
                setOnClickListener {
                    RadioCommander.playRadioPreset(this@MainActivity, preset, speakConfirm = false)
                    reloadCurrentList()
                }
            }

            val art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            K2049ImageLoader.load(art, preset.artworkUrl, preset.name, K2049Palette.CYAN)
            card.addView(art, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginEnd = dp(12) })

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleTv = TextView(this).apply {
                text = preset.name
                setTextColor(K2049Palette.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTv = TextView(this).apply {
                text = preset.subtitle.ifBlank { "Radio na żywo" }
                setTextColor(K2049Palette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(titleTv)
            textCol.addView(subTv)
            card.addView(textCol)

            val star = K2049StarView(this).apply {
                isFavorite = FavoritesAndRecentsStore.isFavoriteRadio(this@MainActivity, preset.name)
                setOnClickListener {
                    val stream = preset.directUrls.firstOrNull().orEmpty()
                    val added = FavoritesAndRecentsStore.toggleFavoriteRadio(
                        this@MainActivity, preset.name, preset.subtitle, stream, preset.artworkUrl
                    )
                    isFavorite = added
                    showFavoriteNotice(added)
                    syncPlayersUi()
                    if (radioSubTab == 1 && !added) reloadCurrentList()
                }
            }
            card.addView(star, LinearLayout.LayoutParams(dp(44), dp(44)))

            listContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }
    }

    private fun loadPodcastsCatalogView() {
        val q = podcastSearchQuery.trim()
        if (q.isNotBlank()) {
            showLoadingRow("Szukam podcastów dla „$q”...")
            RadioCommander.ioExecutor.execute {
                val results = OnlineCatalogRepository.searchPodcastsOnline(q)
                uiHandler.post {
                    if (mainSection == 1 && openedPodcast == null && podcastSearchQuery.trim() == q) {
                        renderPodcastCards(results, "Nie znaleziono podcastów dla „$q”.")
                    }
                }
            }
            return
        }

        if (podcastSubTab == "fav") {
            val favs = FavoritesAndRecentsStore.getFavoritePodcasts(this)
            renderPodcastCards(favs, "Brak ulubionych podcastów. Kliknij gwiazdkę przy kanale.")
            return
        }

        if (podcastSubTab == "recent") {
            val recents = PodcastHistoryStore.getRecentEpisodes(this, 30)
            renderRecentEpisodes(recents)
            return
        }

        val catId = podcastSubTab
        showLoadingRow("Pobieram polski katalog podcastów...")
        RadioCommander.ioExecutor.execute {
            val list = OnlineCatalogRepository.getCategoryPodcasts(catId)
            uiHandler.post {
                if (mainSection == 1 && openedPodcast == null && podcastSubTab == catId && podcastSearchQuery.isBlank()) {
                    renderPodcastCards(list, "Brak podcastów w tej kategorii.")
                }
            }
        }
    }

    private fun renderPodcastCards(podcasts: List<PodcastPreset>, emptyMsg: String) {
        listContainer.removeAllViews()
        if (podcasts.isEmpty()) {
            listContainer.addView(makeEmptyStateView(emptyMsg))
            return
        }
        for (pod in podcasts) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(8), dp(10))
                background = roundedBox(K2049Palette.BG_CARD, K2049Palette.STROKE_SUBTLE, dp(12))
                setOnClickListener {
                    openedPodcast = pod
                    openedEpisodes = emptyList()
                    refreshSubTabs()
                    loadPodcastEpisodesView(pod)
                }
            }

            val art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            K2049ImageLoader.load(art, pod.artworkUrl, pod.name, K2049Palette.AMBER)
            card.addView(art, LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginEnd = dp(12) })

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleTv = TextView(this).apply {
                text = pod.name
                setTextColor(K2049Palette.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTv = TextView(this).apply {
                text = pod.subtitle.ifBlank { "Podcast • kliknij, aby otworzyć odcinki" }
                setTextColor(K2049Palette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(titleTv)
            textCol.addView(subTv)
            card.addView(textCol)

            val star = K2049StarView(this).apply {
                isFavorite = FavoritesAndRecentsStore.isFavoritePodcast(this@MainActivity, pod.name)
                setOnClickListener {
                    val added = FavoritesAndRecentsStore.toggleFavoritePodcast(this@MainActivity, pod)
                    isFavorite = added
                    showFavoriteNotice(added)
                    syncPlayersUi()
                    if (podcastSubTab == "fav" && !added) reloadCurrentList()
                }
            }
            card.addView(star, LinearLayout.LayoutParams(dp(44), dp(44)))

            listContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }
    }

    private fun renderRecentEpisodes(items: List<SavedProgress>) {
        listContainer.removeAllViews()
        if (items.isEmpty()) {
            listContainer.addView(makeEmptyStateView("Brak niedokończonych lub ostatnich odcinków."))
            return
        }
        for (sp in items) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = roundedBox(K2049Palette.BG_CARD, K2049Palette.STROKE_SUBTLE, dp(12))
                setOnClickListener {
                    val preset = PodcastPreset(name = sp.podcastName, artworkUrl = sp.artworkUrl)
                    val ep = EpisodeItem(title = sp.episodeTitle, audioUrl = sp.audioUrl, artworkUrl = sp.artworkUrl)
                    RadioCommander.playPodcastEpisode(this@MainActivity, preset, ep, autoResume = true)
                }
            }
            val art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            K2049ImageLoader.load(art, sp.artworkUrl, sp.podcastName, K2049Palette.AMBER)
            card.addView(art, LinearLayout.LayoutParams(dp(54), dp(54)).apply { marginEnd = dp(10) })

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val t1 = TextView(this).apply {
                text = sp.episodeTitle
                setTextColor(K2049Palette.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                maxLines = 2
            }
            val posTxt = "${sp.podcastName} • od ${formatMs(sp.positionMs)}"
            val t2 = TextView(this).apply {
                text = posTxt
                setTextColor(K2049Palette.AMBER)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            }
            col.addView(t1)
            col.addView(t2)
            card.addView(col)

            listContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }
    }

    private fun loadPodcastEpisodesView(pod: PodcastPreset) {
        listContainer.removeAllViews()

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(10))
        }
        val backBtn = makeChipButton("← POWRÓT", false, K2049Palette.AMBER).apply {
            setOnClickListener {
                openedPodcast = null
                openedEpisodes = emptyList()
                refreshSubTabs()
                reloadCurrentList()
            }
        }
        val showTitle = TextView(this).apply {
            text = pod.name
            setTextColor(K2049Palette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val favStar = K2049StarView(this).apply {
            isFavorite = FavoritesAndRecentsStore.isFavoritePodcast(this@MainActivity, pod.name)
            setOnClickListener {
                val added = FavoritesAndRecentsStore.toggleFavoritePodcast(this@MainActivity, pod)
                isFavorite = added
                showFavoriteNotice(added)
                syncPlayersUi()
            }
        }
        headerRow.addView(backBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
        headerRow.addView(showTitle)
        headerRow.addView(favStar, LinearLayout.LayoutParams(dp(44), dp(44)))
        listContainer.addView(headerRow)

        if (openedEpisodes.isNotEmpty()) {
            appendEpisodeCards(pod, openedEpisodes)
            return
        }

        val loading = makeEmptyStateView("Pobieram odcinki „${pod.name}”...")
        listContainer.addView(loading)
        RadioCommander.ioExecutor.execute {
            val eps = OnlineCatalogRepository.fetchEpisodes(pod, 60)
            uiHandler.post {
                if (openedPodcast?.name == pod.name) {
                    openedEpisodes = eps
                    listContainer.removeView(loading)
                    if (eps.isEmpty()) {
                        listContainer.addView(makeEmptyStateView("Nie udało się pobrać odcinków tego kanału. Sprawdź połączenie sieciowe."))
                    } else {
                        appendEpisodeCards(pod, eps)
                    }
                }
            }
        }
    }

    private fun appendEpisodeCards(pod: PodcastPreset, episodes: List<EpisodeItem>) {
        for (ep in episodes) {
            val isPlayingThis = RadioCommander.isPodcastMode && RadioCommander.currentStreamUrl == ep.audioUrl
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = roundedBox(
                    if (isPlayingThis) K2049Palette.BG_CARD_ACTIVE else K2049Palette.BG_CARD,
                    if (isPlayingThis) K2049Palette.AMBER else K2049Palette.STROKE_SUBTLE,
                    dp(12)
                )
                setOnClickListener {
                    RadioCommander.playPodcastEpisode(this@MainActivity, pod, ep, autoResume = true)
                    loadPodcastEpisodesView(pod)
                }
            }

            val art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            K2049ImageLoader.load(art, ep.artworkUrl.ifBlank { pod.artworkUrl }, pod.name, K2049Palette.AMBER)
            card.addView(art, LinearLayout.LayoutParams(dp(60), dp(60)).apply { marginEnd = dp(10) })

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleTv = TextView(this).apply {
                text = ep.title
                setTextColor(K2049Palette.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(titleTv)

            if (ep.description.isNotBlank()) {
                val descTv = TextView(this).apply {
                    text = ep.description
                    setTextColor(K2049Palette.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                }
                col.addView(descTv)
            }

            val savedMs = PodcastHistoryStore.findSavedPositionMs(this, pod.name, ep.audioUrl)
            val metaParts = ArrayList<String>()
            if (ep.durationSec > 0L) metaParts.add(formatMs(ep.durationSec * 1000L))
            if (savedMs > 5_000L) metaParts.add("wznów od ${formatMs(savedMs)}")
            if (metaParts.isNotEmpty()) {
                val metaTv = TextView(this).apply {
                    text = metaParts.joinToString(" • ")
                    setTextColor(K2049Palette.AMBER)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    setPadding(0, dp(4), 0, 0)
                }
                col.addView(metaTv)
            }
            card.addView(col)

            val playBadge = TextView(this).apply {
                text = if (isPlayingThis && RadioCommander.isPlaying) "⏸" else "▶"
                gravity = Gravity.CENTER
                setTextColor(K2049Palette.BG_DEEP)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                background = roundedBox(K2049Palette.AMBER, K2049Palette.AMBER, dp(18))
            }
            card.addView(playBadge, LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                marginStart = dp(8)
                gravity = Gravity.CENTER_VERTICAL
            })

            listContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }
    }

    private fun toggleJoiManual() {
        if (!hasMicPermission()) {
            requestMicPermission(101)
            return
        }
        JoiAssistant.toggleManualSession(this)
        uiHandler.postDelayed({ syncTopControls() }, 80L)
    }

    private fun toggleBackgroundGuard() {
        if (VoiceGuardService.guardEnabled) {
            VoiceGuardService.stop(this)
            syncTopControls()
            showQuickNotice("Tryb Tło wyłączony")
        } else {
            if (!hasMicPermission()) {
                requestMicPermission(102)
                return
            }
            VoiceGuardService.start(this)
            syncTopControls()
            showQuickNotice("Tryb Tło aktywny – powiedz „Joi” i polecenie")
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestMicPermission(code: Int) {
        val perms = ArrayList<String>()
        perms.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), code)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasMicPermission()) {
            if (requestCode == 101) JoiAssistant.toggleManualSession(this)
            if (requestCode == 102) VoiceGuardService.start(this)
            syncTopControls()
        } else {
            showQuickNotice("Brak uprawnienia do mikrofonu dla Joi")
        }
    }

    private fun syncTopControls() {
        val joiActive = JoiAssistant.isSessionActive()
        joiBtn.active = joiActive
        oscView.active = joiActive
        oscContainer.visibility = if (joiActive) View.VISIBLE else View.GONE

        val bgOn = VoiceGuardService.guardEnabled
        styleChipButton(
            bgGuardBtn,
            if (bgOn) "● TŁO WŁ" else "○ TŁO",
            bgOn,
            K2049Palette.GREEN_OK
        )
    }

    private fun syncPlayersUi() {
        val isPod = RadioCommander.isPodcastMode
        val title = if (isPod) {
            RadioCommander.currentEpisode?.title?.ifBlank { RadioCommander.currentStationTitle } ?: RadioCommander.currentStationTitle
        } else {
            RadioCommander.currentStationTitle
        }
        val subtitle = if (isPod) {
            RadioCommander.currentStationTitle
        } else {
            RadioCommander.currentLiveTrackTitle.ifBlank { RadioCommander.currentStationSubtitle }
        }
        val accent = if (isPod) K2049Palette.AMBER else K2049Palette.CYAN

        miniTitle.text = title
        miniSubtitle.text = subtitle
        miniSubtitle.setTextColor(accent)
        miniPlayBtn.text = if (RadioCommander.isPlaying) "⏸" else "▶"
        K2049ImageLoader.load(miniArt, RadioCommander.currentArtworkUrl, RadioCommander.currentStationTitle, accent)

        val isFav = if (isPod) {
            FavoritesAndRecentsStore.isFavoritePodcast(this, RadioCommander.currentStationTitle)
        } else {
            FavoritesAndRecentsStore.isFavoriteRadio(this, RadioCommander.currentStationTitle)
        }
        miniStar.isFavorite = isFav
        fullStar.isFavorite = isFav

        val posMs = readSafePositionMs()
        val durMs = readSafeDurationMs()
        val parentW = (miniPlayerBox.width).coerceAtLeast(1)
        val ratio = if (isPod && durMs > 0L) (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else if (RadioCommander.isPlaying) 1f else 0f
        val lp = miniProgress.layoutParams
        lp.width = (parentW * ratio).toInt()
        miniProgress.layoutParams = lp
        miniProgress.setBackgroundColor(accent)

        if (fullPlayerOverlay.visibility == View.VISIBLE) {
            fullTitle.text = title
            fullSubtitle.text = subtitle
            fullSubtitle.setTextColor(accent)
            fullPlayPauseBtn.text = if (RadioCommander.isPlaying) "⏸" else "▶"
            K2049ImageLoader.load(fullArt, RadioCommander.currentArtworkUrl, RadioCommander.currentStationTitle, accent)

            fullSeekBar.isEnabled = isPod && durMs > 0L
            fullSpeedRow.visibility = if (isPod) View.VISIBLE else View.GONE
            if (isPod && durMs > 0L) {
                if (!userSeeking) {
                    fullSeekBar.progress = ((posMs * 1000L) / durMs).toInt().coerceIn(0, 1000)
                    fullTimeLeft.text = formatMs(posMs)
                }
                fullTimeRight.text = formatMs(durMs)
            } else {
                fullSeekBar.progress = if (RadioCommander.isPlaying) 1000 else 0
                fullTimeLeft.text = "STRUMIEŃ"
                fullTimeRight.text = "NA ŻYWO"
            }

            val desc = if (isPod) {
                RadioCommander.currentEpisode?.description?.ifBlank { "Brak dodatkowego opisu odcinka." } ?: ""
            } else {
                "Stacja radiowa na żywo: ${RadioCommander.currentStationTitle}\n${RadioCommander.currentStationSubtitle}"
            }
            fullDescription.text = desc
        }
    }

    private fun readSafePositionMs(): Long =
        try { RadioCommander.player?.currentPosition?.coerceAtLeast(0L) ?: RadioCommander.lastKnownPositionMs } catch (_: Throwable) { 0L }

    private fun readSafeDurationMs(): Long =
        try {
            val d = RadioCommander.player?.duration ?: RadioCommander.lastKnownDurationMs
            if (d > 0L) d else 0L
        } catch (_: Throwable) { 0L }

    private fun toggleCurrentPlayingFavorite() {
        val added = if (RadioCommander.isPodcastMode) {
            val pod = RadioCommander.currentPodcastPreset ?: PodcastPreset(
                name = RadioCommander.currentStationTitle,
                artworkUrl = RadioCommander.currentArtworkUrl
            )
            FavoritesAndRecentsStore.toggleFavoritePodcast(this, pod)
        } else {
            FavoritesAndRecentsStore.toggleFavoriteRadio(
                this,
                RadioCommander.currentStationTitle,
                RadioCommander.currentStationSubtitle,
                RadioCommander.currentStreamUrl,
                RadioCommander.currentArtworkUrl
            )
        }
        showFavoriteNotice(added)
        syncPlayersUi()
        reloadCurrentList()
    }

    private fun showFavoriteNotice(added: Boolean) {
        val msg = if (added) "Dodano do ulubionych" else "Usunięto z ulubionych"
        showQuickNotice(msg)
    }

    private fun showQuickNotice(msg: String) {
        RadioCommander.updateStatus(msg)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun openFullPlayer() {
        fullPlayerOverlay.visibility = View.VISIBLE
        syncPlayersUi()
    }

    private fun checkSleepTimer() {
        if (sleepDeadlineMs > 0L && System.currentTimeMillis() >= sleepDeadlineMs) {
            sleepDeadlineMs = 0L
            RadioCommander.pause(this)
            showQuickNotice("Wyłącznik snu zatrzymał odtwarzanie")
        }
    }

    private fun showLoadingRow(message: String) {
        listContainer.removeAllViews()
        listContainer.addView(makeEmptyStateView(message))
    }

    private fun makeEmptyStateView(message: String): TextView = TextView(this).apply {
        text = message
        gravity = Gravity.CENTER
        setTextColor(K2049Palette.TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.MONOSPACE
        setPadding(dp(18), dp(34), dp(18), dp(34))
    }

    private fun makeChipButton(label: String, active: Boolean, accent: Int = K2049Palette.CYAN): TextView =
        TextView(this).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(11), 0, dp(11), 0)
            styleChipButton(this, label, active, accent)
        }

    private fun styleChipButton(tv: TextView, label: String, active: Boolean, accent: Int) {
        tv.text = label
        tv.setTextColor(if (active) K2049Palette.BG_DEEP else K2049Palette.TEXT_PRIMARY)
        tv.background = roundedBox(
            if (active) accent else K2049Palette.BG_CARD,
            if (active) accent else K2049Palette.STROKE_SUBTLE,
            dp(17)
        )
    }

    private fun roundedBox(fillColor: Int, strokeColor: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
        } catch (_: Throwable) {}
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
