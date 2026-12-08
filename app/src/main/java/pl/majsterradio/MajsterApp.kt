package pl.majsterradio

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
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
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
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
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

class MajsterApp : Application() {
    override fun onCreate() {
        super.onCreate()
        RadioCommander.init(this)
        JoiAssistant.init(this)
    }
}

private fun normPl(input: String): String {
    if (input.isBlank()) return ""
    val replaced = input.lowercase(Locale.ROOT)
        .replace('ł', 'l')
        .replace('ą', 'a')
        .replace('ć', 'c')
        .replace('ę', 'e')
        .replace('ń', 'n')
        .replace('ó', 'o')
        .replace('ś', 's')
        .replace('ź', 'z')
        .replace('ż', 'z')
    val decomposed = Normalizer.normalize(replaced, Normalizer.Form.NFD)
    return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

private object K2049Palette {
    val BG_DEEP: Int = Color.parseColor("#070A0F")
    val BG_PANEL: Int = Color.parseColor("#0E1520")
    val BG_CARD: Int = Color.parseColor("#121C2B")
    val BG_CARD_ACTIVE: Int = Color.parseColor("#19293F")
    val BORDER_DIM: Int = Color.parseColor("#22344A")
    val CYAN: Int = Color.parseColor("#00E5FF")
    val AMBER: Int = Color.parseColor("#FFB347")
    val GOLD_STAR: Int = Color.parseColor("#FFC83D")
    val TEXT_PRIMARY: Int = Color.parseColor("#EAF4FF")
    val TEXT_SECONDARY: Int = Color.parseColor("#8CA5C2")
    val TEXT_MUTED: Int = Color.parseColor("#546B85")
}

private fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

private fun k2049Box(fillColor: Int, strokeColor: Int, cornerDp: Float, ctx: Context, strokeDp: Int = 1): GradientDrawable {
    return GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = cornerDp * ctx.resources.displayMetrics.density
        setColor(fillColor)
        setStroke(ctx.dp(strokeDp).coerceAtLeast(1), strokeColor)
    }
}

private object K2049NoirSynth {
    @Volatile
    var isActive: Boolean = false
        private set
    private var worker: Thread? = null

    fun toggle(): Boolean {
        if (isActive) {
            isActive = false
            worker?.interrupt()
            worker = null
            return false
        }
        isActive = true
        val t = Thread {
            var track: AudioTrack? = null
            try {
                val sr = 22050
                val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.setVolume(0.16f)
                track.play()
                val buf = ShortArray(2048)
                val rnd = Random()
                var lastL = 0f
                var lastR = 0f
                while (isActive && !Thread.currentThread().isInterrupted) {
                    var i = 0
                    while (i < buf.size) {
                        val wL = (rnd.nextFloat() * 2f - 1f)
                        val wR = (rnd.nextFloat() * 2f - 1f)
                        lastL = (lastL + 0.05f * (wL - lastL))
                        lastR = (lastR + 0.05f * (wR - lastR))
                        buf.set(i, (lastL * 9500f).toInt().coerceIn(-32000, 32000).toShort())
                        buf.set(i + 1, (lastR * 9500f).toInt().coerceIn(-32000, 32000).toShort())
                        i += 2
                    }
                    track.write(buf, 0, buf.size)
                }
            } catch (_: Throwable) {
            } finally {
                try { track?.stop() } catch (_: Throwable) {}
                try { track?.release() } catch (_: Throwable) {}
            }
        }
        t.isDaemon = true
        worker = t
        t.start()
        return true
    }
}

private data class K2049PodCat(
    val id: String,
    val title: String,
    val subtitle: String,
    val queries: List<String>,
    val bannedWords: List<String> = emptyList()
)

private object K2049CatalogNet {
    val podcastCategories: List<K2049PodCat> = listOf(
        K2049PodCat("NEWS", "Świat i Polityka", "Geopolityka, raporty i wydarzenia", listOf("raport o stanie świata", "dział zagraniczny", "geopolityka podcast", "polityka insight", "didaskalia")),
        K2049PodCat("TALK", "Rozmowy i Wywiady", "Najciekawsze polskie rozmowy", listOf("przemek górczyk", "żurnalista", "wojewódzki kędzierski", "imponderabilia", "duży w maluchu", "rozmowy polska")),
        K2049PodCat("CRIME", "Kryminał", "Polskie sprawy kryminalne i śledztwa", listOf("kryminatorium", "piąte nie zabijaj", "zagadki kryminalne", "zbrodnia podcast", "true crime polska")),
        K2049PodCat("SCI", "Nauka i Kosmos", "Fizyka, astronomia i nauka", listOf("nauka to lubię", "radio naukowe", "wszechnica", "astronomia podcast", "fizyka kosmos"), bannedWords = listOf("cejrowski", "wróżb", "horoskop")),
        K2049PodCat("HIST", "Historia", "Historia Polski i świata", listOf("historia realna", "podcast historyczny", "ciekawe historie", "wojna historia podcast", "powojnie")),
        K2049PodCat("TECH", "Technologia i AI", "Nowe technologie, IT i nauka przyszłości", listOf("technologia podcast", "sztuczna inteligencja polska", "cyberbezpieczeństwo", "programowanie pl", "99 twarzy ai"), bannedWords = listOf("cejrowski"))
    )

    fun fetchTopPolishRadios(limit: Int = 150): List<RadioPreset> {
        val out = ArrayList<RadioPreset>()
        val seen = HashSet<String>()
        for (r in Catalog.radios) {
            seen.add(normPl(r.name))
            out.add(r)
        }
        val hosts = listOf("de1.api.radio-browser.info", "at1.api.radio-browser.info", "nl1.api.radio-browser.info")
        for (h in hosts) {
            try {
                val url = "https://$h/json/stations/bycountrycodeexact/PL?limit=$limit&order=clickcount&reverse=true&hidebroken=true"
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.5").build()
                RadioCommander.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body?.string().orEmpty()
                    val arr = JSONArray(body)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val name = o.optString("name").trim()
                        val stream = o.optString("url_resolved").ifBlank { o.optString("url") }.trim()
                        if (name.length < 2 || !stream.startsWith("http")) continue
                        val key = normPl(name)
                        if (key.isBlank() || !seen.add(key)) continue
                        val tags = o.optString("tags").split(",").take(2).joinToString(" • ").ifBlank { "Polska stacja online" }
                        val fav = o.optString("favicon").trim()
                        out.add(
                            RadioPreset(
                                code = "rb_$i",
                                name = name,
                                subtitle = tags,
                                directUrls = listOf(stream),
                                artworkUrl = fav
                            )
                        )
                    }
                }
                if (out.size > Catalog.radios.size + 15) break
            } catch (_: Throwable) {}
        }
        return out
    }

    fun fetchTopPolandPodcasts(): List<PodcastPreset> {
        val merged = LinkedHashMap<String, PodcastPreset>()
        for (p in Catalog.podcasts) {
            merged.put(normPl(p.name), p)
        }
        val seedQueries = listOf(
            "podcast polska",
            "przemek górczyk",
            "raport o stanie świata",
            "kryminatorium",
            "radio naukowe",
            "historia realna",
            "dział zagraniczny",
            "podsiadło kotarski"
        )
        for (q in seedQueries) {
            try {
                val res = OnlineCatalogRepository.searchPodcastsOnline(q)
                for (item in res) {
                    val k = normPl(item.name)
                    if (k.isNotBlank() && !merged.containsKey(k)) {
                        merged.put(k, item)
                    } else if (k.isNotBlank()) {
                        val existing = merged.get(k)!!
                        if (existing.artworkUrl.isBlank() && item.artworkUrl.isNotBlank()) {
                            merged.put(k, existing.copy(artworkUrl = item.artworkUrl))
                        }
                    }
                }
            } catch (_: Throwable) {}
            if (merged.size >= 95) break
        }
        return merged.values.toList()
    }

    fun fetchCategoryPodcasts(cat: K2049PodCat): List<PodcastPreset> {
        val merged = LinkedHashMap<String, PodcastPreset>()
        for (q in cat.queries) {
            try {
                val found = OnlineCatalogRepository.searchPodcastsOnline(q)
                for (p in found) {
                    val hay = normPl("${p.name} ${p.subtitle}")
                    if (cat.bannedWords.any { hay.contains(normPl(it)) }) continue
                    val key = normPl(p.name)
                    if (key.isNotBlank() && !merged.containsKey(key)) {
                        merged.put(key, p)
                    }
                }
            } catch (_: Throwable) {}
        }
        return merged.values.toList()
    }
}

