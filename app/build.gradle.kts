plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "pl.majsterradio"
    compileSdk = 34

    defaultConfig {
        applicationId = "pl.majsterradio"
        minSdk = 26
        targetSdk = 34
        versionCode = 31
        versionName = "4.5.2049"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")
    implementation("androidx.media3:media3-common:1.4.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // JOI 4.5 A2 „Mikro AI”: oficjalny silnik ONNX Runtime dla lokalnych wektorów 384D Offline
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
}


2. Nowy plik app/src/main/java/pl/majsterradio/JoiSemanticModelManager.kt

package pl.majsterradio

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Menedżer pobierania, weryfikacji i pamięci dyskowej modelu JOI 4.5 A2 „Mikro AI” (ONNX Offline).
 *
 * Pobiera jednorazowo skwantyzowany model `Xenova/multilingual-e5-small` (int8):
 * - `model_quantized.onnx` (~118 MB, wektory 384D)
 * - `tokenizer.json` (~17.1 MB, słownik Unigram SentencePiece)
 *
 * Zero kluczy API w kodzie, strumieniowy zapis 64 KB do plików tymczasowych `.part`
 * z obsługą przekierowań CDN oraz pełną możliwością anulowania lub usunięcia z dysku.
 */
object JoiSemanticModelManager {

    enum class Status {
        NOT_INSTALLED,
        DOWNLOADING,
        READY,
        ERROR
    }

    data class ModelStateSnapshot(
        val status: Status,
        val enabledByUser: Boolean,
        val progressPercent: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val installedSizeBytes: Long,
        val statusLine: String
    )

    private const val PREF_NAME = "k2049_joi_semantic_ai_v1"
    private const val KEY_SEMANTIC_ENABLED = "semantic_ai_enabled"
    private const val KEY_CUSTOM_MODEL_URL = "custom_onnx_url"
    private const val KEY_CUSTOM_TOKENIZER_URL = "custom_tokenizer_url"

    private const val MODEL_DIR_NAME = "joi_semantic_e5_v1"
    const val ONNX_FILE_NAME = "model_quantized.onnx"
    const val TOKENIZER_FILE_NAME = "tokenizer.json"
    const val ANCHOR_CACHE_FILE_NAME = "intent_anchors_v1.bin"

    private const val DEFAULT_ONNX_URL =
        "https://huggingface.co/Xenova/multilingual-e5-small/resolve/main/onnx/model_quantized.onnx"
    private const val DEFAULT_TOKENIZER_URL =
        "https://huggingface.co/Xenova/multilingual-e5-small/resolve/main/tokenizer.json"

    // Minimalne progi poprawności pobranych plików (chronią przed zapisaniem strony błędu HTML)
    private const val MIN_VALID_ONNX_BYTES = 25L * 1024L * 1024L
    private const val MIN_VALID_TOKENIZER_BYTES = 1L * 1024L * 1024L
    private const val ESTIMATED_TOTAL_BYTES = 135L * 1024L * 1024L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArrayList<(ModelStateSnapshot) -> Unit>()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var activeDownloadJob: Job? = null
    @Volatile private var currentStatus: Status = Status.NOT_INSTALLED
    @Volatile private var currentPercent: Int = 0
    @Volatile private var currentDownloadedBytes: Long = 0L
    @Volatile private var currentTotalBytes: Long = ESTIMATED_TOTAL_BYTES
    @Volatile private var lastErrorMessage: String = ""

    fun getModelDir(context: Context): File =
        File(context.applicationContext.filesDir, MODEL_DIR_NAME)

    fun getOnnxModelFile(context: Context): File =
        File(getModelDir(context), ONNX_FILE_NAME)

    fun getTokenizerFile(context: Context): File =
        File(getModelDir(context), TOKENIZER_FILE_NAME)

    fun getAnchorCacheFile(context: Context): File =
        File(getModelDir(context), ANCHOR_CACHE_FILE_NAME)

    fun isModelDownloadedAndValid(context: Context): Boolean {
        val onnx = getOnnxModelFile(context)
        val tok = getTokenizerFile(context)
        return onnx.exists() && onnx.length() >= MIN_VALID_ONNX_BYTES &&
            tok.exists() && tok.length() >= MIN_VALID_TOKENIZER_BYTES
    }

    fun isSemanticEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SEMANTIC_ENABLED, true)

    fun setSemanticEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SEMANTIC_ENABLED, enabled)
            .apply()
        notifyListeners(context)
    }

    fun setCustomModelUrls(context: Context, onnxUrl: String?, tokenizerUrl: String?) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_MODEL_URL, onnxUrl?.trim().orEmpty())
            .putString(KEY_CUSTOM_TOKENIZER_URL, tokenizerUrl?.trim().orEmpty())
            .apply()
    }

    fun getInstalledSizeBytes(context: Context): Long {
        val dir = getModelDir(context)
        if (!dir.exists()) return 0L
        return dir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    fun formatMegabytes(bytes: Long): String {
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    fun addListener(context: Context, listener: (ModelStateSnapshot) -> Unit) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
        listener(getSnapshot(context))
    }

    fun removeListener(listener: (ModelStateSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun getSnapshot(context: Context): ModelStateSnapshot {
        val app = context.applicationContext
        val enabled = isSemanticEnabled(app)
        val installedBytes = getInstalledSizeBytes(app)
        val readyOnDisk = isModelDownloadedAndValid(app)

        val resolvedStatus = when {
            activeDownloadJob?.isActive == true -> Status.DOWNLOADING
            readyOnDisk -> Status.READY
            lastErrorMessage.isNotBlank() -> Status.ERROR
            else -> Status.NOT_INSTALLED
        }
        currentStatus = resolvedStatus

        val line = when (resolvedStatus) {
            Status.DOWNLOADING -> {
                val dlStr = formatMegabytes(currentDownloadedBytes)
                val totStr = formatMegabytes(currentTotalBytes.coerceAtLeast(currentDownloadedBytes))
                "Pobieranie Mikro AI: $currentPercent% ($dlStr / $totStr)"
            }
            Status.READY -> {
                val modeStr = if (enabled) "Aktywny • 384D ONNX Offline" else "Wstrzymany w ustawieniach"
                "$modeStr (${formatMegabytes(installedBytes)})"
            }
            Status.ERROR -> "Błąd pobierania: $lastErrorMessage"
            Status.NOT_INSTALLED -> "Nie pobrano (~135 MB jednorazowo • działa 100% offline)"
        }

        return ModelStateSnapshot(
            status = resolvedStatus,
            enabledByUser = enabled,
            progressPercent = if (readyOnDisk) 100 else currentPercent,
            downloadedBytes = currentDownloadedBytes,
            totalBytes = currentTotalBytes,
            installedSizeBytes = installedBytes,
            statusLine = line
        )
    }

    /**
     * Uruchamia pobieranie `tokenizer.json` oraz `model_quantized.onnx` w tle.
     * Zapisuje pliki atomowo (`.part` -> docelowa nazwa), więc przerwanie sieci nie uszkadza pamięci.
     */
    fun startDownload(context: Context, onFinished: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext
        if (activeDownloadJob?.isActive == true) return

        val prefs = app.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val onnxUrl = prefs.getString(KEY_CUSTOM_MODEL_URL, null)?.takeIf { it.startsWith("https://") }
            ?: DEFAULT_ONNX_URL
        val tokenizerUrl = prefs.getString(KEY_CUSTOM_TOKENIZER_URL, null)?.takeIf { it.startsWith("https://") }
            ?: DEFAULT_TOKENIZER_URL

        lastErrorMessage = ""
        currentPercent = 0
        currentDownloadedBytes = 0L
        currentTotalBytes = ESTIMATED_TOTAL_BYTES
        currentStatus = Status.DOWNLOADING
        notifyListeners(app)

        activeDownloadJob = downloadScope.launch {
            try {
                val modelDir = getModelDir(app).apply { mkdirs() }
                val tokDest = getTokenizerFile(app)
                val onnxDest = getOnnxModelFile(app)

                // Usuń stary cache wektorów przy świeżym pobraniu modelu
                runCatching { getAnchorCacheFile(app).delete() }

                var completedSoFar = 0L

                // Krok A: Pobranie tokenizer.json (~17.1 MB)
                if (!tokDest.exists() || tokDest.length() < MIN_VALID_TOKENIZER_BYTES) {
                    downloadSingleFileStreaming(
                        url = tokenizerUrl,
                        destFile = tokDest,
                        minExpectedBytes = MIN_VALID_TOKENIZER_BYTES,
                        alreadyDownloadedBefore = completedSoFar,
                        estimatedGrandTotal = ESTIMATED_TOTAL_BYTES,
                        onProgress = { doneTotal, grandTotal ->
                            updateProgressInternal(app, doneTotal, grandTotal)
                        }
                    )
                }
                completedSoFar += tokDest.length()

                // Krok B: Pobranie model_quantized.onnx (~118 MB)
                if (!onnxDest.exists() || onnxDest.length() < MIN_VALID_ONNX_BYTES) {
                    downloadSingleFileStreaming(
                        url = onnxUrl,
                        destFile = onnxDest,
                        minExpectedBytes = MIN_VALID_ONNX_BYTES,
                        alreadyDownloadedBefore = completedSoFar,
                        estimatedGrandTotal = (completedSoFar + 119L * 1024L * 1024L),
                        onProgress = { doneTotal, grandTotal ->
                            updateProgressInternal(app, doneTotal, grandTotal)
                        }
                    )
                }

                currentPercent = 100
                currentStatus = Status.READY
                lastErrorMessage = ""
                notifyListeners(app)
                mainHandler.post { onFinished?.invoke(true) }
            } catch (_: CancellationException) {
                cleanupPartFiles(app)
                lastErrorMessage = "Anulowano pobieranie"
                currentStatus = if (isModelDownloadedAndValid(app)) Status.READY else Status.NOT_INSTALLED
                notifyListeners(app)
                mainHandler.post { onFinished?.invoke(false) }
            } catch (t: Throwable) {
                cleanupPartFiles(app)
                lastErrorMessage = t.message?.take(80)?.ifBlank { "Problem z połączeniem" }
                    ?: "Problem z połączeniem"
                currentStatus = Status.ERROR
                notifyListeners(app)
                mainHandler.post { onFinished?.invoke(false) }
            }
        }
    }

    fun cancelDownload(context: Context) {
        val app = context.applicationContext
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        cleanupPartFiles(app)
        lastErrorMessage = ""
        currentStatus = if (isModelDownloadedAndValid(app)) Status.READY else Status.NOT_INSTALLED
        notifyListeners(app)
    }

    fun deleteInstalledModel(context: Context) {
        val app = context.applicationContext
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        runCatching {
            getModelDir(app).listFiles()?.forEach { it.delete() }
            getModelDir(app).delete()
        }
        currentPercent = 0
        currentDownloadedBytes = 0L
        lastErrorMessage = ""
        currentStatus = Status.NOT_INSTALLED
        notifyListeners(app)
    }

    private suspend fun downloadSingleFileStreaming(
        url: String,
        destFile: File,
        minExpectedBytes: Long,
        alreadyDownloadedBefore: Long,
        estimatedGrandTotal: Long,
        onProgress: (Long, Long) -> Unit
    ) {
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        if (partFile.exists()) partFile.delete()

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "2049-Android-JoiSemantic/4.5")
            .get()
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Serwer zwrócił kod HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IllegalStateException("Pusta odpowiedź serwera")
            val contentLen = body.contentLength()
            val effectiveGrandTotal = if (contentLen > 0L) {
                (alreadyDownloadedBefore + contentLen).coerceAtLeast(alreadyDownloadedBefore + minExpectedBytes)
            } else {
                estimatedGrandTotal
            }

            val buffer = ByteArray(64 * 1024)
            var fileWritten = 0L
            var lastUiNotifyMs = 0L

            body.byteStream().use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        fileWritten += read

                        val now = System.currentTimeMillis()
                        if (now - lastUiNotifyMs >= 160L) {
                            lastUiNotifyMs = now
                            onProgress(alreadyDownloadedBefore + fileWritten, effectiveGrandTotal)
                        }
                    }
                    output.flush()
                }
            }

            if (partFile.length() < minExpectedBytes) {
                partFile.delete()
                throw IllegalStateException("Pobrany plik jest niekompletny (${formatMegabytes(partFile.length())})")
            }

            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }
            onProgress(alreadyDownloadedBefore + destFile.length(), effectiveGrandTotal)
        }
    }

    private fun updateProgressInternal(ctx: Context, downloaded: Long, grandTotal: Long) {
        val safeTotal = grandTotal.coerceAtLeast(downloaded + 1024L)
        currentDownloadedBytes = downloaded
        currentTotalBytes = safeTotal
        currentPercent = ((downloaded * 100L) / safeTotal).toInt().coerceIn(1, 99)
        notifyListeners(ctx)
    }

    private fun cleanupPartFiles(ctx: Context) {
        runCatching {
            getModelDir(ctx).listFiles()?.forEach { f ->
                if (f.name.endsWith(".part")) f.delete()
            }
        }
    }

    private fun notifyListeners(context: Context) {
        val snap = getSnapshot(context)
        mainHandler.post {
            listeners.forEach { cb -> runCatching { cb(snap) } }
        }
    }
}
