package pl.majsterradio

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

data class ModelDownloadSnapshot(
    val isDownloading: Boolean,
    val isReady: Boolean,
    val progressPercent: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val statusMessage: String,
    val errorMessage: String? = null
)

/**
 * Menedżer pobierania i pamięci wag lokalnego modelu wektorowego JOI 4.5 Mikro AI
 * (Xenova/multilingual-e5-small int8 ONNX + tokenizer SentencePiece Unigram).
 *
 * Działa w 100% bez kluczy API — pobiera publiczne pliki modelu jednorazowo do pamięci prywatnej aplikacji.
 */
object JoiSemanticModelManager {

    private const val PREF_AI_CFG = "k2049_joi_micro_ai_v45"
    private const val KEY_AI_ENABLED = "semantic_ai_enabled"
    private const val MODEL_SUBDIR = "joi_micro_ai_e5_small"

    private const val FILE_ONNX = "model_quantized.onnx"
    private const val FILE_TOKENIZER = "tokenizer.json"
    private const val FILE_ANCHORS_CACHE = "intent_anchors_v1.bin"
    private const val FILE_LEARNED_VECTORS = "user_learned_vectors_v1.json"

    // Minimalne rozmiary zabezpieczające przed niepełnym pobraniem lub stroną błędu HTML
    private const val MIN_VALID_ONNX_BYTES = 80L * 1024L * 1024L      // ~118 MB docelowo
    private const val MIN_VALID_TOKENIZER_BYTES = 5L * 1024L * 1024L  // ~17.1 MB docelowo
    private const val FALLBACK_TOTAL_BYTES = 135L * 1024L * 1024L

    private const val URL_TOKENIZER_JSON =
        "https://huggingface.co/Xenova/multilingual-e5-small/resolve/main/tokenizer.json?download=true"

    private const val URL_MODEL_ONNX_Q8 =
        "https://huggingface.co/Xenova/multilingual-e5-small/resolve/main/onnx/model_quantized.onnx?download=true"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArrayList<(ModelDownloadSnapshot) -> Unit>()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @Volatile
    var isDownloading: Boolean = false
        private set

    @Volatile
    private var cancelRequested: Boolean = false

    @Volatile
    var lastProgressPercent: Int = 0
        private set

    @Volatile
    var lastStatusMessage: String = "Model niepobrany (~135 MB)"
        private set

    private var activeJob: Job? = null