private object K2049RecentPodsStore {
    private const val PREF = "k2049_recent_pods"
    private const val KEY_LIST = "items_json"

    fun record(ctx: Context, pod: PodcastPreset, episodeTitle: String = "") {
        try {
            val prefs = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val oldArr = JSONArray(prefs.getString(KEY_LIST, "[]") ?: "[]")
            val nextArr = JSONArray()
            val entry = JSONObject().apply {
                put("code", pod.code)
                put("name", pod.name)
                put("subtitle", pod.subtitle)
                put("art", pod.artworkUrl)
                put("rss", pod.rssUrls.firstOrNull().orEmpty())
                put("ep", episodeTitle)
            }
            nextArr.put(entry)
            val targetKey = normPl(pod.name)
            for (i in 0 until oldArr.length()) {
                val o = oldArr.optJSONObject(i) ?: continue
                if (normPl(o.optString("name")) == targetKey) continue
                nextArr.put(o)
                if (nextArr.length() >= 30) break
            }
            prefs.edit().putString(KEY_LIST, nextArr.toString()).apply()
        } catch (_: Throwable) {}
    }

    fun getLastEpisodeTitle(ctx: Context, podName: String): String {
        try {
            val prefs = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString(KEY_LIST, "[]") ?: "[]")
            val target = normPl(podName)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (normPl(o.optString("name")) == target) return o.optString("ep")
            }
        } catch (_: Throwable) {}
        return ""
    }

    fun getRecent(ctx: Context): List<PodcastPreset> {
        val out = ArrayList<PodcastPreset>()
        try {
            val prefs = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString(KEY_LIST, "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name")
                if (name.isBlank()) continue
                val catalogMatch = Catalog.podcasts.firstOrNull { normPl(it.name) == normPl(name) }
                if (catalogMatch != null) {
                    out.add(catalogMatch)
                } else {
                    val rss = o.optString("rss")
                    out.add(
                        PodcastPreset(
                            code = o.optString("code").ifBlank { normPl(name) },
                            name = name,
                            subtitle = o.optString("subtitle"),
                            rssUrls = if (rss.isNotBlank()) listOf(rss) else emptyList(),
                            artworkUrl = o.optString("art")
                        )
                    )
                }
            }
        } catch (_: Throwable) {}
        return out
    }
}

private object K2049ImageLoader {
    private val pool = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())
    private val cache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun bind(view: ImageView, url: String, placeholderInitial: String, accentHex: String = "#00E5FF") {
        view.tag = url
        if (url.isBlank()) {
            view.setImageBitmap(makeInitialBitmap(placeholderInitial, accentHex))
            return
        }
        val cached = cache.get(url)
        if (cached != null) {
            view.setImageBitmap(cached)
            return
        }
        view.setImageBitmap(makeInitialBitmap(placeholderInitial, accentHex))
        pool.execute {
            try {
                val req = Request.Builder().url(url).header("User-Agent", "MajsterRadio/2.5").build()
                RadioCommander.httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val bytes = resp.body?.bytes() ?: return@use
                    val opts = BitmapFactory.Options().apply { inSampleSize = if (bytes.size > 260_000) 2 else 1 }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@use
                    cache.put(url, bmp)
                    main.post {
                        if (view.tag == url) view.setImageBitmap(bmp)
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun makeInitialBitmap(label: String, accentHex: String): Bitmap {
        val key = "INIT_${label.take(2)}_$accentHex"
        cache.get(key)?.let { return it }
        val size = 120
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.parseColor("#0C141F"))
        val accent = try { Color.parseColor(accentHex) } catch (_: Throwable) { K2049Palette.CYAN }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = accent
            alpha = 150
        }
        c.drawRoundRect(RectF(4f, 4f, size - 4f, size - 4f), 18f, 18f, stroke)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            textSize = 42f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val ch = label.trim().take(2).uppercase(Locale.ROOT).ifBlank { "MR" }
        c.drawText(ch, size / 2f, size / 2f + 15f, tp)
        cache.put(key, bmp)
        return bmp
    }
}

class K2049StarView(context: Context, private val starSizeDp: Int = 28) : View(context) {
    var isFavorite: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = K2049Palette.GOLD_STAR
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = K2049Palette.AMBER
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = K2049Palette.AMBER
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val starPath = Path()

    init {
        val pad = context.dp(8)
        setPadding(pad, pad, pad, pad)
        isClickable = true
        isFocusable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val box = context.dp(starSizeDp + 18)
        setMeasuredDimension(box, box)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val outerR = context.dp(starSizeDp) / 2f
        val innerR = outerR * 0.43f

        starPath.reset()
        for (i in 0 until 10) {
            val angleDeg = -90.0 + i * 36.0
            val rad = Math.toRadians(angleDeg)
            val r = if (i % 2 == 0) outerR else innerR
            val x = (cx + cos(rad) * r).toFloat()
            val y = (cy + sin(rad) * r).toFloat()
            if (i == 0) starPath.moveTo(x, y) else starPath.lineTo(x, y)
        }
        starPath.close()

        outlinePaint.strokeWidth = context.dp(2).toFloat().coerceAtLeast(3.5f)
        if (isFavorite) {
            glowPaint.strokeWidth = context.dp(4).toFloat()
            glowPaint.alpha = 85
            canvas.drawPath(starPath, glowPaint)
            canvas.drawPath(starPath, fillPaint)
            outlinePaint.alpha = 255
            canvas.drawPath(starPath, outlinePaint)
        } else {
            outlinePaint.alpha = 215
            canvas.drawPath(starPath, outlinePaint)
        }
    }
}

class K2049JoiLensView(context: Context) : View(context) {
    var active: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = context.dp(42)
        setMeasuredDimension(s, s)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val rOuter = min(cx, cy) - context.dp(3)
        val mainColor = if (active) K2049Palette.AMBER else K2049Palette.CYAN

        corePaint.color = if (active) Color.parseColor("#33FFB347") else Color.parseColor("#1800E5FF")
        canvas.drawCircle(cx, cy, rOuter, corePaint)

        ringPaint.color = mainColor
        ringPaint.strokeWidth = context.dp(2).toFloat().coerceAtLeast(3f)
        canvas.drawCircle(cx, cy, rOuter, ringPaint)

        ringPaint.strokeWidth = 2f
        ringPaint.alpha = 180
        canvas.drawCircle(cx, cy, rOuter * 0.62f, ringPaint)

        corePaint.color = mainColor
        canvas.drawCircle(cx, cy, if (active) rOuter * 0.34f else rOuter * 0.24f, corePaint)
    }
}

