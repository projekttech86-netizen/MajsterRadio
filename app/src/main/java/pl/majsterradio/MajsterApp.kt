package pl.majsterradio

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@SuppressLint("ClickableViewAccessibility")
class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var activeBottomTab = 1
    private var openChannelPodcast: PodcastPreset? = null

    private lateinit var mainContentScroll: ScrollView
    private lateinit var mainDeckContainer: LinearLayout
    private lateinit var channelOverlayHost: FrameLayout

    private lateinit var headerFreqText: TextView
    private lateinit var apiKeyBtn: TextView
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
        window.navigationBarColor = Color.parseColor("#08090C")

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

        RadioCommander.onStateChanged = { refreshSpinnerUi() }
        RadioCommander.onProgressTick = { posMs, durMs -> updateLiveProgressUi(posMs, durMs) }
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
        rootFrame.addView(
            K2049BackdropView(this),
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val screenVertical = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }

        val leftBrandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleLine.addView(View(this).apply {
            background = roundedPanel("#FF9E00", "#FF6D00", "#FFB74D", radiusDp = 8)
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(13)).apply { setMargins(0, 0, dp(8), 0) }
        })
        titleLine.addView(TextView(this).apply {
            text = "K-2049 "
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.06f
        })
        titleLine.addView(TextView(this).apply {
            text = "// "
            setTextColor(Color.parseColor("#FF7A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        })
        titleLine.addView(TextView(this).apply {
            text = "AUDIO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        })
        leftBrandCol.addView(titleLine)

        leftBrandCol.addView(TextView(this).apply {
            text = "SPINNER"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(15), 0, 0, dp(4))
        })

        headerFreqText = TextView(this).apply {
            text = "OFF-WORLD LINK // JOI HOLOGRAM • 98.4 MHZ"
            setTextColor(Color.parseColor("#00DCEB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.10f
            setPadding(dp(2), 0, 0, 0)
        }
        leftBrandCol.addView(headerFreqText)
        topBar.addView(leftBrandCol)

        apiKeyBtn = TextView(this).apply {
            text = "🔑"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = ripplePanel("#151920", "#0E1117", "#6600DCEB", radiusDp = 16)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(46)).apply { setMargins(dp(4), 0, dp(4), 0) }
            setOnClickListener { showGroqKeyDialog() }
        }
        topBar.addView(apiKeyBtn)

        speakerMuteBtn = TextView(this).apply {
            text = "🔊"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = ripplePanel("#151920", "#0E1117", "#66FF8A00", radiusDp = 16)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(46)).apply { setMargins(dp(2), 0, dp(8), 0) }
            setOnClickListener {
                RadioCommander.ttsMuted = !RadioCommander.ttsMuted
                refreshSpinnerUi()
            }
        }
        topBar.addView(speakerMuteBtn)

        val noirBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(8), dp(10), dp(8))
            background = ripplePanel("#15181F", "#0D1015", "#77B85D00", radiusDp = 14)
            setOnClickListener { toggleBackgroundGuard() }
        }
        val noirTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(8), 0)
        }
        noirTextCol.addView(TextView(this).apply {
            text = "TRYB BUDOWA\n/ JOI TŁO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            letterSpacing = 0.05f
        })
        noirStatusSub = TextView(this).apply {
            text = "WYŁ. • ZGAŚ EKRAN"
            setTextColor(Color.parseColor("#8A99AD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(2), 0, 0)
        }
        noirTextCol.addView(noirStatusSub)
        noirBox.addView(noirTextCol)

        noirSwitchView = NoirSwitchPillView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(24))
        }
        noirBox.addView(noirSwitchView)
        topBar.addView(noirBox)

        screenVertical.addView(topBar)
        screenVertical.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#1D242E"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        })

        val middleFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        mainContentScroll = ScrollView(this).apply { isFillViewport = true }
        mainDeckContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(22))
        }

        terminalSectionWrap = buildVoightKampffCard()
        mainDeckContainer.addView(terminalSectionWrap)

        continueSectionWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        mainDeckContainer.addView(continueSectionWrap)

        radiosSectionWrap = buildRadiosGridSection()
        mainDeckContainer.addView(radiosSectionWrap)

        podcastsSectionWrap = buildPodcastsGridSection()
        mainDeckContainer.addView(podcastsSectionWrap)

        mainContentScroll.addView(mainDeckContainer)
        middleFrame.addView(mainContentScroll)

        channelOverlayHost = FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        middleFrame.addView(channelOverlayHost)

        screenVertical.addView(middleFrame)
        screenVertical.addView(buildBottomDock())

        rootFrame.addView(screenVertical)
        setContentView(rootFrame)
    }

    private fun buildVoightKampffCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(15), dp(16), dp(16))
        background = roundedPanel("#14171E", "#0D1016", "#55B85D00", radiusDp = 18, strokeDp = 1.2f)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, 0, dp(16)) }

        val topHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topHeader.addView(TextView(context).apply {
            text = "VOIGHT-KAMPFF // HOLOGRAM JOI"
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        vkStateLabel = TextView(context).apply {
            text = "STANDBY"
            setTextColor(Color.parseColor("#788596"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.08f
        }
        topHeader.addView(vkStateLabel)
        addView(topHeader)

        waveView = VoightKampffWaveView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(88)).apply {
                setMargins(0, dp(12), 0, dp(12))
            }
            setOnClickListener { startQuickVoiceCommand() }
            setOnLongClickListener {
                showGroqKeyDialog()
                true
            }
        }
        addView(waveView)

        terminalPromptText = TextView(context).apply {
            text = "Joi K-2049 gotowa. Powiedz np. „Włącz Radio Eska”, „Astrofaza” lub „Głośność na osiemdziesiąt procent”."
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(0f, 1.18f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(14))
        }
        addView(terminalPromptText)

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val mowBtn = TextView(context).apply {
            text = "🎙️ MÓW"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = ripplePanel("#29180B", "#1A1008", "#CCFF8A00", radiusDp = 12, strokeDp = 1.3f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, dp(10), 0) }
            setOnClickListener { startQuickVoiceCommand() }
            setOnLongClickListener {
                showGroqKeyDialog()
                true
            }
        }
        inputRow.addView(mowBtn)

        commandEdit = EditText(context).apply {
            hint = "„Napisz do Joi: stacja, podcast, głośność...”"
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(14), dp(11), dp(12), dp(11))
            background = roundedPanel("#0A0D12", "#080A0E", "#77CBD5E1", radiusDp = 12, strokeDp = 1.0f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { v, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    val typed = v.text.toString().trim()
                    if (typed.isNotBlank()) {
                        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                        imm.hideSoftInputFromWindow(v.windowToken, 0)
                        if (JoiAssistant.hasApiKey(this@MainActivity)) {
                            JoiAssistant.handleTypedCommand(this@MainActivity, typed)
                        } else {
                            RadioCommander.processVoiceCommand(typed)
                        }
                    }
                    true
                } else false
            }
        }
        inputRow.addView(commandEdit)
        addView(inputRow)
    }

    private fun buildRadiosGridSection(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(makeSpinnerSectionTitle("WSZYSTKIE STACJE FM // POLSKA"))

        Catalog.radios.chunked(2).forEach { pair ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 2f
            }
            pair.forEachIndexed { idx, radio ->
                val id = "R:${radio.name}"
                val card = makeMediaCard(
                    badgeView = BrandBadgeView(
                        context, radio.badgeStyle, radio.code, "FM",
                        radio.badgeBgHex, radio.badgeBgHex, radio.badgeFgHex
                    ),
                    title = radio.name,
                    sub = radio.subtitle,
                    subColorHex = radio.subtitleHex,
                    isLeft = idx == 0,
                    fullWidth = pair.size == 1
                ) { v ->
                    animateCardPress(v)
                    RadioCommander.playRadioPreset(radio)
                }
                cardMap[id] = card
                row.addView(card)
            }
            addView(row)
        }
    }

    private fun buildPodcastsGridSection(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(8), 0, 0)
        addView(makeSpinnerSectionTitle("PODCASTY // KOSMOS, NAUKA & ŚWIAT"))

        Catalog.podcasts.chunked(2).forEach { pair ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 2f
            }
            pair.forEachIndexed { idx, pod ->
                val id = "P:${pod.name}"
                val card = makeMediaCard(
                    badgeView = BrandBadgeView(
                        context, "BOX", pod.topLine, pod.botLine,
                        pod.badgeBgStart, pod.badgeBgEnd, pod.accentHex
                    ),
                    title = pod.name,
                    sub = pod.subtitle,
                    subColorHex = pod.accentHex,
                    isLeft = idx == 0,
                    fullWidth = pair.size == 1
                ) { v ->
                    animateCardPress(v)
                    openPodcastChannelAnimated(pod)
                }
                cardMap[id] = card
                row.addView(card)
            }
            addView(row)
        }
    }

    private fun rebuildContinueListeningSection() {
        continueSectionWrap.removeAllViews()
        val history = PodcastHistoryStore.getAll(this).take(3)
        if (history.isEmpty() || activeBottomTab == 1) {
            continueSectionWrap.visibility = View.GONE
            return
        }
        continueSectionWrap.visibility = View.VISIBLE
        continueSectionWrap.addView(makeSpinnerSectionTitle("OSTATNIO SŁUCHANE // DOKOŃCZ ODCINEK"))

        history.forEach { saved ->
            val pct = if (saved.durationMs > 0L) {
                ((saved.positionMs.toDouble() / saved.durationMs.toDouble()) * 100.0).roundToInt().coerceIn(2, 100)
            } else 18
            val minPos = (saved.positionMs / 60000L).coerceAtLeast(1L)
            val minDur = if (saved.durationMs > 0L) " / ${saved.durationMs / 60000L} MIN" else ""

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = ripplePanel("#141922", "#0D1118", "#55FF8A00", radiusDp = 16)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(4), 0, dp(6)) }
                setOnClickListener {
                    animateCardPress(this)
                    RadioCommander.resumeSavedPodcast(saved)
                }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this).apply {
                text = "▶ WZNÓW • ${saved.podcastName.uppercase(Locale("pl", "PL"))}"
                setTextColor(Color.parseColor(saved.accentHex))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                letterSpacing = 0.08f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            topRow.addView(TextView(this).apply {
                text = "${minPos} MIN$minDur ($pct%)"
                setTextColor(Color.parseColor("#FF8A00"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
            })
            card.addView(topRow)

            card.addView(TextView(this).apply {
                text = saved.episodeTitle
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, dp(8))
            })

            val barTrack = FrameLayout(this).apply {
                background = roundedPanel("#202733", "#1A202B", "#00000000", radiusDp = 6)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6))
            }
            val barFill = View(this).apply {
                background = roundedPanel("#FF9E00", "#FF6D00", "#00000000", radiusDp = 6)
                layoutParams = FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT)
            }
            barTrack.post {
                val targetW = (barTrack.width * (pct / 100f)).roundToInt().coerceAtLeast(dp(8))
                barFill.layoutParams = FrameLayout.LayoutParams(targetW, FrameLayout.LayoutParams.MATCH_PARENT)
            }
            barTrack.addView(barFill)
            card.addView(barTrack)
            continueSectionWrap.addView(card)
        }
    }

    private fun makeSpinnerSectionTitle(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(2), dp(6), dp(4), dp(8))

        addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.16f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(View(context).apply {
            background = roundedPanel("#B85D00", "#804000", "#00000000", radiusDp = 6)
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7))
        })
    }

    private fun makeMediaCard(
        badgeView: View,
        title: String,
        sub: String,
        subColorHex: String,
        isLeft: Boolean,
        fullWidth: Boolean,
        onClick: (View) -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(11), dp(11), dp(11), dp(11))
        background = ripplePanel("#131820", "#0E1218", "#26303D", radiusDp = 18, strokeDp = 1.1f)
        layoutParams = LinearLayout.LayoutParams(0, dp(80), if (fullWidth) 2f else 1f).apply {
            val l = if (isLeft || fullWidth) 0 else dp(5)
            val r = if (!isLeft || fullWidth) 0 else dp(5)
            setMargins(l, dp(5), r, dp(5))
        }

        badgeView.layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { setMargins(0, 0, dp(11), 0) }
        addView(badgeView)

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        textCol.addView(TextView(context).apply {
            text = sub
            setTextColor(Color.parseColor(subColorHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.05f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        })
        addView(textCol)
        setOnClickListener { onClick(this) }
    }

    private fun openPodcastChannelAnimated(preset: PodcastPreset) {
        openChannelPodcast = preset
        channelOverlayHost.removeAllViews()
        channelOverlayHost.visibility = View.VISIBLE

        mainContentScroll.animate()
            .scaleX(0.93f)
            .scaleY(0.93f)
            .alpha(0.18f)
            .setDuration(260)
            .setInterpolator(DecelerateInterpolator())
            .start()

        val accent = Color.parseColor(preset.accentHex)

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = roundedPanel("#121720", "#0A0D13", preset.accentHex, radiusDp = 22, strokeDp = 1.4f)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply { setMargins(dp(10), dp(8), dp(10), dp(8)) }
            translationY = dp(90).toFloat()
            alpha = 0f
            scaleX = 0.96f
            scaleY = 0.96f
        }

        val topNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        topNav.addView(TextView(this).apply {
            text = "← WRÓĆ"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = ripplePanel("#1B222E", "#121720", "#455A64", radiusDp = 12)
            setOnClickListener { closePodcastChannelAnimated() }
        })
        topNav.addView(TextView(this).apply {
            text = "TERMINAL KANAŁU // RSS ARCHIVE"
            gravity = Gravity.END
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.10f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        sheet.addView(topNav)

        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedPanel("#171E2A", "#10151E", "#2E3A4B", radiusDp = 16)
        }
        heroRow.addView(
            BrandBadgeView(this, "BOX", preset.topLine, preset.botLine, preset.badgeBgStart, preset.badgeBgEnd, preset.accentHex).apply {
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { setMargins(0, 0, dp(14), 0) }
            }
        )
        val heroMeta = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        heroMeta.addView(TextView(this).apply {
            text = preset.name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        })
        heroMeta.addView(TextView(this).apply {
            text = preset.subtitle
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(3), 0, dp(8))
        })
        heroMeta.addView(TextView(this).apply {
            text = "▶ ODTWÓRZ NAJNOWSZY"
            setTextColor(Color.parseColor("#08090C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = ripplePanel(preset.accentHex, preset.accentHex, "#FFFFFF", radiusDp = 10)
            setOnClickListener { RadioCommander.playPodcastLatest(preset) }
        })
        heroRow.addView(heroMeta)
        sheet.addView(heroRow)

        val scrubBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedPanel("#10141C", "#0B0E14", "#263140", radiusDp = 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, dp(10)) }
        }
        val scrubTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scrubTop.addView(TextView(this).apply {
            text = "⏪ -30s"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = ripplePanel("#1B222E", "#131822", "#374151", radiusDp = 8)
            setOnClickListener { RadioCommander.seekRelativeMs(-30000L) }
        })

        overlayTimeLabel = TextView(this).apply {
            text = "SUWAK ODCINKA • DOTKNIJ PASKA ABY PRZEWINĄĆ"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        scrubTop.addView(overlayTimeLabel)

        scrubTop.addView(TextView(this).apply {
            text = "+30s ⏩"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = ripplePanel("#1B222E", "#131822", "#374151", radiusDp = 8)
            setOnClickListener { RadioCommander.seekRelativeMs(30000L) }
        })
        scrubBox.addView(scrubTop)

        val scrubTrack = FrameLayout(this).apply {
            background = roundedPanel("#222936", "#1A202C", "#00000000", radiusDp = 6)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)).apply {
                setMargins(0, dp(8), 0, 0)
            }
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_DOWN || ev.action == MotionEvent.ACTION_MOVE) {
                    val f = (ev.x / v.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    RadioCommander.seekToFraction(f)
                    true
                } else false
            }
        }
        overlayScrubProgress = View(this).apply {
            background = roundedPanel("#FF9E00", "#FF6D00", "#00000000", radiusDp = 6)
            layoutParams = FrameLayout.LayoutParams(dp(4), FrameLayout.LayoutParams.MATCH_PARENT)
        }
        scrubTrack.addView(overlayScrubProgress)
        scrubBox.addView(scrubTrack)
        sheet.addView(scrubBox)

        val epScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val epList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        epList.addView(TextView(this).apply {
            text = "⏳ Skanowanie satelitarnego kanału RSS (${preset.name})..."
            setTextColor(Color.parseColor("#00DCEB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(24), dp(8), dp(24))
        })
        epScroll.addView(epList)
        sheet.addView(epScroll)

        channelOverlayHost.addView(sheet)

        sheet.animate()
            .translationY(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(300)
            .setInterpolator(DecelerateInterpolator())
            .start()

        uiScope.launch {
            val episodes = RadioCommander.fetchPodcastEpisodesList(preset)
            if (openChannelPodcast != preset) return@launch
            epList.removeAllViews()

            if (episodes.isEmpty()) {
                epList.addView(TextView(this@MainActivity).apply {
                    text = "⚠️ Nie udało się pobrać listy odcinków RSS. Sprawdź połączenie z siecią."
                    setTextColor(Color.parseColor("#FF6D00"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(dp(10), dp(20), dp(10), dp(20))
                })
                return@launch
            }

            episodes.forEachIndexed { index, ep ->
                val saved = PodcastHistoryStore.getForUrl(this@MainActivity, ep.audioUrl)
                val row = buildEpisodeRow(preset, index, ep, saved)
                row.alpha = 0f
                row.translationX = dp(36).toFloat()
                epList.addView(row)
                row.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setStartDelay((index.coerceAtMost(10) * 38).toLong())
                    .setDuration(240)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }
    }

    private fun buildEpisodeRow(
        preset: PodcastPreset,
        index: Int,
        ep: EpisodeItem,
        saved: SavedProgress?
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(13), dp(12), dp(13), dp(12))
        val hasProgress = saved != null && saved.positionMs > 5000L
        val borderCol = if (hasProgress) "#88FF8A00" else "#242E3D"
        background = ripplePanel("#151B26", "#0F131C", borderCol, radiusDp = 15)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(4), 0, dp(5)) }

        val metaLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val epBadge = if (index == 0) "● PREMIERA // #01" else "ODCINEK // #${(index + 1).toString().padStart(2, '0')}"
        metaLine.addView(TextView(context).apply {
            text = epBadge
            setTextColor(Color.parseColor(if (index == 0) "#FF8A00" else preset.accentHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        val rightInfo = buildString {
            append(ep.pubDate)
            if (ep.durationLabel.isNotBlank()) append(" • ${ep.durationLabel}")
        }
        metaLine.addView(TextView(context).apply {
            text = rightInfo
            setTextColor(Color.parseColor("#788596"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
        })
        addView(metaLine)

        addView(TextView(context).apply {
            text = ep.title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(5), 0, if (hasProgress) dp(8) else 0)
        })

        if (hasProgress && saved != null) {
            val pct = if (saved.durationMs > 0L) {
                ((saved.positionMs.toDouble() / saved.durationMs.toDouble()) * 100.0).roundToInt().coerceIn(3, 100)
            } else 25
            val minSaved = (saved.positionMs / 60000L).coerceAtLeast(1L)

            addView(TextView(context).apply {
                text = "↺ DOKOŃCZ OD ${minSaved} MIN ($pct%)"
                setTextColor(Color.parseColor("#FF8A00"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setPadding(0, 0, 0, dp(5))
            })

            val pTrack = FrameLayout(context).apply {
                background = roundedPanel("#222A38", "#1B222E", "#00000000", radiusDp = 4)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(5))
            }
            val pFill = View(context).apply {
                background = roundedPanel("#FF9E00", "#FF6D00", "#00000000", radiusDp = 4)
                layoutParams = FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT)
            }
            pTrack.post {
                val w = (pTrack.width * (pct / 100f)).roundToInt().coerceAtLeast(dp(8))
                pFill.layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.MATCH_PARENT)
            }
            pTrack.addView(pFill)
            addView(pTrack)
        }

        setOnClickListener {
            animateCardPress(this)
            RadioCommander.playPodcastEpisode(preset, ep, autoResume = true)
        }
    }

    private fun closePodcastChannelAnimated() {
        val child = channelOverlayHost.getChildAt(0)
        openChannelPodcast = null
        overlayScrubProgress = null
        overlayTimeLabel = null

        mainContentScroll.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(240)
            .start()

        rebuildContinueListeningSection()

        if (child != null) {
            child.animate()
                .translationY(dp(90).toFloat())
                .alpha(0f)
                .scaleX(0.95f)
                .scaleY(0.95f)
                .setDuration(220)
                .withEndAction {
                    channelOverlayHost.removeAllViews()
                    channelOverlayHost.visibility = View.GONE
                }
                .start()
        } else {
            channelOverlayHost.visibility = View.GONE
        }
    }

    private fun buildBottomDock(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(8), dp(14), dp(14))
        setBackgroundColor(Color.parseColor("#0A0C10"))

        val playerConsole = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = roundedPanel("#15181F", "#0E1117", "#66B85D00", radiusDp = 16, strokeDp = 1.1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(10)) }
        }

        playBarBtn = TextView(context).apply {
            text = "▶ PLAY"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = ripplePanel("#3A200C", "#241307", "#DDFF8A00", radiusDp = 11, strokeDp = 1.3f)
            setOnClickListener { RadioCommander.togglePlayPause() }
        }
        playerConsole.addView(playBarBtn)

        playerConsole.addView(TextView(context).apply {
            text = "GAIN"
            setTextColor(Color.parseColor("#788596"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), 0, dp(2), 0)
        })

        gainSlider = GainSliderView(context).apply {
            progress = RadioCommander.userGain
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
            onGainChanged = { g ->
                RadioCommander.setGain(g)
                gainPctText.text = "${(g * 100).roundToInt()}%"
            }
        }
        playerConsole.addView(gainSlider)

        gainPctText = TextView(context).apply {
            text = "${(RadioCommander.userGain * 100).roundToInt()}%"
            setTextColor(Color.parseColor("#FF8A00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(2), 0, dp(8), 0)
        }
        playerConsole.addView(gainPctText)

        val hubBtn = TextView(context).apply {
            text = "⌂ HUB"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = ripplePanel("#1B2029", "#12161D", "#3B4656", radiusDp = 10)
            setOnClickListener {
                if (openChannelPodcast != null) closePodcastChannelAnimated()
                switchBottomModeAnimated(0, showAllHub = true)
            }
        }
        playerConsole.addView(hubBtn)
        addView(playerConsole)

        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }

        navBtnTerminal = makeBottomNavPill("TERMINAL AI", 0) {
            if (openChannelPodcast != null) closePodcastChannelAnimated()
            switchBottomModeAnimated(0, showAllHub = false)
        }
        navBtnRadios = makeBottomNavPill("STACJE FM", 1) {
            if (openChannelPodcast != null) closePodcastChannelAnimated()
            switchBottomModeAnimated(1, showAllHub = false)
        }
        navBtnPodcasts = makeBottomNavPill("PODCASTY", 2) {
            if (openChannelPodcast != null) closePodcastChannelAnimated()
            switchBottomModeAnimated(2, showAllHub = false)
        }

        navRow.addView(navBtnTerminal)
        navRow.addView(navBtnRadios)
        navRow.addView(navBtnPodcasts)
        addView(navRow)
    }

    private fun makeBottomNavPill(title: String, pos: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = title
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        letterSpacing = 0.06f
        setPadding(dp(6), dp(12), dp(6), dp(12))
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            val l = if (pos == 0) 0 else dp(4)
            val r = if (pos == 2) 0 else dp(4)
            setMargins(l, 0, r, 0)
        }
        setOnClickListener { onClick() }
    }

    private fun switchBottomModeAnimated(tabIndex: Int, showAllHub: Boolean) {
        activeBottomTab = tabIndex
        mainDeckContainer.animate()
            .alpha(0f)
            .translationY(dp(16).toFloat())
            .setDuration(130)
            .withEndAction {
                if (showAllHub || tabIndex == 0) {
                    terminalSectionWrap.visibility = View.VISIBLE
                    radiosSectionWrap.visibility = View.VISIBLE
                    podcastsSectionWrap.visibility = View.VISIBLE
                } else if (tabIndex == 1) {
                    terminalSectionWrap.visibility = View.VISIBLE
                    radiosSectionWrap.visibility = View.VISIBLE
                    podcastsSectionWrap.visibility = View.GONE
                } else {
                    terminalSectionWrap.visibility = View.VISIBLE
                    radiosSectionWrap.visibility = View.GONE
                    podcastsSectionWrap.visibility = View.VISIBLE
                }
                rebuildContinueListeningSection()
                refreshBottomNavPills()
                mainContentScroll.smoothScrollTo(0, 0)

                mainDeckContainer.translationY = dp(-14).toFloat()
                mainDeckContainer.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(240)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
            .start()
    }

    private fun refreshBottomNavPills() {
        val pills = listOf(navBtnTerminal, navBtnRadios, navBtnPodcasts)
        pills.forEachIndexed { idx, tv ->
            val selected = idx == activeBottomTab
            if (selected) {
                tv.setTextColor(Color.WHITE)
                tv.background = ripplePanel("#2C190A", "#1C1007", "#EEFF8A00", radiusDp = 12, strokeDp = 1.4f)
            } else {
                tv.setTextColor(Color.parseColor("#8A99AD"))
                tv.background = ripplePanel("#12161D", "#0D1016", "#252E3A", radiusDp = 12, strokeDp = 1.0f)
            }
        }
    }

    private fun animateCardPress(v: View) {
        v.animate()
            .scaleX(0.95f)
            .scaleY(0.95f)
            .setDuration(80)
            .withEndAction {
                v.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setInterpolator(OvershootInterpolator(2.0f))
                    .setDuration(180)
                    .start()
            }
            .start()
    }

    private fun updateLiveProgressUi(posMs: Long, durMs: Long) {
        val bar = overlayScrubProgress
        val lbl = overlayTimeLabel
        if (bar != null && lbl != null && RadioCommander.isCurrentPodcastPlaying() && durMs > 0L) {
            val parentW = (bar.parent as? View)?.width ?: 0
            if (parentW > 0) {
                val frac = (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f)
                bar.layoutParams = FrameLayout.LayoutParams(
                    (parentW * frac).roundToInt().coerceAtLeast(dp(6)),
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val pMin = posMs / 60000L
            val pSec = (posMs / 1000L) % 60L
            val dMin = durMs / 60000L
            lbl.text = String.format(Locale.US, "CZAS ODCINKA: %02d:%02d / %d MIN", pMin, pSec, dMin)
        }
    }

    private fun refreshSpinnerUi() {
        headerFreqText.text = "OFF-WORLD LINK // JOI • ${RadioCommander.frequencyTag}"
        speakerMuteBtn.text = if (RadioCommander.ttsMuted) "🔇" else "🔊"

        val hasKey = JoiAssistant.hasApiKey(this)
        apiKeyBtn.background = ripplePanel(
            "#151920",
            "#0E1117",
            if (hasKey) "#AA00DCEB" else "#CCFF6D00",
            radiusDp = 16
        )

        noirSwitchView.checked = RadioCommander.guardEnabled
        noirStatusSub.text = RadioCommander.guardStatusText
        noirStatusSub.setTextColor(Color.parseColor(if (RadioCommander.guardEnabled) "#FF8A00" else "#8A99AD"))

        val joiActive = JoiAssistant.isBusyListeningOrSpeaking
        waveView.activeAudio = RadioCommander.isPlaying
        waveView.listeningVoice = joiActive || RadioCommander.guardEnabled

        vkStateLabel.text = when {
            joiActive -> "JOI AKTYWNA"
            RadioCommander.isPlaying -> "TRANSMISJA"
            RadioCommander.guardEnabled -> "JOI CZUWA"
            else -> "STANDBY"
        }
        vkStateLabel.setTextColor(Color.parseColor(if (RadioCommander.isPlaying || joiActive) "#00DCEB" else "#788596"))

        terminalPromptText.text = "${RadioCommander.channelTitle} — ${RadioCommander.statusDetail}"
        playBarBtn.text = if (RadioCommander.isPlaying) "⏸ PAUZA" else "▶ PLAY"

        gainSlider.progress = RadioCommander.userGain
        gainPctText.text = "${(RadioCommander.userGain * 100).roundToInt()}%"

        cardMap.forEach { (id, card) ->
            val selected = id == RadioCommander.activeId
            card.background = if (selected) {
                ripplePanel("#1D2330", "#131722", "#EEFF8A00", radiusDp = 18, strokeDp = 1.6f)
            } else {
                ripplePanel("#131820", "#0E1218", "#26303D", radiusDp = 18, strokeDp = 1.1f)
            }
        }

        rebuildContinueListeningSection()
        refreshBottomNavPills()
    }

    private fun toggleBackgroundGuard() {
        if (RadioCommander.guardEnabled) {
            stopService(Intent(this, VoiceGuardService::class.java))
            return
        }
        if (!JoiAssistant.hasApiKey(this)) {
            showGroqKeyDialog()
            return
        }
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed.add("android.permission.POST_NOTIFICATIONS")
        val missing = needed.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 202)
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, VoiceGuardService::class.java))
    }

    private fun startQuickVoiceCommand() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            return
        }
        if (!JoiAssistant.hasApiKey(this)) {
            showGroqKeyDialog()
            return
        }
        JoiAssistant.triggerInteractiveListen(this) { spoken ->
            runOnUiThread {
                if (spoken.isNotBlank()) {
                    commandEdit.setText("„$spoken”")
                }
            }
        }
    }

    private fun showGroqKeyDialog() {
        val input = EditText(this).apply {
            hint = "gsk_..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(JoiAssistant.getApiKey(this@MainActivity))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        AlertDialog.Builder(this)
            .setTitle("ŁĄCZE K-2049 // PRYWATNY KLUCZ GROQ")
            .setMessage("Wklej swój darmowy klucz z console.groq.com. Klucz zapisuje się wyłącznie lokalnie w pamięci Twojego telefonu:")
            .setView(input)
            .setPositiveButton("ZAPISZ") { _, _ ->
                JoiAssistant.saveApiKey(this, input.text.toString())
                refreshSpinnerUi()
                Toast.makeText(this, "Klucz łączności Joi zapisany prywatnie w telefonie", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("WYCZYŚĆ") { _, _ ->
                JoiAssistant.saveApiKey(this, "")
                refreshSpinnerUi()
            }
            .setNegativeButton("ANULUJ", null)
            .show()
    }

    override fun onRequestPermissionsResult(reqCode: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(reqCode, perms, res)
        val audioOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (reqCode == 101 && audioOk) startQuickVoiceCommand()
        if (reqCode == 202 && audioOk) {
            ContextCompat.startForegroundService(this, Intent(this, VoiceGuardService::class.java))
        }
    }

    private fun checkVoiceIntent(intent: Intent?) {
        if (intent?.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            val query = intent.getStringExtra(SearchManager.QUERY).orEmpty()
            if (query.isNotBlank()) {
                if (JoiAssistant.hasApiKey(this)) {
                    JoiAssistant.handleTypedCommand(this, query)
                } else {
                    RadioCommander.processVoiceCommand(query)
                }
            } else {
                RadioCommander.playRadioPreset(Catalog.radios[0])
            }
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        if (RadioCommander.onStateChanged != null) RadioCommander.onStateChanged = null
        if (RadioCommander.onProgressTick != null) RadioCommander.onProgressTick = null
        super.onDestroy()
    }
}
