package pl.majsterradio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.LongBuffer
import java.util.Locale
import kotlin.math.sqrt

/**
 * Silnik wektorowy JOI 4.5 A2 „Mikro AI” (ONNX Runtime 384D Offline).
 *
 * Architektura bezpieczeństwa (zgodnie z ustaleniami):
 * 1) Strażnik Negacji i Kontrastu (`evaluateNegationOrContrast`) — wyłapuje „nie ściszaj”,
 *    „zostaw tak jak jest” oraz zdania typu „nie radio tylko podcast X” przed wektorami,
 * 2) Lokalny model `multilingual-e5-small` (ONNX int8) z mean-poolingiem i normalizacją L2,
 * 3) Binarny cache wektorów wzorcowych na dysku (`intent_anchors_v1.bin`) — start w < 5 ms,
 * 4) Bramka Pewności (`MIN_ACCEPT_SCORE`) oraz Marginesu Niepewności (`MIN_INTENT_MARGIN`) —
 *    gdy dwie różne intencje wychodzą prawie równo, JOI prosi o doprecyzowanie zamiast zgadywać,
 * 5) Wektorowa Pamięć Trybu Nauki — dopisanie poprawki w aplikacji natychmiast liczy jej wektor
 *    i uczy JOI całej grupy podobnych znaczeniowo sformułowań.
 */
object JoiSemanticEngine {

    private const val TAG = "JoiSemanticEngine"
    private const val EMBEDDING_DIM = 384
    private const val CACHE_MAGIC_HEADER = 0x4A4F4934 // "JOI4"
    private const val LEARNED_EXAMPLES_FILE = "learned_semantic_examples_v1.json"

    // Progi skalibrowane pod rozkład cosinusowy modelu multilingual-e5-small (z prefiksem "query: ")
    private const val MIN_ACCEPT_SCORE = 0.842f
    private const val HIGH_CONFIDENCE_BYPASS_MARGIN_SCORE = 0.895f
    private const val MIN_INTENT_MARGIN = 0.018f
    private const val BORDERLINE_ASK_FLOOR = 0.805f

    sealed class NegationGuardResult {
        data object PassThrough : NegationGuardResult()
        data class BlockedCancel(val spokenReply: String, val reason: String) : NegationGuardResult()
        data class RewrittenPositiveClause(val extractedCommand: String, val note: String) : NegationGuardResult()
    }

    sealed class SemanticClassification {
        data object EngineUnavailable : SemanticClassification()
        data object BelowThreshold : SemanticClassification()

        data class ConfidentHit(
            val intent: JoiIntentKey,
            val canonicalCommand: String,
            val matchedExampleText: String,
            val similarity: Float,
            val runnerUpIntent: JoiIntentKey?,
            val margin: Float,
            val fromUserLearnedMemory: Boolean,
            val latencyMs: Long
        ) : SemanticClassification()

        data class AmbiguousNearTie(
            val topIntent: JoiIntentKey,
            val runnerUpIntent: JoiIntentKey?,
            val similarity: Float,
            val margin: Float,
            val spokenClarification: String,
            val latencyMs: Long
        ) : SemanticClassification()
    }

    private data class AnchorSpec(
        val intent: JoiIntentKey,
        val canonicalCommand: String,
        val samplePhrase: String,
        val fromUserLearned: Boolean = false
    )

    private data class EmbeddedAnchor(
        val spec: AnchorSpec,
        val vector: FloatArray
    )

    private val initMutex = Mutex()

    @Volatile private var ortEnv: OrtEnvironment? = null
    @Volatile private var ortSession: OrtSession? = null
    @Volatile private var tokenizer: JoiUnigramTokenizer? = null
    @Volatile private var builtInAnchors: List<EmbeddedAnchor> = emptyList()
    @Volatile private var learnedAnchors: MutableList<EmbeddedAnchor> = mutableListOf()
    @Volatile private var loadedModelFileLength: Long = -1L