class K2049WaveView(context: Context) : View(context) {
    private var phase = 0f
    private var targetAmp = 0.2f
    private var currentAmp = 0.2f
    private var animating = false
    private val path1 = Path()
    private val path2 = Path()
    private val paint1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = K2049Palette.CYAN
    }
    private val paint2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
        color = K2049Palette.AMBER
        alpha = 180
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!animating) return
            phase += 0.26f
            currentAmp += (targetAmp - currentAmp) * 0.25f
            invalidate()
            postDelayed(this, 32L)
        }
    }

    fun setState(active: Boolean, amplitude: Float) {
        targetAmp = amplitude.coerceIn(0.12f, 1.0f)
        if (active && !animating) {
            animating = true
            post(tick)
        } else if (!active) {
            animating = false
            removeCallbacks(tick)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val midY = h / 2f
        val maxA = (h * 0.42f) * currentAmp
        path1.reset()
        path2.reset()
        var x = 0f
        val step = 8f
        while (x <= w) {
            val norm = x / w
            val env = sin(norm * Math.PI).toFloat()
            val y1 = midY + sin((norm * 16.0 + phase)).toFloat() * maxA * env
            val y2 = midY + cos((norm * 11.0 - phase * 1.3)).toFloat() * (maxA * 0.7f) * env
            if (x == 0f) {
                path1.moveTo(x, y1)
                path2.moveTo(x, y2)
            } else {
                path1.lineTo(x, y1)
                path2.lineTo(x, y2)
            }
            x += step
        }
        canvas.drawPath(path2, paint2)
        canvas.drawPath(path1, paint1)
    }
}

class MainActivity : Activity() {
    private val uiPool = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var isRadioMainTab = true
    private var currentRadioSubTab = "TOP"
    private var currentPodcastSubTab = "TOP"
    private var openedPodcastChannel: PodcastPreset? = null
    private var openedChannelEpisodes: List<EpisodeItem> = emptyList()
    private var currentSearchQuery = ""
    private var currentSpeedUi = 1.0f

    private lateinit var joiLensBtn: K2049JoiLensView
    private lateinit var joiLabelTxt: TextView
    private lateinit var bgGuardBtn: TextView
    private lateinit var noirBtn: TextView

    private lateinit var joiWaveContainer: LinearLayout
    private lateinit var joiWaveView: K2049WaveView
    private lateinit var joiLiveStatusTxt: TextView

    private lateinit var favBannerTxt: TextView
    private lateinit var searchInput: EditText
    private lateinit var searchClearBtn: TextView
    private lateinit var subTabsContainer: LinearLayout
    private lateinit var contentContainer: LinearLayout
    private lateinit var contentScroll: ScrollView

    private lateinit var tabRadioBtn: TextView
    private lateinit var tabPodcastBtn: TextView

    private lateinit var miniPlayerBar: LinearLayout
    private lateinit var miniProgressFill: View
    private lateinit var miniArtView: ImageView
    private lateinit var miniTitleTxt: TextView
    private lateinit var miniSubTxt: TextView
    private lateinit var miniStarView: K2049StarView
    private lateinit var miniPlayBtn: TextView

    private var fullPlayerDialog: Dialog? = null
    private var fullPlayerStar: K2049StarView? = null
    private var fullPlayerPlayBtn: TextView? = null
    private var fullPlayerSeek: SeekBar? = null
    private var fullPlayerTimeTxt: TextView? = null
    private var fullPlayerTitleTxt: TextView? = null
    private var fullPlayerSubTxt: TextView? = null
    private var userDraggingSeek = false

    private var sleepTimerRunnable: Runnable? = null
    private var sleepMinutesSelected = 0
    private var pendingMicAction: String = ""

    private val progressTicker = object : Runnable {
        override fun run() {
            refreshMiniPlayer()
            refreshMiniAndFullPlayerProgress()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val uiBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra("msg")
                ?: intent?.getStringExtra("status")
                ?: intent?.getStringExtra("status_text")
                ?: ""
            mainHandler.post {
                if (status.isNotBlank() && joiWaveContainer.visibility == View.VISIBLE) {
                    joiLiveStatusTxt.text = status
                }
                refreshHeaderStates()
                refreshMiniPlayer()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window.statusBarColor = K2049Palette.BG_DEEP
        window.navigationBarColor = K2049Palette.BG_PANEL

        RadioCommander.init(this)
        JoiAssistant.init(this)

        setContentView(buildRootLayout())

        JoiAssistant.stateChangeListener = { active, amp, label ->
            joiLensBtn.active = active
            joiLabelTxt.text = if (active) "JOI WYŁ" else "JOI"
            joiLabelTxt.setTextColor(if (active) K2049Palette.AMBER else K2049Palette.CYAN)
            if (active) {
                joiWaveContainer.visibility = View.VISIBLE
                joiWaveView.setState(true, amp)
                if (label.isNotBlank()) joiLiveStatusTxt.text = label
            } else {
                joiWaveView.setState(false, 0f)
                joiWaveContainer.visibility = View.GONE
            }
        }

        val filter = IntentFilter().apply {
            addAction("pl.majsterradio.STATUS")
            addAction("pl.majsterradio.UI_STATE")
            addAction("pl.majsterradio.UI_UPDATE")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(uiBroadcastReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(uiBroadcastReceiver, filter)
        }

        requestBasePermissionsIfNeeded()
        switchMainMode(radioMode = true)
        refreshHeaderStates()
        refreshMiniPlayer()
        mainHandler.post(progressTicker)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(progressTicker)
        JoiAssistant.stateChangeListener = null
        try { unregisterReceiver(uiBroadcastReceiver) } catch (_: Throwable) {}
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (openedPodcastChannel != null) {
            openedPodcastChannel = null
            renderCurrentSection()
            return
        }
        if (currentSearchQuery.isNotBlank()) {
            searchInput.setText("")
            return
        }
        super.onBackPressed()
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(K2049Palette.BG_DEEP)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
            setBackgroundColor(K2049Palette.BG_PANEL)
        }

        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleBrand = TextView(this).apply {
            text = "MAJSTER // K-2049"
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val subBrand = TextView(this).apply {
            text = "SYSTEM AUDIO • JOI PL"
            setTextColor(K2049Palette.TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
        }
        brandCol.addView(titleBrand)
        brandCol.addView(subBrand)
        header.addView(brandCol)

        noirBtn = TextView(this).apply {
            text = "NOIR"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = k2049Box(K2049Palette.BG_CARD, K2049Palette.BORDER_DIM, 8f, this@MainActivity)
            setTextColor(K2049Palette.TEXT_SECONDARY)
            setOnClickListener {
                val on = K2049NoirSynth.toggle()
                Toast.makeText(this@MainActivity, if (on) "Deszcz Noir włączony" else "Deszcz Noir wyłączony", Toast.LENGTH_SHORT).show()
                refreshHeaderStates()
            }
        }
        header.addView(noirBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })

        bgGuardBtn = TextView(this).apply {
            text = "○ TŁO"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = k2049Box(K2049Palette.BG_CARD, K2049Palette.BORDER_DIM, 8f, this@MainActivity)
            setTextColor(K2049Palette.TEXT_SECONDARY)
            setOnClickListener { onBgGuardButtonClicked() }
        }
        header.addView(bgGuardBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })

        // PRZYCISK JOI (WŁĄCZ / WYŁĄCZ — BEZ ZBĘDNEGO X)
        val joiToggleBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(3), dp(10), dp(3))
            background = k2049Box(K2049Palette.BG_CARD, K2049Palette.CYAN, 22f, this@MainActivity)
            setOnClickListener { onJoiToggleClicked() }
        }
        joiLensBtn = K2049JoiLensView(this).apply {
            isClickable = false
            isFocusable = false
        }
        joiLabelTxt = TextView(this).apply {
            text = "JOI"
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(4), 0, 0, 0)
        }
        joiToggleBox.addView(joiLensBtn)
        joiToggleBox.addView(joiLabelTxt)
        header.addView(joiToggleBox)
        root.addView(header)