    fun addListener(listener: (ModelDownloadSnapshot) -> Unit) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: (ModelDownloadSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun modelDir(context: Context): File =
        File(context.applicationContext.filesDir, MODEL_SUBDIR).apply { mkdirs() }

    fun getModelDir(context: Context): File = modelDir(context)

    fun modelOnnxFile(context: Context): File =
        File(modelDir(context), FILE_ONNX)

    fun getOnnxModelFile(context: Context): File = modelOnnxFile(context)

    fun tokenizerJsonFile(context: Context): File =
        File(modelDir(context), FILE_TOKENIZER)

    fun getTokenizerFile(context: Context): File = tokenizerJsonFile(context)

    fun anchorCacheFile(context: Context): File =
        File(modelDir(context), FILE_ANCHORS_CACHE)

    fun getAnchorCacheFile(context: Context): File = anchorCacheFile(context)

    fun learnedVectorsFile(context: Context): File =
        File(modelDir(context), FILE_LEARNED_VECTORS)

    fun getLearnedVectorsFile(context: Context): File = learnedVectorsFile(context)

    fun isModelDownloaded(context: Context): Boolean {
        val onnx = modelOnnxFile(context)
        val tok = tokenizerJsonFile(context)
        return onnx.exists() && onnx.length() >= MIN_VALID_ONNX_BYTES &&
            tok.exists() && tok.length() >= MIN_VALID_TOKENIZER_BYTES
    }

    fun isModelDownloadedAndValid(context: Context): Boolean =
        isModelDownloaded(context)

    fun isSemanticAiEnabled(context: Context): Boolean {
        if (!isModelDownloaded(context)) return false
        val prefs = context.applicationContext.getSharedPreferences(PREF_AI_CFG, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AI_ENABLED, true)
    }

    fun isSemanticEnabled(context: Context): Boolean =
        isSemanticAiEnabled(context)

    fun setSemanticAiEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREF_AI_CFG, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AI_ENABLED, enabled)
            .apply()
        if (!enabled) {
            runCatching { JoiSemanticEngine.unloadEngine() }
        }
        notifyListeners(context.applicationContext, null)
    }

    fun setSemanticEnabled(context: Context, enabled: Boolean) {
        setSemanticAiEnabled(context, enabled)
    }

    fun getDownloadedSizeBytes(context: Context): Long {
        val dir = modelDir(context)
        val files = dir.listFiles() ?: return 0L
        var sum = 0L
        for (f in files) {
            if (f.isFile) sum += f.length()
        }
        return sum
    }

    fun getDownloadedSizeMb(context: Context): String {
        val mb = getDownloadedSizeBytes(context).toDouble() / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    fun deleteModel(context: Context) {
        cancelDownload()
        runCatching { JoiSemanticEngine.unloadEngine() }
        val app = context.applicationContext
        val dir = modelDir(app)
        dir.listFiles()?.forEach { f -> runCatching { f.delete() } }
        lastProgressPercent = 0
        lastStatusMessage = "Model usunięty z pamięci"
        notifyListeners(app, null)
    }

    fun cancelDownload() {
        cancelRequested = true
        activeJob?.cancel()
        activeJob = null
        isDownloading = false
        lastStatusMessage = "Pobieranie anulowane"
    }

    fun startDownload(
        context: Context,
        onProgress: (Int, String) -> Unit = { _, _ -> },
        onComplete: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        val app = context.applicationContext
        if (isDownloading) return

        if (isModelDownloaded(app)) {
            lastProgressPercent = 100
            lastStatusMessage = "Model gotowy offline (${getDownloadedSizeMb(app)})"
            mainHandler.post { onComplete(true, lastStatusMessage) }
            notifyListeners(app, null)
            return
        }

        cancelRequested = false
        isDownloading = true
        lastProgressPercent = 1
        lastStatusMessage = "Łączenie z repozytorium modelu..."
        notifyListeners(app, null)

        activeJob = ioScope.launch {
            try {
                cleanupPartFiles(app)

                val tokTarget = tokenizerJsonFile(app)
                val onnxTarget = modelOnnxFile(app)

                val tokExpected = probeContentLength(URL_TOKENIZER_JSON, 17L * 1024L * 1024L)
                val onnxExpected = probeContentLength(URL_MODEL_ONNX_Q8, 118L * 1024L * 1024L)
                val grandTotal = (tokExpected + onnxExpected).coerceAtLeast(FALLBACK_TOTAL_BYTES)

                var cumulativeDone = 0L

                // 1. Pobieranie tokenizer.json
                if (!tokTarget.exists() || tokTarget.length() < MIN_VALID_TOKENIZER_BYTES) {
                    val okTok = downloadSingleFileStreaming(
                        app = app,
                        url = URL_TOKENIZER_JSON,
                        destFile = tokTarget,
                        minValidBytes = MIN_VALID_TOKENIZER_BYTES,
                        label = "Pobieranie słownika PL/EN",
                        alreadyDoneBeforeFile = cumulativeDone,
                        grandTotalBytes = grandTotal,
                        onProgressUi = onProgress
                    )
                    if (!okTok) return@launch
                }
                cumulativeDone += tokTarget.length()

                // 2. Pobieranie model_quantized.onnx
                if (!onnxTarget.exists() || onnxTarget.length() < MIN_VALID_ONNX_BYTES) {
                    val okOnnx = downloadSingleFileStreaming(
                        app = app,
                        url = URL_MODEL_ONNX_Q8,
                        destFile = onnxTarget,
                        minValidBytes = MIN_VALID_ONNX_BYTES,
                        label = "Pobieranie sieci neuronowej ONNX",
                        alreadyDoneBeforeFile = cumulativeDone,
                        grandTotalBytes = grandTotal,
                        onProgressUi = onProgress
                    )
                    if (!okOnnx) return@launch
                }

                // Włącz warstwę Mikro AI od razu po udanym pobraniu
                app.getSharedPreferences(PREF_AI_CFG, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AI_ENABLED, true)
                    .apply()

                isDownloading = false
                lastProgressPercent = 100
                val summary = "Gotowe (${getDownloadedSizeMb(app)})"
                lastStatusMessage = summary
                notifyListeners(app, null)
                mainHandler.post { onComplete(true, summary) }
            } catch (t: Throwable) {
                cleanupPartFiles(app)
                isDownloading = false
                val errMsg = if (cancelRequested) {
                    "Anulowano pobieranie"
                } else {
                    t.message ?: "Błąd połączenia podczas pobierania modelu"
                }
                lastStatusMessage = errMsg
                notifyListeners(app, errMsg)
                mainHandler.post { onComplete(false, errMsg) }
            }
        }
    }

    private fun downloadSingleFileStreaming(
        app: Context,
        url: String,
        destFile: File,
        minValidBytes: Long,
        label: String,
        alreadyDoneBeforeFile: Long,
        grandTotalBytes: Long,
        onProgressUi: (Int, String) -> Unit
    ): Boolean {
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        if (partFile.exists()) partFile.delete()

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "2049-Audio-Android/4.5")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Serwer zwrócił kod HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IllegalStateException("Pusta odpowiedź serwera")
            val input = body.byteStream()
            val out = FileOutputStream(partFile)

            val buffer = ByteArray(32 * 1024)
            var fileWritten = 0L
            var lastUiEmitMs = 0L

            try {
                while (true) {
                    if (cancelRequested || !isDownloading) {
                        out.close()
                        partFile.delete()
                        return false
                    }
                    val readCount: Int = input.read(buffer)
                    if (readCount == -1) break

                    out.write(buffer, 0, readCount)
                    fileWritten += readCount.toLong()

                    val now = System.currentTimeMillis()
                    if (now - lastUiEmitMs >= 180L) {
                        lastUiEmitMs = now
                        val totalNow = alreadyDoneBeforeFile + fileWritten
                        val pct = ((totalNow * 100L) / grandTotalBytes).toInt().coerceIn(1, 99)
                        val mbDone = totalNow.toDouble() / (1024.0 * 1024.0)
                        val mbTotal = grandTotalBytes.toDouble() / (1024.0 * 1024.0)
                        val msg = String.format(Locale.US, "%s: %.1f / %.0f MB", label, mbDone, mbTotal)

                        lastProgressPercent = pct
                        lastStatusMessage = msg
                        notifyListeners(app, null, totalNow, grandTotalBytes)
                        mainHandler.post { onProgressUi(pct, msg) }
                    }
                }
                out.flush()
            } finally {
                runCatching { out.close() }
                runCatching { input.close() }
            }
        }

        if (partFile.length() < minValidBytes) {
            val badLen = partFile.length()
            partFile.delete()
            throw IllegalStateException("Pobrany plik ${destFile.name} jest niekompletny ($badLen B)")
        }

        if (destFile.exists()) destFile.delete()
        if (!partFile.renameTo(destFile)) {
            partFile.copyTo(destFile, overwrite = true)
            partFile.delete()
        }
        return true
    }

    private fun probeContentLength(url: String, fallbackBytes: Long): Long {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", "2049-Audio-Android/4.5")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                if (len > 1_000_000L) len else fallbackBytes
            }
        }.getOrDefault(fallbackBytes)
    }

    private fun cleanupPartFiles(app: Context) {
        val dir = modelDir(app)
        dir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".part")) {
                runCatching { f.delete() }
            }
        }
    }

    private fun notifyListeners(
        app: Context,
        errorMsg: String?,
        downloadedOverride: Long = -1L,
        totalOverride: Long = -1L
    ) {
        val ready = isModelDownloaded(app)
        val dlBytes = if (downloadedOverride >= 0L) downloadedOverride else getDownloadedSizeBytes(app)
        val totBytes = if (totalOverride > 0L) totalOverride else FALLBACK_TOTAL_BYTES
        val snap = ModelDownloadSnapshot(
            isDownloading = isDownloading,
            isReady = ready,
            progressPercent = if (ready && !isDownloading) 100 else lastProgressPercent,
            downloadedBytes = dlBytes,
            totalBytes = totBytes,
            statusMessage = lastStatusMessage,
            errorMessage = errorMsg
        )
        mainHandler.post {
            for (cb in listeners) {
                runCatching { cb.invoke(snap) }
            }
        }
    }
}
