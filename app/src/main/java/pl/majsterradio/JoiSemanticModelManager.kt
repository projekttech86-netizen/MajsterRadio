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
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Migawka stanu pobierania modelu lokalnego JOI 4.5 Mikro AI (ONNX int8 + tokenizer).
 */
data class ModelDownloadSnapshot(
    val isDownloading: Boolean,
    val progressPercent: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val statusMessage: String,
    val isReady: Boolean
)

/**
 * Menedżer pobierania i pamięci plików lokalnego modelu wektorowego JOI 4.5 Mikro AI
 * (Xenova/multilingual-e5-small ONNX int8 + tokenizer.json, 384D, 100% offline, zero API).
 */
object JoiSemanticModelManager {

    private const val PREF_NAME = "k2049_joi_micro_ai_45_prefs"
    private const val KEY_AI_ENABLED = "semantic_ai_enabled"

    private const val MODEL_DIR_NAME = "joi_micro_ai_e5_small"
    private const val FILE_TOKENIZER = "tokenizer.json"
    private const val FILE_ONNX = "model_quantized.onnx"
    private const val FILE_ANCHORS_CACHE = "intent_anchors_v1.bin"
    private const val FILE_LEARNED_VECTORS = "user_learned_vectors_v1.json"

    // Publiczne wagi int8 z HuggingFace (bez kluczy API i bez tokenów autoryzacyjnych)
    private const val URL_TOKENIZER =
        "https://huggingface.co/Xenova/multilingual-e5-small/resolve/main/tokenizer.json?download=true"
    private const val URL_MODEL_ONNX =
        "https://huggingface.co/Xenova/multilingual-e5-small/resolve/main/onnx/model_quantized.onnx?download=true"

    private const val MIN_VALID_TOKENIZER_BYTES = 5_000_000L
    private const val MIN_VALID_ONNX_BYTES = 50_000_000L
    private const val EXPECTED_TOTAL_BYTES = 135_000_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val listeners = CopyOnWriteArrayList<(ModelDownloadSnapshot) -> Unit>()

    @Volatile
    var isDownloading: Boolean = false
        private set

    @Volatile
    var lastProgressPercent: Int = 0
        private set

    @Volatile
    var lastStatusMessage: String = "Gotowy"
        private set

    @Volatile
    private var cancelRequested: Boolean = false

    private var activeDownloadJob: Job? = null

    fun getModelDir(context: Context): File =
        File(context.applicationContext.filesDir, MODEL_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }

    fun getTokenizerJsonFile(context: Context): File =
        File(getModelDir(context), FILE_TOKENIZER)

    fun getModelOnnxFile(context: Context): File =
        File(getModelDir(context), FILE_ONNX)

    fun getAnchorsCacheFile(context: Context): File =
        File(getModelDir(context), FILE_ANCHORS_CACHE)

    fun getLearnedVectorsFile(context: Context): File =
        File(getModelDir(context), FILE_LEARNED_VECTORS)

    fun isModelDownloaded(context: Context): Boolean {
        val tok = getTokenizerJsonFile(context)
        val onnx = getModelOnnxFile(context)
        return tok.exists() && tok.length() >= MIN_VALID_TOKENIZER_BYTES &&
            onnx.exists() && onnx.length() >= MIN_VALID_ONNX_BYTES
    }

