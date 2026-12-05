package pl.majsterradio

import android.Manifest
import android.annotation.SuppressLint
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.random.Random

// Warstwa 0: Animowany padajacy deszcz Blade Runner 2049 + krople bokeh na szybie Spinnera
class BladeRunnerRainBackdropView(context: Context) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val bokehPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dropCount = 58
    private val dropX = FloatArray(dropCount)
    private val dropY = FloatArray(dropCount)
    private val dropSpeed = FloatArray(dropCount)
    private val dropLen = FloatArray(dropCount)
    private val dropAlpha = IntArray(dropCount)
    private val dropAmber = BooleanArray(dropCount)

    private val bokehCount = 16
    private val bokehX = FloatArray(bokehCount)
    private val bokehY = FloatArray(bokehCount)
    private val bokehR = FloatArray(bokehCount)
    private val bokehSpeed = FloatArray(bokehCount)
    private val bokehAmber = BooleanArray(bokehCount)

    private var initialized = false
    private var lastW = 0
    private var lastH = 0
    private var bgShader: Shader? = null
    private var topGlowShader: Shader? = null

    private fun initParticles(w: Int, h: Int) {
        val rnd = Random(2049)
        val d = resources.displayMetrics.density
        for (i in 0 until dropCount) {
            dropX[i] = rnd.nextFloat() * (w + 120f * d)
            dropY[i] = rnd.nextFloat() * h
            dropSpeed[i] = (7.5f + rnd.nextFloat() * 11.5f) * d
            dropLen[i] = (20f + rnd.nextFloat() * 48f) * d
            dropAlpha[i] = 45 + rnd.nextInt(95)
            dropAmber[i] = i % 6 == 0
        }
        for (i in 0 until bokehCount) {
            bokehX[i] = rnd.nextFloat() * w
            bokehY[i] = rnd.nextFloat() * h
            bokehR[i] = (4f + rnd.nextFloat() * 11f) * d
            bokehSpeed[i] = (0.25f + rnd.nextFloat() * 0.65f) * d
            bokehAmber[i] = i % 2 == 0
        }
        initialized = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && (w != lastW || h != lastH)) {
            lastW = w
            lastH = h
            bgShader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(
                    Color.parseColor("#160E07"),
                    Color.parseColor("#080B10"),
                    Color.parseColor("#061E26"),
                    Color.parseColor("#07313B")
                ),
                floatArrayOf(0f, 0.36f, 0.74f, 1f),
                Shader.TileMode.CLAMP
            )
            topGlowShader = RadialGradient(
                w * 0.22f, h * 0.14f, w * 0.75f,
                Color.argb(52, 255, 125, 0),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            initParticles(w, h)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (!initialized) initParticles(w, h)

        bgPaint.shader = bgShader
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        bgPaint.shader = topGlowShader
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)
        bgPaint.shader = null

        val d = resources.displayMetrics.density

        // Rozmyte krople swiatla neonow na szybie (bokeh)
        for (i in 0 until bokehCount) {
            bokehPaint.color = if (bokehAmber[i]) {
                Color.argb(38, 255, 138, 0)
            } else {
                Color.argb(34, 0, 220, 235)
            }
            canvas.drawCircle(bokehX[i], bokehY[i], bokehR[i], bokehPaint)
            bokehY[i] += bokehSpeed[i]
            if (bokehY[i] - bokehR[i] > h) {
                bokehY[i] = -bokehR[i]
                bokehX[i] = (bokehX[i] + w * 0.37f) % w
            }
        }

        // Ukosne strugi padajacego deszczu
        for (i in 0 until dropCount) {
            val x = dropX[i]
            val y = dropY[i]
            val len = dropLen[i]
            val dx = -len * 0.21f
            rainPaint.strokeWidth = if (i % 4 == 0) 1.6f * d else 1.0f * d
            rainPaint.color = if (dropAmber[i]) {
                Color.argb(dropAlpha[i], 255, 148, 20)
            } else {
                Color.argb(dropAlpha[i], 0, 220, 235)
            }
            canvas.drawLine(x, y, x + dx, y + len, rainPaint)

            dropY[i] = y + dropSpeed[i]
            dropX[i] = x - dropSpeed[i] * 0.21f
            if (dropY[i] > h + len || dropX[i] < -60f * d) {
                dropY[i] = -len - (i * 7 % 90)
                dropX[i] = ((x + w * 0.63f + 160f * d) % (w + 140f * d))
            }
        }

        postInvalidateOnAnimation()
    }
}

// Warstwa NA SAMYM WIERZCHU: Poziome linie kineskopowe CRT ze starych monitorow Blade Runnera!
// Nie przechwytuje dotyku — rysuje prazki CRT na kartach, kafelkach stacji, fali i suwaku GAIN.
class BladeRunnerCrtOverlayView(context: Context) : View(context) {
    private val linePaint = Paint()
    private val beamPaint = Paint()
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private var scanBeamY = 0f

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val d = resources.displayMetrics.density
        val step = (3.0f * d).coerceAtLeast(5f)
        val darkThickness = (1.15f * d).coerceAtLeast(1.5f)