    fun isReadyInMemory(): Boolean =
        ortSession != null && tokenizer != null && builtInAnchors.isNotEmpty()

    /**
     * Zwalnia sesję ONNX z RAM-u (np. po usunięciu modelu w Ustawieniach).
     */
    fun unloadEngine() {
        runCatching { ortSession?.close() }
        ortSession = null
        tokenizer = null
        builtInAnchors = emptyList()
        learnedAnchors.clear()
        loadedModelFileLength = -1L
    }

    // =========================================================================
    // WARSTWA 0: STRAŻNIK NEGACJI I ZDAŃ PRZECIWSTAWNYCH („NIE X TYLKO Y”)
    // =========================================================================

    fun evaluateNegationOrContrast(rawPhrase: String): NegationGuardResult {
        val f = JoiPolishGrammarCatalog.stripLeadingFillers(
            JoiPolishGrammarCatalog.foldPl(rawPhrase)
        )
        if (f.isBlank()) return NegationGuardResult.PassThrough

        // Wyjątki, gdzie „nie ...” jest właściwą komendą (np. „nie wyłączaj” = anuluj timer snu)
        if (f == "nie wylaczaj" || f.startsWith("nie wylaczaj radia") || f.startsWith("nie usypiaj")) {
            return NegationGuardResult.PassThrough
        }

        // 1. Zdania przeciwstawne: „nie radio tylko podcast X” / „zamiast radia włącz podcast X”
        if (f.startsWith("zamiast ")) {
            val pivotMarkers = listOf(" wlacz ", " pusc ", " odpal ", " daj ", " przejdz na ")
            for (pm in pivotMarkers) {
                val idx = f.indexOf(pm)
                if (idx > 6) {
                    val positive = f.substring(idx + 1).trim()
                    if (positive.length >= 3) {
                        return NegationGuardResult.RewrittenPositiveClause(
                            extractedCommand = positive,
                            note = "Kontrast 'zamiast X -> Y'"
                        )
                    }
                }
            }
        }

        if (f.startsWith("nie ") && (f.contains(" tylko ") || f.contains(" ale ") || f.contains(" lecz "))) {
            val sep = listOf(" tylko ", " ale ", " lecz ").first { f.contains(it) }
            val positivePart = f.substringAfter(sep).trim()
            if (positivePart.length >= 3) {
                val normalizedCmd = if (JoiPolishGrammarCatalog.playVerbs.any { positivePart.startsWith("$it ") }) {
                    positivePart
                } else {
                    "wlacz $positivePart"
                }
                return NegationGuardResult.RewrittenPositiveClause(
                    extractedCommand = normalizedCmd,
                    note = "Kontrast 'nie X tylko Y'"
                )
            }
        }

        // 2. Bezpośredni zakaz wykonania akcji (wektorowo bardzo bliski komendzie twierdzącej!)
        val negatedActionPrefixes = listOf(
            "nie sciszaj", "nie przysciszaj", "nie zmniejszaj glos",
            "nie podglasniaj", "nie zglasniaj", "nie rob glosniej", "nie rob ciszej",
            "nie przewijaj", "nie cofaj", "nie przeskakuj",
            "nie przelaczaj", "nie zmieniaj", "nie ruszaj",
            "nie zatrzymuj", "nie pauzuj", "nie wylaczaj tego",
            "zostaw tak jak jest", "nic nie zmieniaj", "jednak nie", "cofnij polecenie"
        )
        if (negatedActionPrefixes.any { f == it || f.startsWith("$it ") }) {
            return NegationGuardResult.BlockedCancel(
                spokenReply = "Dobrze, zostawiam bez zmian.",
                reason = "Strażnik negacji zablokował zaprzeczoną akcję: „$rawPhrase”"
            )
        }

        return NegationGuardResult.PassThrough
    }

    // =========================================================================
    // INICJALIZACJA ONNX + CACHE WEKTORÓW NA DYSKU
    // =========================================================================