    fun isSemanticAiEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AI_ENABLED, true)
    }

    fun setSemanticAiEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AI_ENABLED, enabled)
            .apply()
        notifyListeners(context.applicationContext)
    }

    fun getDownloadedSizeMb(context: Context): String {
        val dir = getModelDir(context)
        val files = dir.listFiles() ?: return "0.0 MB"
        var bytes = 0L
        for (f in files) {
            if (f.isFile) bytes += f.length()
        }
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    fun addListener(listener: (ModelDownloadSnapshot) -> Unit) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: (ModelDownloadSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun cancelDownload() {
        cancelRequested = true
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        isDownloading = false
        lastStatusMessage = "Anulowano pobieranie"
    }

    fun deleteModel(context: Context) {
        cancelDownload()
        val appCtx = context.applicationContext
        val dir = getModelDir(appCtx)
        dir.listFiles()?.forEach { f ->
            // Zostawiamy wyuczone wektory użytkownika, kasujemy ciężkie wagi i cache bazowy
            if (f.name != FILE_LEARNED_VECTORS) {
                runCatching { f.delete() }
            }
        }
        lastProgressPercent = 0
        lastStatusMessage = "Usunięto pliki modelu"
        notifyListeners(appCtx)
    }

    fun startDownload(
        context: Context,
        onProgress: (Int, String) -> Unit = { _, _ -> },
        onComplete: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        val appCtx = context.applicationContext
        if (isDownloading) return

        if (isModelDownloaded(appCtx)) {
            onProgress(100, "Model jest już pobrany")
            onComplete(true, "Model gotowy")
            return
        }

        cancelRequested = false
        isDownloading = true
        lastProgressPercent = 0
        lastStatusMessage = "Inicjalizacja pobierania..."
        notifyListeners(appCtx)

        activeDownloadJob = downloadScope.launch {
            try {
                cleanupPartFiles(appCtx)

                // Etap 1/2: Pobranie słownika SentencePiece Unigram (tokenizer.json ~17.1 MB)
                val tokDest = getTokenizerJsonFile(appCtx)
                var tokBytesFinal = tokDest.length()
                if (!tokDest.exists() || tokDest.length() < MIN_VALID_TOKENIZER_BYTES) {
                    tokBytesFinal = downloadSingleFileBlocking(
                        ctx = appCtx,
                        url = URL_TOKENIZER,
                        destFile = tokDest,
                        minValidBytes = MIN_VALID_TOKENIZER_BYTES,
                        alreadyDownloadedBefore = 0L,
                        grandTotalEstimate = EXPECTED_TOTAL_BYTES,
                        stageLabel = "Pobieranie słownika PL/EN (1/2)",
                        onProgress = onProgress
                    )
                }

                if (cancelRequested) {
                    throw IOException("Pobieranie przerwane przez użytkownika")
                }

                // Etap 2/2: Pobranie skwantyzowanych wag ONNX int8 (~118 MB)
                val onnxDest = getModelOnnxFile(appCtx)
                if (!onnxDest.exists() || onnxDest.length() < MIN_VALID_ONNX_BYTES) {
                    downloadSingleFileBlocking(
                        ctx = appCtx,
                        url = URL_MODEL_ONNX,
                        destFile = onnxDest,
                        minValidBytes = MIN_VALID_ONNX_BYTES,
                        alreadyDownloadedBefore = tokBytesFinal,
                        grandTotalEstimate = EXPECTED_TOTAL_BYTES,
                        stageLabel = "Pobieranie sieci neuronowej ONNX (2/2)",
                        onProgress = onProgress
                    )
                }

                // Wymuszenie świeżego przeliczenia kotwic przy pierwszym starcie nowego modelu
                runCatching { getAnchorsCacheFile(appCtx).delete() }

                isDownloading = false
                lastProgressPercent = 100
                lastStatusMessage = "Pobrano i zweryfikowano (${getDownloadedSizeMb(appCtx)})"
                notifyListeners(appCtx)

                mainHandler.post {
                    onProgress(100, lastStatusMessage)
                    onComplete(true, lastStatusMessage)
                }
            } catch (t: Throwable) {
                cleanupPartFiles(appCtx)
                isDownloading = false
                val msg = if (cancelRequested) {
                    "Anulowano pobieranie"
                } else {
                    t.message?.take(120) ?: "Błąd połączenia sieciowego"
                }
                lastStatusMessage = msg
                notifyListeners(appCtx)

                mainHandler.post {
                    onComplete(false, msg)
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun downloadSingleFileBlocking(
        ctx: Context,
        url: String,
        destFile: File,
        minValidBytes: Long,
        alreadyDownloadedBefore: Long,
        grandTotalEstimate: Long,
        stageLabel: String,
        onProgress: (Int, String) -> Unit
    ): Long {
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        if (partFile.exists()) partFile.delete()

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "2049-Android-MicroAI/4.5")
            .build()

        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Serwer zwrócił kod HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("Pusta odpowiedź serwera")
            val contentLen = body.contentLength().coerceAtLeast(0L)
            val effectiveGrandTotal = if (contentLen > 0L && alreadyDownloadedBefore > 0L) {
                (alreadyDownloadedBefore + contentLen).coerceAtLeast(grandTotalEstimate)
            } else {
                grandTotalEstimate
            }

            var fileWritten = 0L
            var lastReportedPct = -1
            val buffer = ByteArray(32 * 1024)

            body.byteStream().use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        if (cancelRequested) {
                            throw IOException("Anulowano pobieranie")
                        }
                        val readCount: Int = input.read(buffer)
                        if (readCount == -1) break

                        output.write(buffer, 0, readCount)
                        fileWritten += readCount.toLong()

                        val combined = alreadyDownloadedBefore + fileWritten
                        val pct = ((combined * 100L) / effectiveGrandTotal)
                            .toInt()
                            .coerceIn(1, 99)

                        if (pct != lastReportedPct) {
                            lastReportedPct = pct
                            val mbNow = combined.toDouble() / (1024.0 * 1024.0)
                            val mbTot = effectiveGrandTotal.toDouble() / (1024.0 * 1024.0)
                            val msg = String.format(
                                Locale.US,
                                "%s (%.1f / %.0f MB)",
                                stageLabel,
                                mbNow,
                                mbTot
                            )
                            updateProgressInternal(ctx, pct, combined, effectiveGrandTotal, msg)
                            onProgress(pct, msg)
                        }
                    }
                    output.flush()
                }
            }

            if (partFile.length() < minValidBytes) {
                val badLen = partFile.length()
                partFile.delete()
                throw IOException("Pobrany plik jest niekompletny ($badLen B)")
            }

            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }
            return destFile.length()
        }
    }

    private fun updateProgressInternal(
        ctx: Context,
        pct: Int,
        downloaded: Long,
        grandTotal: Long,
        message: String
    ) {
        lastProgressPercent = pct
        lastStatusMessage = message
        val snap = ModelDownloadSnapshot(
            isDownloading = isDownloading,
            progressPercent = pct,
            downloadedBytes = downloaded,
            totalBytes = grandTotal,
            statusMessage = message,
            isReady = false
        )
        mainHandler.post {
            for (cb in listeners) {
                runCatching { cb.invoke(snap) }
            }
        }
        // Zachowanie użycia ctx dla spójności cyklu życia
        if (ctx.packageName.isEmpty()) return
    }

    private fun cleanupPartFiles(ctx: Context) {
        val dir = getModelDir(ctx)
        dir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".part")) {
                runCatching { f.delete() }
            }
        }
    }

    private fun notifyListeners(context: Context) {
        val ready = isModelDownloaded(context)
        val snap = ModelDownloadSnapshot(
            isDownloading = isDownloading,
            progressPercent = if (ready) 100 else lastProgressPercent,
            downloadedBytes = if (ready) EXPECTED_TOTAL_BYTES else 0L,
            totalBytes = EXPECTED_TOTAL_BYTES,
            statusMessage = lastStatusMessage,
            isReady = ready
        )
        mainHandler.post {
            for (cb in listeners) {
                runCatching { cb.invoke(snap) }
            }
        }
    }
}