        // Poziome linie kineskopowe CRT na calej wysokosci ekranu
        linePaint.color = Color.argb(58, 0, 0, 0)
        var y = 0f
        while (y < h) {
            canvas.drawRect(0f, y, w, y + darkThickness, linePaint)
            y += step
        }

        // Subtelny, powoli przesuwajacy sie pasek odswiezania monitora CRT Spinnera
        val beamHeight = 36f * d
        beamPaint.shader = LinearGradient(
            0f, scanBeamY - beamHeight, 0f, scanBeamY,
            intArrayOf(Color.TRANSPARENT, Color.argb(14, 0, 220, 235), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, scanBeamY - beamHeight, w, scanBeamY, beamPaint)
        beamPaint.shader = null

        scanBeamY += 1.4f * d
        if (scanBeamY - beamHeight > h) {
            scanBeamY = 0f
        }

        // Delikatna winieta krawedzi kineskopu
        borderPaint.strokeWidth = 3f * d
        borderPaint.color = Color.argb(42, 255, 138, 0)
        canvas.drawRect(1.5f * d, 1.5f * d, w - 1.5f * d, h - 1.5f * d, borderPaint)

        postInvalidateOnAnimation()
    }
}

@SuppressLint("ClickableViewAccessibility")
class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_PERM_GUARD = 2049
        private const val REQ_PERM_MIC = 2050
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var activeBottomTab = 1
    private var openChannelPodcast: PodcastPreset? = null

    private lateinit var topBarContainer: LinearLayout
    private lateinit var bottomDockContainer: LinearLayout
    private lateinit var mainContentScroll: ScrollView
    private lateinit var mainDeckContainer: LinearLayout
    private lateinit var channelOverlayHost: FrameLayout

    private lateinit var headerFreqText: TextView
    private lateinit var speakerMuteBtn: TextView
    private lateinit var noirStatusSub: TextView
    private lateinit var noirSwitchView: NoirSwitchPillView

    private lateinit var terminalSectionWrap: LinearLayout
    private lateinit var vkStateLabel: TextView
    private lateinit var waveView: VoightKampffWaveView
    private lateinit var terminalPromptText: TextView
    private lateinit var commandEdit: EditText

    private lateinit var continueSectionWrap: LinearLayout
    private lateinit var radiosSectionWrap: LinearLayout
    private lateinit var podcastsSectionWrap: LinearLayout

    private lateinit var playBarBtn: TextView
    private lateinit var gainSlider: GainSliderView
    private lateinit var gainPctText: TextView

    private lateinit var navBtnTerminal: TextView
    private lateinit var navBtnRadios: TextView
    private lateinit var navBtnPodcasts: TextView

    private var overlayScrubProgress: View? = null
    private var overlayTimeLabel: TextView? = null
    private var overlayScrubTrackWidth: Int = 0
    private var lastHistorySignature: String = ""

    private val cardMap = mutableMapOf<String, LinearLayout>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#08090C")
        window.navigationBarColor = Color.parseColor("#080A0E")

        RadioCommander.init(this)
        buildSpinner2049Screen()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (openChannelPodcast != null) {
                    closePodcastChannelAnimated()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        RadioCommander.onStateChanged = { runOnUiThread { refreshSpinnerUi() } }
        RadioCommander.onProgressTick = { posMs, durMs -> runOnUiThread { updateLiveProgressUi(posMs, durMs) } }

        applyBottomTabSelection(activeBottomTab)
        refreshSpinnerUi()
        checkVoiceIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        checkVoiceIntent(intent)
    }

    override fun onDestroy() {
        RadioCommander.onStateChanged = null
        RadioCommander.onProgressTick = null
        uiScope.cancel()
        super.onDestroy()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun roundedPanel(
        fillTop: String,
        fillBot: String,
        strokeHex: String,
        radiusDp: Int = 18,
        strokeDp: Float = 1.1f
    ): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Color.parseColor(fillTop), Color.parseColor(fillBot))
    ).apply {
        cornerRadius = dp(radiusDp).toFloat()
        setStroke((strokeDp * resources.displayMetrics.density).roundToInt().coerceAtLeast(1), Color.parseColor(strokeHex))
    }

    private fun ripplePanel(
        fillTop: String,
        fillBot: String,
        strokeHex: String,
        rippleHex: String = "#33FF8A00",
        radiusDp: Int = 18,
        strokeDp: Float = 1.1f
    ): RippleDrawable = RippleDrawable(
        ColorStateList.valueOf(Color.parseColor(rippleHex)),
        roundedPanel(fillTop, fillBot, strokeHex, radiusDp, strokeDp),
        null
    )

    private fun buildSpinner2049Screen() {
        val rootFrame = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#08090C")) }

        // 1. Tlo z animowanym padajacym deszczem i poswiata Los Angeles 2049
        rootFrame.addView(
            BladeRunnerRainBackdropView(this),
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val screenVertical = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }

        // Naglowek identyczny jak na wizualizacji: K-2049 // AUDIO + SPINNER
        topBarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            setBackgroundColor(Color.parseColor("#88090C10"))
        }

        val leftBrandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brandRow.addView(View(this).apply {
            background = roundedPanel("#FF9E00", "#FF6D00", "#FFB74D", radiusDp = 8)
            layoutParams = LinearLayout.LayoutParams(dp(6), dp(26)).apply { setMargins(0, 0, dp(8), 0) }
        })

        val brandTitlesCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleLine1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleLine1.addView(TextView(this).apply {
            text = "K-2049 "
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            isSingleLine = true
            letterSpacing = 0.04f
        })
        titleLine1.addView(TextView(this).apply {
            text = "// "
            setTextColor(Color.parseColor("#FF7A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            isSingleLine = true
        })
        titleLine1.addView(TextView(this).apply {
            text = "AUDIO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            isSingleLine = true
            letterSpacing = 0.04f
        })
        brandTitlesCol.addView(titleLine1)

        brandTitlesCol.addView(TextView(this).apply {
            text = "SPINNER"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            isSingleLine = true
            letterSpacing = 0.08f
        })
        brandRow.addView(brandTitlesCol)
        leftBrandCol.addView(brandRow)

        headerFreqText = TextView(this).apply {
            text = "OFF-WORLD LINK // LIVE  •  98.4 MHZ"
            setTextColor(Color.parseColor("#00DCEB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            letterSpacing = 0.08f
            setPadding(dp(2), dp(4), dp(4), 0)
        }
        leftBrandCol.addView(headerFreqText)
        topBarContainer.addView(leftBrandCol)

        speakerMuteBtn = TextView(this).apply {
            text = "🔊"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = ripplePanel("#CC151920", "#CC0E1117", "#77FF8A00", radiusDp = 14)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(44)).apply { setMargins(dp(4), 0, dp(8), 0) }
            setOnClickListener {
                val nextMuted = !RadioCommander.ttsMuted
                RadioCommander.setVoiceMuted(nextMuted)
                Toast.makeText(
                    this@MainActivity,
                    if (nextMuted) "Głos Joi wyciszony (🔇)" else "Głos Joi aktywny (🔊)",
                    Toast.LENGTH_SHORT
                ).show()
                refreshSpinnerUi()
            }
        }
        topBarContainer.addView(speakerMuteBtn)

        val noirBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(9), dp(7))
            background = ripplePanel("#CC15181F", "#CC0D1015", "#77B85D00", radiusDp = 14)
            setOnClickListener { toggleBackgroundGuard() }
        }
        val noirTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(7), 0)
        }
        noirTextCol.addView(TextView(this).apply {
            text = "TRYB NOIR\n/ JOI TŁO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            letterSpacing = 0.04f
        })
        noirStatusSub = TextView(this).apply {
            text = "WYŁ. • DYFUZJA 3D"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.5f)
            typeface = Typeface.MONOSPACE
            isSingleLine = true
        }
        noirTextCol.addView(noirStatusSub)
        noirBox.addView(noirTextCol)

        noirSwitchView = NoirSwitchPillView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(24))
        }
        noirBox.addView(noirSwitchView)
        topBarContainer.addView(noirBox)

        screenVertical.addView(topBarContainer)

        // 2. Srodkowa przestrzen robocza + nakladka kanalu podcastu
        val middleHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        mainContentScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }

        mainDeckContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(18))
        }

        terminalSectionWrap = buildTerminalSection()
        continueSectionWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        radiosSectionWrap = buildRadiosSection()
        podcastsSectionWrap = buildPodcastsSection()

        mainDeckContainer.addView(terminalSectionWrap)
        mainDeckContainer.addView(continueSectionWrap)
        mainDeckContainer.addView(radiosSectionWrap)
        mainDeckContainer.addView(podcastsSectionWrap)

        mainContentScroll.addView(mainDeckContainer)
        middleHost.addView(mainContentScroll)

        channelOverlayHost = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setBackgroundColor(Color.parseColor("#EE070A0F"))
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        middleHost.addView(channelOverlayHost)

        screenVertical.addView(middleHost)

        // 3. Dolny dok sterowania (PLAY/PAUSE + suwak GAIN + zakladki nawigacji)
        bottomDockContainer = buildBottomDock()
        screenVertical.addView(bottomDockContainer)

        rootFrame.addView(screenVertical)

        // 4. Najwyzsza warstwa kineskopowa CRT (bez przechwytywania dotyku)
        rootFrame.addView(
            BladeRunnerCrtOverlayView(this),
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(sys.bottom, ime.bottom)
            topBarContainer.setPadding(dp(14), sys.top + dp(10), dp(14), dp(10))
            bottomDockContainer.setPadding(dp(12), dp(8), dp(12), bottomInset + dp(10))
            insets
        }

        setContentView(rootFrame)
    }

    private fun buildTerminalSection(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedPanel("#CC12161E", "#CC0A0D12", "#55FF8A00", radiusDp = 20, strokeDp = 1.2f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(12)) }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(this).apply {
            text = "VOIGHT-KAMPFF // JOI NLU"
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.06f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        vkStateLabel = TextView(this).apply {
            text = "GOTOWY • OFFLINE PL"
            setTextColor(Color.parseColor("#00DCEB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        headerRow.addView(vkStateLabel)
        wrap.addView(headerRow)

        waveView = VoightKampffWaveView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(74)).apply {
                setMargins(0, dp(8), 0, dp(8))
            }
        }
        wrap.addView(waveView)

        terminalPromptText = TextView(this).apply {
            text = "Terminal K-2049 gotowy. Wydaj polecenie głosowe np. „Włącz Radio 357”."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(2), dp(2), dp(2), dp(8))
        }
        wrap.addView(terminalPromptText)

        // Szybkie przyciski transportu (przydatne w warsztacie i przy podcastach)
        val transportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(8)) }
        }

        fun quickBtn(label: String, strokeHex: String, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                background = ripplePanel("#CC171C24", "#CC0E1218", strokeHex, radiusDp = 12)
                setPadding(dp(6), dp(9), dp(6), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener { onClick() }
            }
        }

        transportRow.addView(quickBtn("⏮ WSTECZ", "#4494A3B8") {
            if (RadioCommander.isCurrentPodcastPlaying()) RadioCommander.seekRelativeMs(-15_000L)
            else RadioCommander.prevRadioPreset(speakConfirm = false)
        })
        transportRow.addView(quickBtn("⏪ -15s", "#5500DCEB") {
            RadioCommander.seekRelativeMs(-15_000L)
        })
        transportRow.addView(quickBtn("⏩ +30s", "#5500DCEB") {
            RadioCommander.seekRelativeMs(30_000L)
        })
        transportRow.addView(quickBtn("⏭ DALEJ", "#55FF8A00") {
            if (RadioCommander.isCurrentPodcastPlaying()) RadioCommander.nextPodcastEpisodeOrChannel()
            else RadioCommander.nextRadioPreset(speakConfirm = false)
        })
        wrap.addView(transportRow)

        // Wiersz komend: przycisk mikrofonu + pole tekstowe + WYSLIJ
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val micBtn = TextView(this).apply {
            text = "🎙️ MÓW"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0B0E14"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            background = ripplePanel("#FFA000", "#FF6D00", "#FFD54F", rippleHex = "#44FFFFFF", radiusDp = 14)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, 0, dp(8), 0)
            }
            setOnClickListener { startInteractiveVoiceListen() }
        }
        inputRow.addView(micBtn)

        commandEdit = EditText(this).apply {
            hint = "np. cofnij o 15 sekund, zatrzymaj, 357..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = roundedPanel("#CC0B0E13", "#CC080A0E", "#3300DCEB", radiusDp = 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(8), 0)
            }
            setOnEditorActionListener { _, actionId, event ->
                val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                    submitTypedCommand()
                    true
                } else {
                    false
                }
            }
        }
        inputRow.addView(commandEdit)

        val sendBtn = TextView(this).apply {
            text = "⚡"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#00DCEB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = ripplePanel("#CC132229", "#CC0B1419", "#7700DCEB", rippleHex = "#3300DCEB", radiusDp = 14)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            setOnClickListener { submitTypedCommand() }
        }
        inputRow.addView(sendBtn)

        wrap.addView(inputRow)
        return wrap
    }

    private fun buildRadiosSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(10)) }
        }

        section.addView(sectionHeader("STACJE RADIOWE // SPINNER FM", "#FF8A00"))

        val radios = Catalog.radios
        var i = 0
        while (i < radios.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(8)) }
            }

            val leftCard = buildRadioTile(radios[i])
            row.addView(leftCard, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(4), 0)
            })

            if (i + 1 < radios.size) {
                val rightCard = buildRadioTile(radios[i + 1])
                row.addView(rightCard, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(4), 0, 0, 0)
                })
            } else {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                    setMargins(dp(4), 0, 0, 0)
                })
            }

            section.addView(row)
            i += 2
        }
        return section
    }

    private fun buildRadioTile(preset: RadioPreset): LinearLayout {
        val key = "R:${preset.name}"
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = ripplePanel("#CC131720", "#CC0B0E14", "#2E3744", radiusDp = 16)
            setOnClickListener { v ->
                animateTileTap(v)
                RadioCommander.playRadioPreset(preset, speakConfirm = true)
            }
        }

        val topLbl = if (preset.code == "357") "357" else preset.code
        val botLbl = if (preset.badgeStyle == "BOX") "FM" else ""
        val badge = BrandBadgeView(
            context = this,
            style = preset.badgeStyle,
            topText = topLbl,
            botText = botLbl,
            bgStartHex = preset.badgeBgHex,
            bgEndHex = "#0B0E14",
            fgHex = preset.badgeFgHex
        ).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                setMargins(0, 0, dp(10), 0)
            }
        }
        card.addView(badge)

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = preset.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        textCol.addView(TextView(this).apply {
            text = preset.subtitle
            setTextColor(Color.parseColor(preset.subtitleHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        card.addView(textCol)

        cardMap[key] = card
        return card
    }

    private fun buildPodcastsSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(10)) }
        }

        section.addView(sectionHeader("ARCHIWUM WALLACE // PODCASTY RSS", "#00DCEB"))

        val pods = Catalog.podcasts
        var i = 0
        while (i < pods.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(8)) }
            }

            val leftCard = buildPodcastTile(pods[i])
            row.addView(leftCard, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(4), 0)
            })

            if (i + 1 < pods.size) {
                val rightCard = buildPodcastTile(pods[i + 1])
                row.addView(rightCard, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(4), 0, 0, 0)
                })
            } else {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                    setMargins(dp(4), 0, 0, 0)
                })
            }

            section.addView(row)
            i += 2
        }
        return section
    }

    private fun buildPodcastTile(preset: PodcastPreset): LinearLayout {
        val key = "P:${preset.name}"
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = ripplePanel("#CC121822", "#CC0A0E15", "#2D3846", rippleHex = "#3300DCEB", radiusDp = 16)
            setOnClickListener { v ->
                animateTileTap(v)
                openPodcastChannelAnimated(preset)
            }
        }

        val badge = BrandBadgeView(
            context = this,
            style = "BOX",
            topText = preset.topLine,
            botText = preset.botLine,
            bgStartHex = preset.badgeBgStart,
            bgEndHex = preset.badgeBgEnd,
            fgHex = preset.accentHex
        ).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                setMargins(0, 0, dp(10), 0)
            }
        }
        card.addView(badge)

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = preset.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        textCol.addView(TextView(this).apply {
            text = preset.subtitle
            setTextColor(Color.parseColor(preset.accentHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.8f)
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        card.addView(textCol)

        cardMap[key] = card
        return card
    }

    private fun rebuildContinueSectionIfNeeded() {
        val history = PodcastHistoryStore.getAll(this).take(5)
        val sig = history.joinToString("|") { "${it.audioUrl}:${it.positionMs / 15000L}" }
        if (sig == lastHistorySignature) {
            updateSectionVisibilityForTab()
            return
        }
        lastHistorySignature = sig
        continueSectionWrap.removeAllViews()

        if (history.isNotEmpty()) {
            continueSectionWrap.addView(sectionHeader("WZNÓW OSTATNIO SŁUCHANE // PAMIĘĆ", "#B388FF"))
            history.forEach { item ->
                val min = (item.positionMs / 60000L).coerceAtLeast(1L)
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = ripplePanel("#CC171324", "#CC0C0A14", "#55B388FF", rippleHex = "#33B388FF", radiusDp = 14)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 0, 0, dp(7)) }
                    setOnClickListener {
                        RadioCommander.resumeSavedPodcast(item)
                    }
                }

                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(this).apply {
                    text = item.episodeTitle
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                })
                col.addView(TextView(this).apply {
                    text = "${item.podcastName}  •  od $min min"
                    setTextColor(Color.parseColor("#00DCEB"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                    typeface = Typeface.MONOSPACE
                    isSingleLine = true
                })
                row.addView(col)

                row.addView(TextView(this).apply {
                    text = "↺ WZNÓW"
                    setTextColor(Color.parseColor("#FF8A00"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setPadding(dp(8), 0, 0, 0)
                })
                continueSectionWrap.addView(row)
            }
        }
        updateSectionVisibilityForTab()
    }

    private fun buildBottomDock(): LinearLayout {
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(10))
            setBackgroundColor(Color.parseColor("#EE080B10"))
        }

        // Wiersz sterowania moca sygnalu i odtwarzaniem
        val controlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(8)) }
        }

        playBarBtn = TextView(this).apply {
            text = "▶ START"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            background = ripplePanel("#CC261608", "#CC140C05", "#AAFF8A00", radiusDp = 14)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, 0, dp(10), 0)
            }
            setOnClickListener { RadioCommander.togglePlayPause() }
        }
        controlRow.addView(playBarBtn)

        controlRow.addView(TextView(this).apply {
            text = "GAIN"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        })

        gainSlider = GainSliderView(this).apply {
            progress = RadioCommander.userGain
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
            onGainChanged = { frac ->
                RadioCommander.setGain(frac)
                gainPctText.text = "${(frac * 100f).roundToInt()}%"
            }
        }
        controlRow.addView(gainSlider)

        gainPctText = TextView(this).apply {
            text = "${(RadioCommander.userGain * 100f).roundToInt()}%"
            gravity = Gravity.END
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(dp(40), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        controlRow.addView(gainPctText)
        dock.addView(controlRow)

        // Dolna nawigacja zakladek
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun createNavTab(label: String, index: Int): TextView {
            return TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setPadding(dp(6), dp(9), dp(6), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener {
                    if (openChannelPodcast != null) closePodcastChannelAnimated()
                    applyBottomTabSelection(index)
                }
            }
        }

        navBtnTerminal = createNavTab("🎙 TERMINAL", 0)
        navBtnRadios = createNavTab("📻 STACJE FM", 1)
        navBtnPodcasts = createNavTab("🎧 PODCASTY", 2)

        navRow.addView(navBtnTerminal)
        navRow.addView(navBtnRadios)
        navRow.addView(navBtnPodcasts)
        dock.addView(navRow)

        return dock
    }

    private fun applyBottomTabSelection(tabIndex: Int) {
        activeBottomTab = tabIndex
        val tabs = listOf(navBtnTerminal, navBtnRadios, navBtnPodcasts)
        tabs.forEachIndexed { idx, btn ->
            val selected = idx == tabIndex
            btn.background = if (selected) {
                ripplePanel("#CC28180A", "#CC140D06", "#FF8A00", radiusDp = 12, strokeDp = 1.4f)
            } else {
                ripplePanel("#CC12161D", "#CC0B0E13", "#26303D", radiusDp = 12, strokeDp = 1.0f)
            }
            btn.setTextColor(if (selected) Color.parseColor("#FFB74D") else Color.parseColor("#94A3B8"))
        }
        updateSectionVisibilityForTab()
        mainContentScroll.post { mainContentScroll.smoothScrollTo(0, 0) }
    }

    private fun updateSectionVisibilityForTab() {
        val hasHistory = continueSectionWrap.childCount > 0
        when (activeBottomTab) {
            0 -> {
                terminalSectionWrap.visibility = View.VISIBLE
                continueSectionWrap.visibility = if (hasHistory) View.VISIBLE else View.GONE
                radiosSectionWrap.visibility = View.GONE
                podcastsSectionWrap.visibility = View.GONE
            }
            1 -> {
                terminalSectionWrap.visibility = View.VISIBLE
                continueSectionWrap.visibility = View.GONE
                radiosSectionWrap.visibility = View.VISIBLE
                podcastsSectionWrap.visibility = View.GONE
            }
            2 -> {
                terminalSectionWrap.visibility = View.GONE
                continueSectionWrap.visibility = if (hasHistory) View.VISIBLE else View.GONE
                radiosSectionWrap.visibility = View.GONE
                podcastsSectionWrap.visibility = View.VISIBLE
            }
        }
    }

    private fun openPodcastChannelAnimated(preset: PodcastPreset) {
        openChannelPodcast = preset
        channelOverlayHost.removeAllViews()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(14))
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }

        // Pasek powrotu i naglowka kanalu
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(10)) }
        }

        val backBtn = TextView(this).apply {
            text = "← WRÓĆ"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            background = ripplePanel("#CC181E27", "#CC0E1218", "#5594A3B8", radiusDp = 12)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { closePodcastChannelAnimated() }
        }
        topRow.addView(backBtn)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = preset.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        titleCol.addView(TextView(this).apply {
            text = preset.subtitle
            setTextColor(Color.parseColor(preset.accentHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            isSingleLine = true
        })
        topRow.addView(titleCol)

        val latestBtn = TextView(this).apply {
            text = "▶ NAJNOWSZY"
            setTextColor(Color.parseColor("#0B0E14"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            background = ripplePanel("#00DCEB", "#00ACC1", "#80FFFFFF", radiusDp = 12)
            setPadding(dp(11), dp(9), dp(11), dp(9))
            setOnClickListener {
                RadioCommander.playPodcastLatest(preset, speakConfirm = true)
            }
        }
        topRow.addView(latestBtn)
        root.addView(topRow)

        // Karta osi czasu i przewijania aktywnego podcastu
        val scrubCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedPanel("#CC131923", "#CC0B0F16", "#5500DCEB", radiusDp = 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(10)) }
        }

        val scrubTrack = FrameLayout(this).apply {
            background = roundedPanel("#222934", "#1A2029", "#334155", radiusDp = 8)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(14))
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_DOWN || ev.action == MotionEvent.ACTION_MOVE) {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    val w = v.width.coerceAtLeast(1)
                    val frac = (ev.x / w.toFloat()).coerceIn(0f, 1f)
                    RadioCommander.seekToFraction(frac)
                    true
                } else {
                    false
                }
            }
        }
        overlayScrubProgress = View(this).apply {
            background = roundedPanel("#00DCEB", "#0097A7", "#80FFFFFF", radiusDp = 8)
            layoutParams = FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        scrubTrack.addView(overlayScrubProgress)
        scrubTrack.post { overlayScrubTrackWidth = scrubTrack.width }
        scrubCard.addView(scrubTrack)

        val scrubBottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        overlayTimeLabel = TextView(this).apply {
            text = "00:00 / 00:00"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        scrubBottomRow.addView(overlayTimeLabel)

        fun miniJumpBtn(lbl: String, deltaMs: Long): TextView = TextView(this).apply {
            text = lbl
            setTextColor(Color.parseColor("#00DCEB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            background = ripplePanel("#CC16222B", "#CC0D151B", "#5500DCEB", radiusDp = 10)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(6), 0, 0, 0) }
            setOnClickListener { RadioCommander.seekRelativeMs(deltaMs) }
        }

        scrubBottomRow.addView(miniJumpBtn("-15s", -15_000L))
        scrubBottomRow.addView(miniJumpBtn("+30s", 30_000L))
        scrubBottomRow.addView(miniJumpBtn("+2m", 120_000L))
        scrubCard.addView(scrubBottomRow)
        root.addView(scrubCard)

        // Lista odcinkow z RSS
        val epScroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val epListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val loadingLabel = TextView(this).apply {
            text = "Łączenie z archiwum RSS (${preset.name})..."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(16), dp(8), dp(16))
        }
        epListContainer.addView(loadingLabel)
        epScroll.addView(epListContainer)
        root.addView(epScroll)

        channelOverlayHost.addView(root)
        channelOverlayHost.visibility = View.VISIBLE
        channelOverlayHost.alpha = 0f
        channelOverlayHost.translationY = dp(28).toFloat()
        channelOverlayHost.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        uiScope.launch {
            val episodes = RadioCommander.fetchPodcastEpisodesList(preset)
            if (openChannelPodcast?.name != preset.name) return@launch
            epListContainer.removeAllViews()
            if (episodes.isEmpty()) {
                epListContainer.addView(TextView(this@MainActivity).apply {
                    text = "Nie udało się pobrać listy odcinków RSS. Sprawdź połączenie sieciowe."
                    setTextColor(Color.parseColor("#FF8A80"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.MONOSPACE
                    setPadding(dp(8), dp(16), dp(8), dp(16))
                })
                return@launch
            }

            episodes.forEachIndexed { idx, ep ->
                val saved = PodcastHistoryStore.getForUrl(this@MainActivity, ep.audioUrl)
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(11), dp(12), dp(11))
                    background = ripplePanel("#CC131821", "#CC0B0E14", "#2B3645", rippleHex = "#3300DCEB", radiusDp = 14)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 0, 0, dp(8)) }
                    setOnClickListener {
                        RadioCommander.playPodcastEpisode(preset, ep, autoResume = true, speakConfirm = true)
                    }
                }

                row.addView(TextView(this@MainActivity).apply {
                    text = "${idx + 1}. ${ep.title}"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })

                val metaText = buildString {
                    if (saved != null && saved.positionMs > 10000L) {
                        append("↺ Zapisano: ${saved.positionMs / 60000L} min  •  ")
                    }
                    append(ep.pubDate.ifBlank { "Odcinek #${idx + 1}" })
                    if (ep.durationLabel.isNotBlank()) append("  •  ${ep.durationLabel}")
                }
                row.addView(TextView(this@MainActivity).apply {
                    text = metaText
                    setTextColor(Color.parseColor(preset.accentHex))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                    typeface = Typeface.MONOSPACE
                    setPadding(0, dp(4), 0, 0)
                })

                epListContainer.addView(row)
            }
        }
    }

    private fun closePodcastChannelAnimated() {
        openChannelPodcast = null
        overlayScrubProgress = null
        overlayTimeLabel = null
        channelOverlayHost.animate()
            .alpha(0f)
            .translationY(dp(24).toFloat())
            .setDuration(180L)
            .withEndAction {
                channelOverlayHost.visibility = View.GONE
                channelOverlayHost.removeAllViews()
            }
            .start()
    }

    private fun refreshSpinnerUi() {
        headerFreqText.text = "OFF-WORLD LINK // LIVE  •  ${RadioCommander.frequencyTag}"
        speakerMuteBtn.text = if (RadioCommander.ttsMuted) "🔇" else "🔊"

        noirSwitchView.checked = RadioCommander.guardEnabled
        noirStatusSub.text = RadioCommander.guardStatusText
        noirStatusSub.setTextColor(
            if (RadioCommander.guardEnabled) Color.parseColor("#FF8A00") else Color.parseColor("#94A3B8")
        )

        val busy = JoiAssistant.isBusyListeningOrSpeaking
        waveView.listeningVoice = busy
        waveView.activeAudio = RadioCommander.isPlaying

        vkStateLabel.text = when {
            busy -> "NASŁUCH // AKTYWNY"
            RadioCommander.isPlaying -> "TRANSMISJA // ON-AIR"
            else -> "GOTOWY • OFFLINE PL"
        }
        vkStateLabel.setTextColor(
            if (busy) Color.parseColor("#FF8A00") else Color.parseColor("#00DCEB")
        )

        terminalPromptText.text = "${RadioCommander.channelTitle}  —  ${RadioCommander.statusDetail}"

        val shortChannel = RadioCommander.channelTitle.take(16)
        playBarBtn.text = if (RadioCommander.isPlaying) "⏸ $shortChannel" else "▶ $shortChannel"
        playBarBtn.background = if (RadioCommander.isPlaying) {
            ripplePanel("#CC2E1A08", "#CC180D04", "#FF8A00", radiusDp = 14, strokeDp = 1.4f)
        } else {
            ripplePanel("#CC171C24", "#CC0E1117", "#475569", radiusDp = 14, strokeDp = 1.1f)
        }

        gainSlider.progress = RadioCommander.userGain
        gainPctText.text = "${(RadioCommander.userGain * 100f).roundToInt()}%"

        cardMap.forEach { (key, card) ->
            val isActive = key == RadioCommander.activeId
            val isPod = key.startsWith("P:")
            card.background = when {
                isActive && isPod -> ripplePanel("#CC132630", "#CC0A151C", "#00DCEB", rippleHex = "#3300DCEB", radiusDp = 16, strokeDp = 1.8f)
                isActive -> ripplePanel("#CC291809", "#CC140C05", "#FF8A00", rippleHex = "#33FF8A00", radiusDp = 16, strokeDp = 1.8f)
                isPod -> ripplePanel("#CC121822", "#CC0A0E15", "#2D3846", rippleHex = "#3300DCEB", radiusDp = 16, strokeDp = 1.0f)
                else -> ripplePanel("#CC131720", "#CC0B0E14", "#2E3744", rippleHex = "#33FF8A00", radiusDp = 16, strokeDp = 1.0f)
            }
        }

        rebuildContinueSectionIfNeeded()
    }

    private fun updateLiveProgressUi(posMs: Long, durMs: Long) {
        val lbl = overlayTimeLabel ?: return
        val bar = overlayScrubProgress ?: return
        lbl.text = "${formatTimeMmSs(posMs)} / ${if (durMs > 0L) formatTimeMmSs(durMs) else "--:--"}"
        if (durMs > 0L) {
            val parentW = ((bar.parent as? View)?.width ?: overlayScrubTrackWidth).coerceAtLeast(0)
            val targetW = ((posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) * parentW).roundToInt()
            val lp = bar.layoutParams
            if (lp.width != targetW) {
                lp.width = targetW
                bar.layoutParams = lp
            }
        }
    }

    private fun formatTimeMmSs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hrs = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hrs > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    private fun sectionHeader(title: String, colorHex: String): TextView {
        return TextView(this).apply {
            text = title
            setTextColor(Color.parseColor(colorHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
    }

    private fun animateTileTap(view: View) {
        view.scaleX = 0.96f
        view.scaleY = 0.96f
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(190L)
            .setInterpolator(OvershootInterpolator(1.6f))
            .start()
    }

    private fun submitTypedCommand() {
        val text = commandEdit.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) return
        commandEdit.setText("")
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(commandEdit.windowToken, 0)
        }
        RadioCommander.processVoiceCommand(text)
    }

    private fun startInteractiveVoiceListen() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_PERM_MIC)
            return
        }
        JoiAssistant.triggerInteractiveListen(this) { partial ->
            runOnUiThread {
                terminalPromptText.text = "🎙️ „$partial”"
            }
        }
    }

    private fun toggleBackgroundGuard() {
        if (RadioCommander.guardEnabled) {
            stopService(Intent(this, VoiceGuardService::class.java))
            return
        }

        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERM_GUARD)
            return
        }

        startVoiceGuardServiceCompat()
    }

    private fun startVoiceGuardServiceCompat() {
        val svcIntent = Intent(this, VoiceGuardService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(this, svcIntent)
        } else {
            startService(svcIntent)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_PERM_MIC -> if (micGranted) startInteractiveVoiceListen()
            REQ_PERM_GUARD -> if (micGranted) startVoiceGuardServiceCompat()
        }
    }

    private fun checkVoiceIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            val query = intent.getStringExtra(SearchManager.QUERY)?.trim().orEmpty()
            intent.action = null
            if (query.isNotBlank()) {
                JoiAssistant.handleTypedCommand(this, query, allowVoiceReply = false)
            } else {
                RadioCommander.playRadioPreset(Catalog.radios.first(), speakConfirm = false)
            }
        }
    }
}