    suspend fun ensureLoaded(context: Context): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!JoiSemanticModelManager.isSemanticEnabled(app) ||
            !JoiSemanticModelManager.isModelDownloadedAndValid(app)
        ) {
            return@withContext false
        }

        val onnxFile = JoiSemanticModelManager.getOnnxModelFile(app)
        val tokFile = JoiSemanticModelManager.getTokenizerFile(app)
        if (isReadyInMemory() && loadedModelFileLength == onnxFile.length()) {
            return@withContext true
        }

        initMutex.withLock {
            if (isReadyInMemory() && loadedModelFileLength == onnxFile.length()) {
                return@withLock true
            }
            try {
                unloadEngine()
                val loadedTok = JoiUnigramTokenizer.loadFromFile(tokFile)
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setIntraOpNumThreads(2)
                }
                val session = env.createSession(onnxFile.absolutePath, opts)

                ortEnv = env
                ortSession = session
                tokenizer = loadedTok
                loadedModelFileLength = onnxFile.length()

                builtInAnchors = loadOrBuildDefaultAnchors(app, env, session, loadedTok)
                learnedAnchors = loadLearnedAnchorsFromDisk(app, env, session, loadedTok)
                true
            } catch (t: Throwable) {
                Log.e(TAG, "Nie udało się uruchomić silnika ONNX JOI 4.5", t)
                unloadEngine()
                false
            }
        }
    }

    // =========================================================================
    // KLASYFIKACJA SEMANTYCZNA WYPOWIEDZI Z BRAMKĄ PEWNOŚCI I MARGINESU
    // =========================================================================

    suspend fun classifyUtterance(
        context: Context,
        rawUtterance: String
    ): SemanticClassification = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        if (!ensureLoaded(context)) {
            return@withContext SemanticClassification.EngineUnavailable
        }

        val env = ortEnv ?: return@withContext SemanticClassification.EngineUnavailable
        val session = ortSession ?: return@withContext SemanticClassification.EngineUnavailable
        val tok = tokenizer ?: return@withContext SemanticClassification.EngineUnavailable

        val queryVec = computeEmbeddingInternal(env, session, tok, rawUtterance)
            ?: return@withContext SemanticClassification.EngineUnavailable

        // Łączymy wbudowane kotwice i przykłady wyuczone przez użytkownika
        val allCandidates = ArrayList<EmbeddedAnchor>(builtInAnchors.size + learnedAnchors.size)
        allCandidates.addAll(learnedAnchors)
        allCandidates.addAll(builtInAnchors)

        // Wyznaczamy najlepszy wynik dla każdej unikalnej intencji (lub komendy kanonicznej)
        var bestAnchor: EmbeddedAnchor? = null
        var bestScore = -1f
        var secondIntent: JoiIntentKey? = null
        var secondScore = -1f

        val bestPerIntent = HashMap<JoiIntentKey, Pair<EmbeddedAnchor, Float>>()
        for (anchor in allCandidates) {
            val sim = dotProductNormalized(queryVec, anchor.vector)
            val prev = bestPerIntent[anchor.spec.intent]
            if (prev == null || sim > prev.second) {
                bestPerIntent[anchor.spec.intent] = anchor to sim
            }
        }

        for ((intentKey, pair) in bestPerIntent) {
            val (anch, sc) = pair
            if (sc > bestScore) {
                if (bestAnchor != null && bestAnchor.spec.intent != intentKey) {
                    secondIntent = bestAnchor.spec.intent
                    secondScore = bestScore
                }
                bestScore = sc
                bestAnchor = anch
            } else if (sc > secondScore && bestAnchor?.spec?.intent != intentKey) {
                secondScore = sc
                secondIntent = intentKey
            }
        }

        val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val winner = bestAnchor ?: return@withContext SemanticClassification.BelowThreshold
        val margin = if (secondScore > 0f) (bestScore - secondScore) else 1.0f

        // Wyuczone przez samego użytkownika zwroty mają delikatnie niższy próg akceptacji
        val effectiveMinScore = if (winner.spec.fromUserLearned) 0.828f else MIN_ACCEPT_SCORE

        if (bestScore >= effectiveMinScore) {
            // Jeśli dwie różne intencje są niemal na remisie (i wynik nie jest bardzo wysoki) -> dopytaj!
            if (margin < MIN_INTENT_MARGIN && bestScore < HIGH_CONFIDENCE_BYPASS_MARGIN_SCORE) {
                return@withContext SemanticClassification.AmbiguousNearTie(
                    topIntent = winner.spec.intent,
                    runnerUpIntent = secondIntent,
                    similarity = bestScore,
                    margin = margin,
                    spokenClarification = "Nie mam stuprocentowej pewności — powtórz proszę krócej komendę.",
                    latencyMs = latencyMs
                )
            }

            return@withContext SemanticClassification.ConfidentHit(
                intent = winner.spec.intent,
                canonicalCommand = winner.spec.canonicalCommand,
                matchedExampleText = winner.spec.samplePhrase,
                similarity = bestScore,
                runnerUpIntent = secondIntent,
                margin = margin,
                fromUserLearnedMemory = winner.spec.fromUserLearned,
                latencyMs = latencyMs
            )
        }

        if (bestScore >= BORDERLINE_ASK_FLOOR) {
            return@withContext SemanticClassification.AmbiguousNearTie(
                topIntent = winner.spec.intent,
                runnerUpIntent = secondIntent,
                similarity = bestScore,
                margin = margin,
                spokenClarification = "Nie dosłyszałam dokładnie polecenia — powtórz proszę innymi słowami.",
                latencyMs = latencyMs
            )
        }

        SemanticClassification.BelowThreshold
    }

    /**
     * Dopisuje nową parę (wypowiedź użytkownika -> docelowa komenda kanoniczna) do pamięci wektorowej.
     * Dzięki temu pojedyncza poprawka w Trybie Nauki od razu generalizuje na podobne zdania!
     */
    suspend fun learnUserSemanticExample(
        context: Context,
        heardPhrase: String,
        targetCanonicalCommand: String,
        resolvedIntent: JoiIntentKey
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanHeard = heardPhrase.trim()
        val cleanTarget = targetCanonicalCommand.trim()
        if (cleanHeard.length < 3 || cleanTarget.length < 2) return@withContext false

        val app = context.applicationContext
        saveLearnedRecordJson(app, cleanHeard, cleanTarget, resolvedIntent)

        if (ensureLoaded(app)) {
            val env = ortEnv ?: return@withContext true
            val session = ortSession ?: return@withContext true
            val tok = tokenizer ?: return@withContext true
            val vec = computeEmbeddingInternal(env, session, tok, cleanHeard)
            if (vec != null) {
                val spec = AnchorSpec(
                    intent = resolvedIntent,
                    canonicalCommand = cleanTarget,
                    samplePhrase = cleanHeard,
                    fromUserLearned = true
                )
                learnedAnchors.removeAll {
                    it.spec.samplePhrase.equals(cleanHeard, ignoreCase = true)
                }
                learnedAnchors.add(0, EmbeddedAnchor(spec, vec))
            }
        }
        true
    }

    fun getLearnedSemanticCount(context: Context): Int {
        val f = File(JoiSemanticModelManager.getModelDir(context), LEARNED_EXAMPLES_FILE)
        if (!f.exists()) return 0
        return runCatching { JSONArray(f.readText(Charsets.UTF_8)).length() }.getOrDefault(0)
    }

    // =========================================================================
    // NISKOPOZIOMOWA INFERENCJA ONNX + MEAN POOLING + NORMALIZACJA L2
    // =========================================================================

    private fun computeEmbeddingInternal(
        env: OrtEnvironment,
        session: OrtSession,
        tok: JoiUnigramTokenizer,
        rawText: String
    ): FloatArray? {
        val encoded = tok.encodeQuery(rawText, maxSeqLength = 80)
        val seqLen = encoded.inputIds.size.toLong()
        val shape = longArrayOf(1L, seqLen)

        val inputs = HashMap<String, OnnxTensor>(3)
        return try {
            val names = session.inputNames
            if ("input_ids" in names) {
                inputs["input_ids"] = OnnxTensor.createTensor(env, LongBuffer.wrap(encoded.inputIds), shape)
            }
            if ("attention_mask" in names) {
                inputs["attention_mask"] = OnnxTensor.createTensor(env, LongBuffer.wrap(encoded.attentionMask), shape)
            }
            if ("token_type_ids" in names) {
                val zeros = LongArray(encoded.inputIds.size)
                inputs["token_type_ids"] = OnnxTensor.createTensor(env, LongBuffer.wrap(zeros), shape)
            }

            session.run(inputs).use { results ->
                if (results.size() == 0) return null
                val firstVal = results[0].value
                val pooled = extractAndMeanPool(firstVal, encoded.attentionMask) ?: return null
                normalizeL2InPlace(pooled)
                pooled
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Błąd inferencji ONNX dla: $rawText", t)
            null
        } finally {
            inputs.values.forEach { runCatching { it.close() } }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractAndMeanPool(rawOutput: Any?, attentionMask: LongArray): FloatArray? {
        if (rawOutput !is Array<*> || rawOutput.isEmpty()) return null
        val firstBatch = rawOutput[0] ?: return null

        // Przypadek A: [1, seq_len, hidden_dim] (standard w Xenova/multilingual-e5-small)
        if (firstBatch is Array<*> && firstBatch.isNotEmpty() && firstBatch[0] is FloatArray) {
            val tokenMatrix = firstBatch as Array<FloatArray>
            val dim = tokenMatrix[0].size
            val sumVec = FloatArray(dim)
            var validTokens = 0f

            val limit = tokenMatrix.size.coerceAtMost(attentionMask.size)
            for (t in 0 until limit) {
                if (attentionMask[t] == 1L) {
                    val row = tokenMatrix[t]
                    for (d in 0 until dim) {
                        sumVec[d] += row[d]
                    }
                    validTokens += 1f
                }
            }
            if (validTokens > 0f) {
                val inv = 1f / validTokens
                for (d in 0 until dim) sumVec[d] *= inv
            }
            return sumVec
        }

        // Przypadek B: [1, hidden_dim] (modele z wbudowaną warstwą poolingową)
        if (firstBatch is FloatArray) {
            return firstBatch.copyOf()
        }

        return null
    }

    private fun normalizeL2InPlace(vec: FloatArray) {
        var normSq = 0.0
        for (v in vec) normSq += (v * v).toDouble()
        val norm = sqrt(normSq).toFloat()
        if (norm > 1e-9f) {
            val inv = 1f / norm
            for (i in vec.indices) vec[i] *= inv
        }
    }

    private fun dotProductNormalized(a: FloatArray, b: FloatArray): Float {
        val len = a.size.coerceAtMost(b.size)
        var sum = 0f
        for (i in 0 until len) {
            sum += a[i] * b[i]
        }
        return sum
    }

    // =========================================================================
    // PAMIĘĆ KOTWIC SEMANTYCZNYCH (CACHE BINARNY + REJESTR UCZENIA UŻYTKOWNIKA)
    // =========================================================================

    private fun loadOrBuildDefaultAnchors(
        context: Context,
        env: OrtEnvironment,
        session: OrtSession,
        tok: JoiUnigramTokenizer
    ): List<EmbeddedAnchor> {
        val specs = buildDefaultPolishSemanticSpecs()
        val signatureHash = specs.joinToString("|") { "${it.intent.name}:${it.canonicalCommand}:${it.samplePhrase}" }.hashCode()
        val cacheFile = JoiSemanticModelManager.getAnchorCacheFile(context)

        // Próba błyskawicznego wczytania gotowych wektorów z dysku (< 4 ms)
        if (cacheFile.exists() && cacheFile.length() > 512L) {
            runCatching {
                DataInputStream(BufferedInputStream(FileInputStream(cacheFile))).use { dis ->
                    val magic = dis.readInt()
                    val savedHash = dis.readInt()
                    val count = dis.readInt()
                    val dim = dis.readInt()
                    if (magic == CACHE_MAGIC_HEADER && savedHash == signatureHash && count == specs.size && dim == EMBEDDING_DIM) {
                        val restored = ArrayList<EmbeddedAnchor>(count)
                        for (idx in 0 until count) {
                            val vec = FloatArray(dim)
                            for (d in 0 until dim) vec[d] = dis.readFloat()
                            restored.add(EmbeddedAnchor(specs[idx], vec))
                        }
                        return restored
                    }
                }
            }
        }

        // Pierwsze uruchomienie po pobraniu modelu: obliczamy wektory i zapisujemy binarny cache
        val computed = ArrayList<EmbeddedAnchor>(specs.size)
        for (spec in specs) {
            val vec = computeEmbeddingInternal(env, session, tok, spec.samplePhrase)
            if (vec != null && vec.size == EMBEDDING_DIM) {
                computed.add(EmbeddedAnchor(spec, vec))
            }
        }

        if (computed.size == specs.size) {
            runCatching {
                cacheFile.parentFile?.mkdirs()
                DataOutputStream(BufferedOutputStream(FileOutputStream(cacheFile))).use { dos ->
                    dos.writeInt(CACHE_MAGIC_HEADER)
                    dos.writeInt(signatureHash)
                    dos.writeInt(computed.size)
                    dos.writeInt(EMBEDDING_DIM)
                    for (item in computed) {
                        for (v in item.vector) dos.writeFloat(v)
                    }
                    dos.flush()
                }
            }
        }
        return computed
    }

    private fun saveLearnedRecordJson(
        context: Context,
        heardPhrase: String,
        canonicalCmd: String,
        intent: JoiIntentKey
    ) {
        runCatching {
            val dir = JoiSemanticModelManager.getModelDir(context).apply { mkdirs() }
            val file = File(dir, LEARNED_EXAMPLES_FILE)
            val arr = if (file.exists()) {
                runCatching { JSONArray(file.readText(Charsets.UTF_8)) }.getOrDefault(JSONArray())
            } else {
                JSONArray()
            }

            val updated = JSONArray()
            updated.put(
                JSONObject().apply {
                    put("heard", heardPhrase)
                    put("canonical", canonicalCmd)
                    put("intent", intent.name)
                }
            )
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (!obj.optString("heard").equals(heardPhrase, ignoreCase = true) && updated.length() < 250) {
                    updated.put(obj)
                }
            }
            file.writeText(updated.toString(), Charsets.UTF_8)
        }
    }

    private fun loadLearnedAnchorsFromDisk(
        context: Context,
        env: OrtEnvironment,
        session: OrtSession,
        tok: JoiUnigramTokenizer
    ): MutableList<EmbeddedAnchor> {
        val out = mutableListOf<EmbeddedAnchor>()
        val file = File(JoiSemanticModelManager.getModelDir(context), LEARNED_EXAMPLES_FILE)
        if (!file.exists()) return out

        runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val heard = obj.optString("heard").trim()
                val canonical = obj.optString("canonical").trim()
                val intentName = obj.optString("intent").trim()
                val intent = runCatching { JoiIntentKey.valueOf(intentName) }.getOrDefault(JoiIntentKey.UNKNOWN)
                if (heard.isNotBlank() && canonical.isNotBlank() && intent != JoiIntentKey.UNKNOWN) {
                    val vec = computeEmbeddingInternal(env, session, tok, heard)
                    if (vec != null) {
                        out.add(
                            EmbeddedAnchor(
                                AnchorSpec(intent, canonical, heard, fromUserLearned = true),
                                vec
                            )
                        )
                    }
                }
            }
        }
        return out
    }

    /**
     * Zestaw naturalnych, potocznych polskich zdań wzorcowych (szczególnie takich, których nie łapią sztywne słowa kluczowe).
     * Każda kotwica wskazuje na bezpieczną komendę kanoniczną z białej listy `JoiNluRouter`.
     */
    private fun buildDefaultPolishSemanticSpecs(): List<AnchorSpec> = listOf(
        // Głośność — naturalne parafrazy kierowcy i słuchacza
        AnchorSpec(JoiIntentKey.VOLUME_DOWN, "ścisz", "jest zdecydowanie za głośno"),
        AnchorSpec(JoiIntentKey.VOLUME_DOWN, "ścisz", "uszy bolą przykręć to trochę"),
        AnchorSpec(JoiIntentKey.VOLUME_DOWN, "ścisz", "zmniejsz natężenie dźwięku"),
        AnchorSpec(JoiIntentKey.VOLUME_DOWN, "ścisz o połowę", "zrób o połowę ciszej bo rozmawiam"),
        AnchorSpec(JoiIntentKey.VOLUME_UP, "głośniej", "ledwo cokolwiek słychać podkręć"),
        AnchorSpec(JoiIntentKey.VOLUME_UP, "głośniej", "nic nie słyszę daj więcej mocy"),
        AnchorSpec(JoiIntentKey.VOLUME_UP, "głośniej", "zwiększ głośność odtwarzania"),
        AnchorSpec(JoiIntentKey.VOLUME_MUTE, "wycisz", "całkowita cisza wyłącz sam głos"),
        AnchorSpec(JoiIntentKey.VOLUME_UNMUTE, "odcisz", "przywróć dźwięk z powrotem"),

        // Pauza / Wznowienie
        AnchorSpec(JoiIntentKey.PAUSE_STOP, "pauza", "zatrzymaj na chwilę granie"),
        AnchorSpec(JoiIntentKey.PAUSE_STOP, "pauza", "wstrzymaj to zaraz wracam"),
        AnchorSpec(JoiIntentKey.PAUSE_STOP, "pauza", "koniec słuchania na teraz"),
        AnchorSpec(JoiIntentKey.PLAY_RESUME, "wznów", "możesz grać dalej"),
        AnchorSpec(JoiIntentKey.PLAY_RESUME, "wznów", "puść z powrotem to co leciało"),
        AnchorSpec(JoiIntentKey.PLAY_RESUME, "wznów", "kontynuuj odtwarzanie"),

        // Przewijanie i oś czasu podcastu (naturalna mowa potoczna)
        AnchorSpec(JoiIntentKey.SEEK_RELATIVE_BACKWARD, "cofnij o 1 minutę", "uciekło mi ostatnie zdanie cofnij kawałek"),
        AnchorSpec(JoiIntentKey.SEEK_RELATIVE_BACKWARD, "cofnij o 30 sekund", "nie dosłyszałem co przed chwilą powiedział"),
        AnchorSpec(JoiIntentKey.SEEK_RELATIVE_BACKWARD, "cofnij o 2 minuty", "wróć odrobinę wcześniej w tym odcinku"),
        AnchorSpec(JoiIntentKey.SEEK_RELATIVE_FORWARD, "przewiń do przodu o 2 minuty", "przeskocz ten wstęp i reklamy w podcaście"),
        AnchorSpec(JoiIntentKey.SEEK_RELATIVE_FORWARD, "przewiń do przodu o 5 minut", "pomiń ten nudny fragment dalej"),
        AnchorSpec(JoiIntentKey.SEEK_RESTART, "wróć na początek", "puść ten sam odcinek jeszcze raz od samego startu"),

        // Nawigacja między odcinkami i stacjami
        AnchorSpec(JoiIntentKey.PODCAST_PREV_EPISODE, "poprzedni odcinek", "włącz wcześniejszą część tego podcastu"),
        AnchorSpec(JoiIntentKey.PODCAST_PREV_EPISODE, "poprzedni odcinek", "cofnij do starszego odcinka z tej serii"),
        AnchorSpec(JoiIntentKey.PODCAST_NEXT_EPISODE, "następny odcinek", "przejdź do kolejnego odcinka tej audycji"),
        AnchorSpec(JoiIntentKey.PODCAST_RESUME_LAST, "wznów ostatni podcast", "wróć do rozmowy której słuchałem wcześniej"),
        AnchorSpec(JoiIntentKey.RADIO_NEXT, "następna stacja", "zmień na jakąś inną stację radiową bo tu są reklamy"),
        AnchorSpec(JoiIntentKey.RADIO_NEXT, "następna stacja", "przełącz kanał radiowy dalej"),
        AnchorSpec(JoiIntentKey.RADIO_PREV, "poprzednia stacja", "wróć do tamtego radia co grało przed chwilą"),

        // Informacje RDS / co leci / ulubione
        AnchorSpec(JoiIntentKey.RADIO_WHAT_IS_PLAYING, "co teraz gra", "kto wykonuje ten numer w radiu"),
        AnchorSpec(JoiIntentKey.RADIO_WHAT_IS_PLAYING, "co teraz gra", "powiedz jak nazywa się ta piosenka"),
        AnchorSpec(JoiIntentKey.RADIO_RDS_HISTORY, "co leciało przed chwilą", "jaki utwór leciał tu przed momentem"),
        AnchorSpec(JoiIntentKey.RADIO_FAVORITE_ADD, "dodaj do ulubionych", "zapisz tę stację żebym miał ją pod ręką"),
        AnchorSpec(JoiIntentKey.RADIO_PLAY_FAVORITE, "włącz moje ulubione radio", "puść moją ulubioną rozgłośnię"),

        // Tempo mowy i wyłącznik snu
        AnchorSpec(JoiIntentKey.SPEED_FASTER, "przyspiesz", "mówią strasznie wolno podkręć tempo rozmowy"),
        AnchorSpec(JoiIntentKey.SPEED_SLOWER, "zwolnij", "za szybko gadają zwolnij trochę odtwarzanie"),
        AnchorSpec(JoiIntentKey.SPEED_NORMAL, "normalna prędkość", "przywróć zwykłe tempo mówienia"),
        AnchorSpec(JoiIntentKey.SLEEP_TIMER_END_OF_EPISODE, "wyłącz po tym odcinku", "zatrzymaj aplikację jak skończy się ta rozmowa"),

        // Nastrój i klimat muzyczny (gdy użytkownik opisuje nastrój bez słowa „gatunek”)
        AnchorSpec(JoiIntentKey.RADIO_PLAY_BY_GENRE, "włącz radio chillout", "puść coś spokojnego i relaksującego do nocnej jazdy"),
        AnchorSpec(JoiIntentKey.RADIO_PLAY_BY_GENRE, "włącz radio rock", "mam ochotę na mocne gitarowe granie"),
        AnchorSpec(JoiIntentKey.RADIO_PLAY_BY_GENRE, "włącz radio elektroniczna", "daj jakąś energiczną muzykę żeby nie zasnąć za kierownicą"),
        AnchorSpec(JoiIntentKey.RADIO_PLAY_BY_GENRE, "włącz radio wiadomości", "chcę posłuchać świeżych informacji ze świata i kraju"),
        AnchorSpec(JoiIntentKey.RADIO_PLAY_BY_GENRE, "włącz radio lata 80", "zagraj klasyczne przeboje z dawnych lat osiemdziesiątych"),

        // Podobne tematy i Offline
        AnchorSpec(JoiIntentKey.SEARCH_SIMILAR_TOPIC, "odcinek o podobnym temacie", "poszukaj innej rozmowy w podobnym klimacie do tej"),
        AnchorSpec(JoiIntentKey.PODCAST_DOWNLOAD_OFFLINE, "pobierz ten odcinek", "zapisz tę audycję w pamięci telefonu na brak zasięgu"),
        AnchorSpec(JoiIntentKey.PODCAST_PLAY_OFFLINE, "włącz coś z offline", "nie mam internetu puść jakiś pobrany wcześniej odcinek")
    )
}