        // KOMPAKTOWY OSCYLOSKOP VOIGHT-KAMPFF (BEZ PRZYCISKU X)
        joiWaveContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setBackgroundColor(Color.parseColor("#0B1624"))
        }
        joiWaveView = K2049WaveView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(120), dp(34))
        }
        joiLiveStatusTxt = TextView(this).apply {
            text = "Joi słucha..."
            setTextColor(K2049Palette.AMBER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        joiWaveContainer.addView(joiWaveView)
        joiWaveContainer.addView(joiLiveStatusTxt)
        root.addView(joiWaveContainer)

        favBannerTxt = TextView(this).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setBackgroundColor(Color.parseColor("#1D3822"))
            setTextColor(K2049Palette.GOLD_STAR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        root.addView(favBannerTxt)

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(42)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = k2049Box(K2049Palette.BG_CARD, K2049Palette.BORDER_DIM, 10f, this@MainActivity)
        }
        val lensIcon = TextView(this).apply {
            text = "🔍"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(4), 0, dp(8), 0)
        }
        searchInput = EditText(this).apply {
            hint = "Szukaj stacji radiowej (tylko Radio)..."
            setHintTextColor(K2049Palette.TEXT_MUTED)
            setTextColor(K2049Palette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setBackgroundColor(Color.TRANSPARENT)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString()?.trim().orEmpty()
                    currentSearchQuery = q
                    searchClearBtn.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                    triggerContextualSearch(q)
                }
            })
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    hideKeyboard()
                    triggerContextualSearch(text?.toString()?.trim().orEmpty())
                    true
                } else false
            }
        }
        searchClearBtn = TextView(this).apply {
            text = "WYCZYŚĆ"
            visibility = View.GONE
            setTextColor(K2049Palette.AMBER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(6), dp(4))
            setOnClickListener {
                searchInput.setText("")
                hideKeyboard()
            }
        }
        searchRow.addView(lensIcon)
        searchRow.addView(searchInput)
        searchRow.addView(searchClearBtn)
        val searchLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(12), dp(8), dp(12), dp(4))
        }
        root.addView(searchRow, searchLp)

        val subScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(10), dp(4), dp(10), dp(6))
        }
        subTabsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        subScroll.addView(subTabsContainer)
        root.addView(subScroll)

        contentScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(18))
        }
        contentScroll.addView(contentContainer)
        root.addView(contentScroll)

        miniPlayerBar = buildMiniPlayerBar()
        root.addView(miniPlayerBar)

        val bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(K2049Palette.BG_PANEL)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        tabRadioBtn = makeBottomTabButton("📻  STACJE RADIOWE") { switchMainMode(true) }
        tabPodcastBtn = makeBottomTabButton("🎙  PODCASTY PL") { switchMainMode(false) }
        bottomNav.addView(tabRadioBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
        bottomNav.addView(tabPodcastBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
        root.addView(bottomNav)

        return root
    }

    private fun makeBottomTabButton(title: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = title
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(11), dp(10), dp(11))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setOnClickListener { onClick() }
        }
    }

    private fun buildMiniPlayerBar(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#101B29"))
            setOnClickListener { openFullScreenPlayer() }
        }

        val progTrack = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#1D2D42"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        miniProgressFill = View(this).apply {
            setBackgroundColor(K2049Palette.CYAN)
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        progTrack.addView(miniProgressFill)
        wrap.addView(progTrack)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        miniArtView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        }
        row.addView(miniArtView)

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        miniTitleTxt = TextView(this).apply {
            text = "Wybierz stację lub podcast"
            setTextColor(K2049Palette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        miniSubTxt = TextView(this).apply {
            text = "Dotknij paska, aby otworzyć pełny odtwarzacz"
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(miniTitleTxt)
        textCol.addView(miniSubTxt)
        row.addView(textCol)

        miniStarView = K2049StarView(this, starSizeDp = 28).apply {
            setOnClickListener { toggleCurrentPlayingFavorite() }
        }
        row.addView(miniStarView)

        miniPlayBtn = TextView(this).apply {
            text = "▶"
            gravity = Gravity.CENTER
            setTextColor(K2049Palette.BG_DEEP)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            background = k2049Box(K2049Palette.CYAN, K2049Palette.CYAN, 22f, this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { leftMargin = dp(4) }
            setOnClickListener { RadioCommander.togglePlayPause(this@MainActivity) }
        }
        row.addView(miniPlayBtn)
        wrap.addView(row)
        return wrap
    }

    private fun switchMainMode(radioMode: Boolean) {
        isRadioMainTab = radioMode
        openedPodcastChannel = null
        currentSearchQuery = ""
        searchInput.setText("")
        searchInput.hint = if (radioMode) {
            "Szukaj stacji radiowej (tylko Radio)..."
        } else {
            "Szukaj podcastu lub autora (tylko Podcasty)..."
        }

        if (radioMode) {
            tabRadioBtn.background = k2049Box(K2049Palette.BG_CARD_ACTIVE, K2049Palette.CYAN, 10f, this, 2)
            tabRadioBtn.setTextColor(K2049Palette.CYAN)
            tabPodcastBtn.background = k2049Box(K2049Palette.BG_CARD, K2049Palette.BORDER_DIM, 10f, this, 1)
            tabPodcastBtn.setTextColor(K2049Palette.TEXT_SECONDARY)
        } else {
            tabPodcastBtn.background = k2049Box(K2049Palette.BG_CARD_ACTIVE, K2049Palette.AMBER, 10f, this, 2)
            tabPodcastBtn.setTextColor(K2049Palette.AMBER)
            tabRadioBtn.background = k2049Box(K2049Palette.BG_CARD, K2049Palette.BORDER_DIM, 10f, this, 1)
            tabRadioBtn.setTextColor(K2049Palette.TEXT_SECONDARY)
        }

        rebuildSubTabs()
        loadSectionData()
    }

    private fun rebuildSubTabs() {
        subTabsContainer.removeAllViews()
        if (isRadioMainTab) {
            val tabs = listOf(
                "FAV" to "★ ULUBIONE",
                "RECENT" to "OSTATNIO",
                "TOP" to "POLSKIE STACJE",
                "ONLINE" to "KATALOG 1000+ PL"
            )
            for ((id, label) in tabs) {
                val active = currentRadioSubTab == id && currentSearchQuery.isBlank()
                subTabsContainer.addView(makeChipView(label, active, K2049Palette.CYAN) {
                    currentRadioSubTab = id
                    if (currentSearchQuery.isNotBlank()) searchInput.setText("")
                    rebuildSubTabs()
                    loadSectionData()
                })
            }
        } else {
            val baseTabs = mutableListOf(
                "FAV" to "★ ULUBIONE",
                "RECENT" to "OSTATNIO",
                "TOP" to "TOP POLSKA"
            )
            for (cat in K2049CatalogNet.podcastCategories) {
                baseTabs.add(cat.id to cat.title.uppercase(Locale.ROOT))
            }
            for ((id, label) in baseTabs) {
                val active = currentPodcastSubTab == id && currentSearchQuery.isBlank() && openedPodcastChannel == null
                subTabsContainer.addView(makeChipView(label, active, K2049Palette.AMBER) {
                    openedPodcastChannel = null
                    currentPodcastSubTab = id
                    if (currentSearchQuery.isNotBlank()) searchInput.setText("")
                    rebuildSubTabs()
                    loadSectionData()
                })
            }
        }
    }

    private fun makeChipView(label: String, active: Boolean, accentColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = k2049Box(
                if (active) K2049Palette.BG_CARD_ACTIVE else K2049Palette.BG_CARD,
                if (active) accentColor else K2049Palette.BORDER_DIM,
                16f,
                this@MainActivity
            )
            setTextColor(if (active) accentColor else K2049Palette.TEXT_SECONDARY)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(8)
            }
            setOnClickListener { onClick() }
        }
    }

    private var searchTokenCounter = 0

    private fun triggerContextualSearch(query: String) {
        val q = query.trim()
        if (q.isBlank()) {
            rebuildSubTabs()
            loadSectionData()
            return
        }
        openedPodcastChannel = null
        val myToken = ++searchTokenCounter
        val normQ = normPl(q)

        if (isRadioMainTab) {
            val localMatches = Catalog.radios.filter {
                normPl(it.name).contains(normQ) || normPl(it.subtitle).contains(normQ) || it.keywords.any { k -> normPl(k).contains(normQ) }
            }
            renderRadiosList(localMatches, headerNote = "Szukam w stacjach radiowych: „$q”...")
            uiPool.execute {
                val online = OnlineCatalogRepository.searchRadiosOnline(q)
                val merged = LinkedHashMap<String, RadioPreset>()
                for (r in localMatches + online) {
                    val key = normPl(r.name)
                    if (!merged.containsKey(key)) merged.put(key, r)
                }
                val finalRadios = merged.values.toList()
                mainHandler.post {
                    if (myToken == searchTokenCounter && isRadioMainTab && currentSearchQuery == q) {
                        renderRadiosList(finalRadios, headerNote = "Wyniki w Radiach (${finalRadios.size}) dla: „$q”")
                    }
                }
            }
        } else {
            val localPods = Catalog.podcasts.filter {
                normPl(it.name).contains(normQ) || normPl(it.subtitle).contains(normQ) || it.keywords.any { k -> normPl(k).contains(normQ) }
            }
            renderPodcastsList(localPods, headerNote = "Szukam w podcastach: „$q”...")
            uiPool.execute {
                val onlinePods = OnlineCatalogRepository.searchPodcastsOnline(q)
                val merged = LinkedHashMap<String, PodcastPreset>()
                for (p in localPods + onlinePods) {
                    val key = normPl(p.name)
                    if (!merged.containsKey(key)) merged.put(key, p)
                }
                val finalPods = merged.values.toList()
                mainHandler.post {
                    if (myToken == searchTokenCounter && !isRadioMainTab && currentSearchQuery == q) {
                        renderPodcastsList(finalPods, headerNote = "Wyniki w Podcastach (${finalPods.size}) dla: „$q”")
                    }
                }
            }
        }
    }

    private fun loadSectionData() {
        if (currentSearchQuery.isNotBlank()) {
            triggerContextualSearch(currentSearchQuery)
            return
        }
        if (openedPodcastChannel != null && !isRadioMainTab) {
            renderOpenedChannelEpisodes()
            return
        }

        if (isRadioMainTab) {
            when (currentRadioSubTab) {
                "FAV" -> {
                    val favs = FavoritesAndRecentsStore.getFavoriteRadios(this)
                    renderRadiosList(favs, if (favs.isEmpty()) "Brak ulubionych stacji — kliknij pusty obrys gwiazdki przy stacji." else "Ulubione stacje radiowe (${favs.size})")
                }
                "RECENT" -> {
                    val rec = FavoritesAndRecentsStore.getRecentRadios(this)
                    renderRadiosList(rec, if (rec.isEmpty()) "Brak ostatnio słuchanych stacji." else "Ostatnio słuchane radia")
                }
                "TOP" -> {
                    renderRadiosList(Catalog.radios, "Sprawdzone polskie stacje radiowe")
                }
                "ONLINE" -> {
                    renderLoadingBanner("Pobieram katalog polskich stacji online...")
                    uiPool.execute {
                        val list = K2049CatalogNet.fetchTopPolishRadios(160)
                        mainHandler.post {
                            if (isRadioMainTab && currentRadioSubTab == "ONLINE" && currentSearchQuery.isBlank()) {
                                renderRadiosList(list, "Katalog polskich stacji online (${list.size})")
                            }
                        }
                    }
                }
            }
        } else {
            when (currentPodcastSubTab) {
                "FAV" -> {
                    val favs = FavoritesAndRecentsStore.getFavoritePodcasts(this)
                    renderPodcastsList(favs, if (favs.isEmpty()) "Brak ulubionych podcastów — kliknij obrys gwiazdki przy kanale." else "Ulubione podcasty (${favs.size})")
                }
                "RECENT" -> {
                    val rec = K2049RecentPodsStore.getRecent(this)
                    renderPodcastsList(rec, if (rec.isEmpty()) "Brak ostatnio słuchanych podcastów." else "Ostatnio słuchane podcasty")
                }
                "TOP" -> {
                    renderPodcastsList(Catalog.podcasts, "Ładuję pełny katalog polskich podcastów...")
                    uiPool.execute {
                        val fullList = K2049CatalogNet.fetchTopPolandPodcasts()
                        mainHandler.post {
                            if (!isRadioMainTab && currentPodcastSubTab == "TOP" && openedPodcastChannel == null && currentSearchQuery.isBlank()) {
                                renderPodcastsList(fullList, "Najpopularniejsze podcasty w Polsce (${fullList.size} kanałów)")
                            }
                        }
                    }
                }
                else -> {
                    val cat = K2049CatalogNet.podcastCategories.firstOrNull { it.id == currentPodcastSubTab }
                    if (cat != null) {
                        renderLoadingBanner("Pobieram polskie podcasty: ${cat.title}...")
                        uiPool.execute {
                            val list = K2049CatalogNet.fetchCategoryPodcasts(cat)
                            mainHandler.post {
                                if (!isRadioMainTab && currentPodcastSubTab == cat.id && openedPodcastChannel == null && currentSearchQuery.isBlank()) {
                                    renderPodcastsList(list, "${cat.title} — ${cat.subtitle} (${list.size} kanałów)")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderCurrentSection() {
        rebuildSubTabs()
        loadSectionData()
    }

    private fun renderLoadingBanner(message: String) {
        contentContainer.removeAllViews()
        contentContainer.addView(makeSectionNote(message))
    }

    private fun makeSectionNote(txt: String): TextView {
        return TextView(this).apply {
            text = txt
            setTextColor(K2049Palette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(4), dp(6), dp(4), dp(10))
        }
    }

    private fun renderRadiosList(radios: List<RadioPreset>, headerNote: String) {
        contentContainer.removeAllViews()
        contentContainer.addView(makeSectionNote(headerNote))
        for (radio in radios) {
            contentContainer.addView(buildRadioCard(radio))
        }
        contentScroll.scrollTo(0, 0)
    }

    private fun buildRadioCard(radio: RadioPreset): View {
        val stream = radio.directUrls.firstOrNull().orEmpty()
        val isPlayingNow = !RadioCommander.isPodcastMode && RadioCommander.isPlaying &&
            normPl(RadioCommander.currentStationTitle) == normPl(radio.name)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(9), dp(8), dp(9))
            background = k2049Box(
                if (isPlayingNow) K2049Palette.BG_CARD_ACTIVE else K2049Palette.BG_CARD,
                if (isPlayingNow) K2049Palette.CYAN else K2049Palette.BORDER_DIM,
                12f,
                this@MainActivity
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener {
                RadioCommander.playRadioPreset(this@MainActivity, radio, false)
            }
        }

        val art = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(50))
        }
        K2049ImageLoader.bind(art, radio.artworkUrl, radio.name, "#00E5FF")
        card.addView(art)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(this).apply {
            text = radio.name
            setTextColor(if (isPlayingNow) K2049Palette.CYAN else K2049Palette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = TextView(this).apply {
            text = radio.subtitle.ifBlank { "Polska stacja radiowa" }
            setTextColor(K2049Palette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(title)
        col.addView(sub)
        card.addView(col)

        val star = K2049StarView(this, starSizeDp = 28).apply {
            isFavorite = FavoritesAndRecentsStore.isFavoriteRadio(this@MainActivity, radio.name)
            setOnClickListener {
                val added = FavoritesAndRecentsStore.toggleFavoriteRadio(
                    this@MainActivity,
                    radio.name,
                    radio.subtitle,
                    stream,
                    radio.artworkUrl
                )
                isFavorite = added
                showFavoriteFeedback(added)
                RadioCommander.notifyUiState("FAV")
                if (currentRadioSubTab == "FAV" && currentSearchQuery.isBlank()) loadSectionData()
            }
        }
        card.addView(star)
        return card
    }

    private fun renderPodcastsList(podcasts: List<PodcastPreset>, headerNote: String) {
        contentContainer.removeAllViews()
        contentContainer.addView(makeSectionNote(headerNote))
        for (pod in podcasts) {
            contentContainer.addView(buildPodcastChannelCard(pod))
        }
        contentScroll.scrollTo(0, 0)
    }

    private fun buildPodcastChannelCard(pod: PodcastPreset): View {
        val lastEp = K2049RecentPodsStore.getLastEpisodeTitle(this, pod.name)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(8), dp(10))
            background = k2049Box(K2049Palette.BG_CARD, K2049Palette.BORDER_DIM, 12f, this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener { openPodcastChannel(pod) }
        }

        val art = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
        }
        K2049ImageLoader.bind(art, pod.artworkUrl, pod.name, "#FFB347")
        card.addView(art)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(this).apply {
            text = pod.name
            setTextColor(K2049Palette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = TextView(this).apply {
            text = if (lastEp.isNotBlank()) {
                "Ostatnio: $lastEp"
            } else {
                pod.subtitle.ifBlank { "Polski podcast • dotknij, aby zobaczyć odcinki" }
            }
            setTextColor(if (lastEp.isNotBlank()) K2049Palette.AMBER else K2049Palette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(title)
        col.addView(sub)
        card.addView(col)

        val star = K2049StarView(this, starSizeDp = 28).apply {
            isFavorite = FavoritesAndRecentsStore.isFavoritePodcast(this@MainActivity, pod.name)
            setOnClickListener {
                val added = FavoritesAndRecentsStore.toggleFavoritePodcast(this@MainActivity, pod)
                isFavorite = added
                showFavoriteFeedback(added)
                RadioCommander.notifyUiState("FAV")
                if (currentPodcastSubTab == "FAV" && currentSearchQuery.isBlank()) loadSectionData()
            }
        }
        card.addView(star)
        return card
    }

    private fun openPodcastChannel(pod: PodcastPreset) {
        openedPodcastChannel = pod
        openedChannelEpisodes = emptyList()
        K2049RecentPodsStore.record(this, pod)
        contentContainer.removeAllViews()

        val backBtn = TextView(this).apply {
            text = "← WRÓĆ DO LISTY PODCASTÓW"
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = k2049Box(K2049Palette.BG_PANEL, K2049Palette.BORDER_DIM, 8f, this@MainActivity)
            setOnClickListener {
                openedPodcastChannel = null
                renderCurrentSection()
            }
        }
        contentContainer.addView(backBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        contentContainer.addView(makeSectionNote("Pobieram listę najnowszych odcinków: ${pod.name}..."))
        contentScroll.scrollTo(0, 0)

        uiPool.execute {
            val eps = OnlineCatalogRepository.fetchEpisodes(pod, 60)
            mainHandler.post {
                if (openedPodcastChannel?.name == pod.name) {
                    openedChannelEpisodes = eps
                    renderOpenedChannelEpisodes()
                }
            }
        }
    }

    private fun renderOpenedChannelEpisodes() {
        val pod = openedPodcastChannel ?: return
        contentContainer.removeAllViews()

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
        }
        val backBtn = TextView(this).apply {
            text = "← WRÓĆ"
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = k2049Box(K2049Palette.BG_PANEL, K2049Palette.CYAN, 8f, this@MainActivity)
            setOnClickListener {
                openedPodcastChannel = null
                renderCurrentSection()
            }
        }
        topBar.addView(backBtn)

        val chanTitle = TextView(this).apply {
            text = pod.name
            setTextColor(K2049Palette.AMBER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), 0, dp(8), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(chanTitle)

        val chanStar = K2049StarView(this, starSizeDp = 28).apply {
            isFavorite = FavoritesAndRecentsStore.isFavoritePodcast(this@MainActivity, pod.name)
            setOnClickListener {
                val added = FavoritesAndRecentsStore.toggleFavoritePodcast(this@MainActivity, pod)
                isFavorite = added
                showFavoriteFeedback(added)
                RadioCommander.notifyUiState("FAV")
            }
        }
        topBar.addView(chanStar)
        contentContainer.addView(topBar)

        if (openedChannelEpisodes.isEmpty()) {
            contentContainer.addView(makeSectionNote("Nie udało się pobrać odcinków tego kanału. Sprawdź połączenie sieciowe i spróbuj ponownie."))
            return
        }

        contentContainer.addView(makeSectionNote("Dostępne odcinki (${openedChannelEpisodes.size}) — dotknij, aby odtworzyć:"))
        for (ep in openedChannelEpisodes) {
            contentContainer.addView(buildEpisodeCard(pod, ep))
        }
        contentScroll.scrollTo(0, 0)
    }

    private fun buildEpisodeCard(pod: PodcastPreset, ep: EpisodeItem): View {
        val activeNow = RadioCommander.isPodcastMode && RadioCommander.currentEpisode?.audioUrl == ep.audioUrl
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = k2049Box(
                if (activeNow) K2049Palette.BG_CARD_ACTIVE else K2049Palette.BG_CARD,
                if (activeNow) K2049Palette.AMBER else K2049Palette.BORDER_DIM,
                12f,
                this@MainActivity
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(9)
            }
            setOnClickListener {
                K2049RecentPodsStore.record(this@MainActivity, pod, ep.title)
                RadioCommander.playPodcastEpisode(this@MainActivity, pod, ep, autoResume = true, speakConfirm = false)
            }
        }

        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { topMargin = dp(2) }
        }
        K2049ImageLoader.bind(thumb, ep.artworkUrl.ifBlank { pod.artworkUrl }, pod.name, "#FFB347")
        card.addView(thumb)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val t = TextView(this).apply {
            text = ep.title
            setTextColor(if (activeNow) K2049Palette.AMBER else K2049Palette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(t)

        val metaParts = mutableListOf<String>()
        if (ep.pubDate.isNotBlank()) metaParts.add(ep.pubDate.take(16))
        if (ep.durationSec > 0) metaParts.add("${ep.durationSec / 60} min")
        if (metaParts.isNotEmpty()) {
            val metaTxt = TextView(this).apply {
                text = metaParts.joinToString(" • ")
                setTextColor(K2049Palette.CYAN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(2), 0, dp(2))
            }
            col.addView(metaTxt)
        }

        if (ep.description.isNotBlank()) {
            val desc = TextView(this).apply {
                text = ep.description
                setTextColor(K2049Palette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(desc)
        }
        card.addView(col)

        val playBadge = TextView(this).apply {
            text = if (activeNow && RadioCommander.isPlaying) "❚❚" else "▶"
            gravity = Gravity.CENTER
            setTextColor(K2049Palette.BG_DEEP)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = k2049Box(K2049Palette.AMBER, K2049Palette.AMBER, 19f, this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { gravity = Gravity.CENTER_VERTICAL }
        }
        card.addView(playBadge)
        return card
    }

    private fun showFavoriteFeedback(added: Boolean) {
        val msg = if (added) "★ Dodano do ulubionych" else "☆ Usunięto z ulubionych"
        favBannerTxt.text = msg
        favBannerTxt.setBackgroundColor(if (added) Color.parseColor("#1D3822") else Color.parseColor("#2E2028"))
        favBannerTxt.setTextColor(if (added) K2049Palette.GOLD_STAR else K2049Palette.TEXT_PRIMARY)
        favBannerTxt.visibility = View.VISIBLE
        Toast.makeText(this, if (added) "Dodano do ulubionych" else "Usunięto z ulubionych", Toast.LENGTH_SHORT).show()
        favBannerTxt.removeCallbacks(hideFavBannerRunnable)
        favBannerTxt.postDelayed(hideFavBannerRunnable, 1800L)
        refreshMiniPlayer()
    }

    private val hideFavBannerRunnable = Runnable {
        favBannerTxt.visibility = View.GONE
    }

    private fun toggleCurrentPlayingFavorite() {
        if (RadioCommander.currentStationTitle.isBlank()) return
        val added = if (RadioCommander.isPodcastMode) {
            val p = RadioCommander.currentPodcastPreset ?: PodcastPreset(
                code = normPl(RadioCommander.currentStationTitle),
                name = RadioCommander.currentStationTitle,
                subtitle = RadioCommander.currentStationSubtitle,
                rssUrls = emptyList(),
                artworkUrl = RadioCommander.currentArtworkUrl
            )
            FavoritesAndRecentsStore.toggleFavoritePodcast(this, p)
        } else {
            FavoritesAndRecentsStore.toggleFavoriteRadio(
                this,
                RadioCommander.currentStationTitle,
                RadioCommander.currentStationSubtitle,
                RadioCommander.currentStreamUrl,
                RadioCommander.currentArtworkUrl
            )
        }
        showFavoriteFeedback(added)
        RadioCommander.notifyUiState("FAV")
        renderCurrentSection()
    }

    private fun refreshHeaderStates() {
        val guardOn = VoiceGuardService.guardEnabled
        bgGuardBtn.text = if (guardOn) "● TŁO WŁ" else "○ TŁO"
        bgGuardBtn.setTextColor(if (guardOn) K2049Palette.CYAN else K2049Palette.TEXT_SECONDARY)
        bgGuardBtn.background = k2049Box(
            if (guardOn) K2049Palette.BG_CARD_ACTIVE else K2049Palette.BG_CARD,
            if (guardOn) K2049Palette.CYAN else K2049Palette.BORDER_DIM,
            8f,
            this
        )

        val noirOn = K2049NoirSynth.isActive
        noirBtn.setTextColor(if (noirOn) K2049Palette.AMBER else K2049Palette.TEXT_SECONDARY)
        noirBtn.background = k2049Box(
            if (noirOn) K2049Palette.BG_CARD_ACTIVE else K2049Palette.BG_CARD,
            if (noirOn) K2049Palette.AMBER else K2049Palette.BORDER_DIM,
            8f,
            this
        )
    }

    private fun refreshMiniPlayer() {
        val stTitle = RadioCommander.currentStationTitle.ifBlank { "MajsterRadio gotowe" }
        val sub = when {
            RadioCommander.isPodcastMode -> RadioCommander.currentEpisode?.title?.ifBlank { RadioCommander.currentStationSubtitle }.orEmpty()
            RadioCommander.currentLiveTrackTitle.isNotBlank() -> RadioCommander.currentLiveTrackTitle
            else -> RadioCommander.currentStationSubtitle.ifBlank { "Wybierz stację lub podcast z listy" }
        }
        miniTitleTxt.text = stTitle
        miniSubTxt.text = sub
        miniPlayBtn.text = if (RadioCommander.isPlaying) "❚❚" else "▶"
        K2049ImageLoader.bind(miniArtView, RadioCommander.currentArtworkUrl, stTitle)

        val isFav = if (RadioCommander.isPodcastMode) {
            FavoritesAndRecentsStore.isFavoritePodcast(this, stTitle)
        } else {
            FavoritesAndRecentsStore.isFavoriteRadio(this, stTitle)
        }
        miniStarView.isFavorite = isFav

        fullPlayerStar?.isFavorite = isFav
        fullPlayerPlayBtn?.text = if (RadioCommander.isPlaying) "❚❚  PAUZA" else "▶  ODTWARZAJ"
        fullPlayerTitleTxt?.text = stTitle
        fullPlayerSubTxt?.text = sub
    }

    private fun refreshMiniAndFullPlayerProgress() {
        val pos: Long = RadioCommander.getPositionMs()
        val dur: Long = RadioCommander.getDurationMs()
        val parentW: Int = (miniProgressFill.parent as? View)?.width ?: 0
        if (RadioCommander.isPodcastMode && dur > 0L && parentW > 0) {
            val ratio: Float = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            val lp = miniProgressFill.layoutParams
            lp.width = (parentW.toFloat() * ratio).toInt()
            miniProgressFill.layoutParams = lp
        } else {
            val lp = miniProgressFill.layoutParams
            lp.width = if (RadioCommander.isPlaying) parentW else 0
            miniProgressFill.layoutParams = lp
        }

        if (fullPlayerDialog?.isShowing == true) {
            if (RadioCommander.isPodcastMode && dur > 0L) {
                fullPlayerSeek?.isEnabled = true
                if (!userDraggingSeek) {
                    val p = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                    fullPlayerSeek?.progress = p
                }
                fullPlayerTimeTxt?.text = "${formatTimeMs(pos)}  /  ${formatTimeMs(dur)}"
            } else {
                fullPlayerSeek?.isEnabled = false
                fullPlayerSeek?.progress = if (RadioCommander.isPlaying) 1000 else 0
                fullPlayerTimeTxt?.text = if (RadioCommander.isPlaying) "● TRANSMISJA NA ŻYWO" else "GOTOWY DO ODTWARZANIA"
            }
        }
    }

    private fun openFullScreenPlayer() {
        if (RadioCommander.currentStationTitle.isBlank()) return
        val dlg = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        fullPlayerDialog = dlg

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(K2049Palette.BG_DEEP)
            setPadding(dp(18), dp(14), dp(18), dp(18))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val closeBtn = TextView(this).apply {
            text = "▼ ZWIŃ ODTWARZACZ"
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = k2049Box(K2049Palette.BG_PANEL, K2049Palette.BORDER_DIM, 8f, this@MainActivity)
            setOnClickListener { dlg.dismiss() }
        }
        topRow.addView(closeBtn)
        val spacer = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        topRow.addView(spacer)

        val dlgStar = K2049StarView(this, starSizeDp = 32).apply {
            isFavorite = miniStarView.isFavorite
            setOnClickListener {
                toggleCurrentPlayingFavorite()
                isFavorite = miniStarView.isFavorite
            }
        }
        fullPlayerStar = dlgStar
        topRow.addView(dlgStar)
        root.addView(topRow)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(16), 0, dp(16))
        }

        val bigArt = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(210), dp(210))
        }
        K2049ImageLoader.bind(bigArt, RadioCommander.currentArtworkUrl, RadioCommander.currentStationTitle)
        body.addView(bigArt)

        fullPlayerTitleTxt = TextView(this).apply {
            text = RadioCommander.currentStationTitle
            gravity = Gravity.CENTER
            setTextColor(K2049Palette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(14), dp(8), dp(4))
        }
        body.addView(fullPlayerTitleTxt)

        fullPlayerSubTxt = TextView(this).apply {
            text = if (RadioCommander.isPodcastMode) RadioCommander.currentEpisode?.title.orEmpty() else RadioCommander.currentLiveTrackTitle.ifBlank { RadioCommander.currentStationSubtitle }
            gravity = Gravity.CENTER
            setTextColor(K2049Palette.AMBER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(8), 0, dp(8), dp(12))
        }
        body.addView(fullPlayerSubTxt)

        fullPlayerSeek = SeekBar(this).apply {
            max = 1000
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(seekBar: SeekBar?) { userDraggingSeek = true }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    userDraggingSeek = false
                    val dur = RadioCommander.getDurationMs()
                    if (dur > 0L && seekBar != null) {
                        val target = (dur * seekBar.progress) / 1000L
                        RadioCommander.seekToMs(this@MainActivity, target)
                    }
                }
            })
        }
        body.addView(fullPlayerSeek)

        fullPlayerTimeTxt = TextView(this).apply {
            text = ""
            setTextColor(K2049Palette.CYAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(4), 0, dp(14))
        }
        body.addView(fullPlayerTimeTxt)

        val transportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val prevBtn = makeActionPill(if (RadioCommander.isPodcastMode) "↺ -15s" else "⏮ POPRZ.") {
            if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(this, -15_000L) else RadioCommander.prevStation(this, false)
        }
        val playMainBtn = makeActionPill(if (RadioCommander.isPlaying) "❚❚  PAUZA" else "▶  ODTWARZAJ", highlight = true) {
            RadioCommander.togglePlayPause(this)
        }
        fullPlayerPlayBtn = playMainBtn
        val nextBtn = makeActionPill(if (RadioCommander.isPodcastMode) "+30s ↻" else "NAST. ⏭") {
            if (RadioCommander.isPodcastMode) RadioCommander.seekRelativeMs(this, 30_000L) else RadioCommander.nextStation(this, false)
        }
        transportRow.addView(prevBtn)
        transportRow.addView(playMainBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(10)
            rightMargin = dp(10)
        })
        transportRow.addView(nextBtn)
        body.addView(transportRow)

        if (RadioCommander.isPodcastMode) {
            val speedRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, dp(14), 0, dp(6))
            }
            for (spd in listOf(0.85f, 1.0f, 1.25f, 1.5f, 2.0f)) {
                val activeSpd = abs(currentSpeedUi - spd) < 0.04f
                val b = makeChipView("${spd}x", activeSpd, K2049Palette.AMBER) {
                    currentSpeedUi = spd
                    RadioCommander.setPlaybackSpeed(spd)
                    dlg.dismiss()
                    openFullScreenPlayer()
                }
                speedRow.addView(b)
            }
            body.addView(speedRow)
        }

        val sleepRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(12))
        }
        for (mins in listOf(0, 15, 30, 60)) {
            val lbl = if (mins == 0) "SEN: WYŁ" else "SEN ${mins}m"
            sleepRow.addView(makeChipView(lbl, sleepMinutesSelected == mins, K2049Palette.CYAN) {
                setSleepTimerMinutes(mins)
                dlg.dismiss()
                openFullScreenPlayer()
            })
        }
        body.addView(sleepRow)

        val epDesc = RadioCommander.currentEpisode?.description.orEmpty()
        if (RadioCommander.isPodcastMode && epDesc.isNotBlank()) {
            val descBox = TextView(this).apply {
                text = epDesc
                setTextColor(K2049Palette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = k2049Box(K2049Palette.BG_CARD, K2049Palette.BORDER_DIM, 10f, this@MainActivity)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            body.addView(descBox)
        }

        scroll.addView(body)
        root.addView(scroll)
        dlg.setContentView(root)
        dlg.setOnDismissListener {
            fullPlayerDialog = null
            fullPlayerStar = null
            fullPlayerPlayBtn = null
            fullPlayerSeek = null
            fullPlayerTimeTxt = null
        }
        dlg.show()
        refreshMiniAndFullPlayerProgress()
    }

    private fun makeActionPill(label: String, highlight: Boolean = false, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = k2049Box(
                if (highlight) K2049Palette.CYAN else K2049Palette.BG_CARD,
                K2049Palette.CYAN,
                20f,
                this@MainActivity
            )
            setTextColor(if (highlight) K2049Palette.BG_DEEP else K2049Palette.CYAN)
            setOnClickListener { onClick() }
        }
    }

    private fun setSleepTimerMinutes(minutes: Int) {
        sleepTimerRunnable?.let { mainHandler.removeCallbacks(it) }
        sleepTimerRunnable = null
        sleepMinutesSelected = minutes
        if (minutes > 0) {
            val r = Runnable {
                sleepMinutesSelected = 0
                RadioCommander.pause(this)
                Toast.makeText(this, "Wyłącznik czasowy zatrzymał odtwarzanie", Toast.LENGTH_SHORT).show()
            }
            sleepTimerRunnable = r
            mainHandler.postDelayed(r, minutes * 60_000L)
            Toast.makeText(this, "Wyłącznik czasowy: $minutes min", Toast.LENGTH_SHORT).show()
        }
    }

    private fun onJoiToggleClicked() {
        if (!hasAudioPermission()) {
            pendingMicAction = "JOI_TOGGLE"
            requestBasePermissionsIfNeeded(forceMic = true)
            return
        }
        JoiAssistant.toggleManualSession(this)
    }

    private fun onBgGuardButtonClicked() {
        if (VoiceGuardService.guardEnabled) {
            VoiceGuardService.stop(this)
            JoiAssistant.stopSession(this, announce = false)
            Toast.makeText(this, "Tryb Tło Joi wyłączony", Toast.LENGTH_SHORT).show()
            refreshHeaderStates()
            return
        }
        if (!hasAudioPermission()) {
            pendingMicAction = "BG_GUARD"
            requestBasePermissionsIfNeeded(forceMic = true)
            return
        }
        VoiceGuardService.start(this)
        Toast.makeText(this, "Tryb Tło włączony — powiedz „Joi” i polecenie", Toast.LENGTH_SHORT).show()
        refreshHeaderStates()
    }

    private fun hasAudioPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestBasePermissionsIfNeeded(forceMic: Boolean = false) {
        val needed = mutableListOf<String>()
        if (forceMic || !hasAudioPermission()) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), 2049)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2049 && hasAudioPermission()) {
            when (pendingMicAction) {
                "JOI_TOGGLE" -> {
                    pendingMicAction = ""
                    JoiAssistant.toggleManualSession(this)
                }
                "BG_GUARD" -> {
                    pendingMicAction = ""
                    VoiceGuardService.start(this)
                    refreshHeaderStates()
                }
            }
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
        } catch (_: Throwable) {}
    }

    private fun formatTimeMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }
}
