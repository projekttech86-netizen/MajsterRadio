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

        refreshSpinnerUi()
        checkVoiceIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        checkVoiceIntent(intent)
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
            setTextColor(
                
