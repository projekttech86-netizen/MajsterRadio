package pl.majsterradio

import android.util.JsonReader
import android.util.JsonToken
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.text.Normalizer

/**
 * Lekki, niskopoziomowy tokenizer SentencePiece Unigram (XLM-RoBERTa / multilingual-e5-small)
 * czytający pobrany plik `tokenizer.json` strumieniowo bez obciążania pamięci RAM.
 *
 * Realizuje dokładny potok wymagany przez model E5:
 * 1) Normalizacja NFKC + zamiana białych znaków na znacznik SentencePiece `\u2581`,
 * 2) Dodanie obowiązkowego prefiksu `query: ` przed wypowiedzią użytkownika,
 * 3) Podział na pod-słowa algorytmem programowania dynamicznego Viterbiego (max log-likelihood),
 * 4) Otoczenie sekwencji tokenami specjalnymi XLM-RoBERTa: `<s>` (0) ... `</s>` (2).
 */
class JoiUnigramTokenizer private constructor(
    private val pieces: Array<String>,
    private val scores: FloatArray,
    private val tokenToId: HashMap<String, Int>,
    private val bosId: Int,
    private val eosId: Int,
    private val unkId: Int,
    private val maxPieceChars: Int
) {

    data class EncodedInput(
        val inputIds: LongArray,
        val attentionMask: LongArray
    )

    /**
     * Koduje zapytanie użytkownika z wymaganym prefiksem `query: ` dla modeli z rodziny E5.
     */
    fun encodeQuery(rawText: String, maxSeqLength: Int = 96): EncodedInput {
        val clean = rawText.trim()
        val withPrefix = if (clean.startsWith("query:", ignoreCase = true)) {
            clean
        } else {
            "query: $clean"
        }
        return encodeRawText(withPrefix, maxSeqLength)
    }

    fun encodeRawText(text: String, maxSeqLength: Int = 96): EncodedInput {
        val normalized = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC)
            .replace(Regex("\\s+"), " ")
            .trim()

        if (normalized.isEmpty()) {
            return EncodedInput(
                inputIds = longArrayOf(bosId.toLong(), eosId.toLong()),
                attentionMask = longArrayOf(1L, 1L)
            )
        }

        // SentencePiece Metaspace: spacja poprzedzająca każde słowo (łącznie z początkiem zdania)
        val spText = SPIECE_SPACE + normalized.replace(" ", SPIECE_SPACE)
        val subwordIds = viterbiSegment(spText)

        val maxContentTokens = (maxSeqLength - 2).coerceAtLeast(4)
        val clippedCount = subwordIds.size.coerceAtMost(maxContentTokens)
        val totalLen = clippedCount + 2

        val ids = LongArray(totalLen)
        val mask = LongArray(totalLen) { 1L }

        ids[0] = bosId.toLong()
        for (i in 0 until clippedCount) {
            ids[i + 1] = subwordIds[i].toLong()
        }
        ids[totalLen - 1] = eosId.toLong()

        return EncodedInput(inputIds = ids, attentionMask = mask)
    }

    /**
     * Algorytm Viterbiego wyszukujący podział tekstu na pod-słowa o najwyższej sumie log-prawdopodobieństw.
     */
    private fun viterbiSegment(spText: String): IntArray {
        val n = spText.length
        val bestScore = FloatArray(n + 1) { NEG_INF }
        val bestPrev = IntArray(n + 1) { -1 }
        val bestTokenId = IntArray(n + 1) { unkId }
        bestScore[0] = 0f

        var i = 0
        while (i < n) {
            val baseScore = bestScore[i]
            if (baseScore > NEG_INF / 2f) {
                val maxEnd = (i + maxPieceChars).coerceAtMost(n)
                var matchedAny = false

                var end = i + 1
                while (end <= maxEnd) {
                    val sub = spText.substring(i, end)
                    val tokId = tokenToId[sub]
                    if (tokId != null) {
                        matchedAny = true
                        val candScore = baseScore + scores[tokId]
                        if (candScore > bestScore[end]) {
                            bestScore[end] = candScore
                            bestPrev[end] = i
                            bestTokenId[end] = tokId
                        }
                    }
                    end++
                }

                // Fallback dla nieznanego znaku (np. rzadkie emoji / symbol spoza słownika)
                if (!matchedAny) {
                    val step = Character.charCount(spText.codePointAt(i)).coerceAtLeast(1)
                    val fallbackEnd = (i + step).coerceAtMost(n)
                    val unkScore = baseScore - 18.0f
                    if (unkScore > bestScore[fallbackEnd]) {
                        bestScore[fallbackEnd] = unkScore
                        bestPrev[fallbackEnd] = i
                        bestTokenId[fallbackEnd] = unkId
                    }
                }
            }
            i++
        }

        // Odtworzenie ścieżki od końca do początku
        val reversedIds = ArrayList<Int>(32)
        var cur = n
        while (cur > 0) {
            val prev = bestPrev[cur]
            if (prev < 0) {
                reversedIds.add(unkId)
                cur--
            } else {
                reversedIds.add(bestTokenId[cur])
                cur = prev
            }
        }
        reversedIds.reverse()
        return reversedIds.toIntArray()
    }

    companion object {
        private const val SPIECE_SPACE = "\u2581"
        private const val NEG_INF = -1.0e30f

        /**
         * Wczytuje `tokenizer.json` (HuggingFace Fast Tokenizer format) strumieniowo przez `JsonReader`.
         * Obsługuje zarówno modele Unigram (`vocab` jako tablica par `[piece, score]`),
         * jak i WordPiece/BPE (`vocab` jako obiekt `{piece: id}`).
         */
        fun loadFromFile(tokenizerFile: File): JoiUnigramTokenizer {
            require(tokenizerFile.exists() && tokenizerFile.length() > 1024L) {
                "Brak poprawnego pliku tokenizer.json"
            }

            val pieceList = ArrayList<String>(252_000)
            val scoreList = ArrayList<Float>(252_000)
            var parsedUnkId = 3
            var maxLen = 1

            FileInputStream(tokenizerFile).use { fis ->
                JsonReader(BufferedReader(InputStreamReader(fis, Charsets.UTF_8), 64 * 1024)).use { reader ->
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "model" -> {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "unk_id" -> {
                                            if (reader.peek() == JsonToken.NUMBER) {
                                                parsedUnkId = reader.nextInt()
                                            } else {
                                                reader.skipValue()
                                            }
                                        }
                                        "vocab" -> {
                                            if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                                // Format SentencePiece Unigram: [ ["<s>", 0.0], ... ]
                                                reader.beginArray()
                                                while (reader.hasNext()) {
                                                    reader.beginArray()
                                                    val piece = reader.nextString()
                                                    val sc = reader.nextDouble().toFloat()
                                                    while (reader.hasNext()) reader.skipValue()
                                                    reader.endArray()

                                                    pieceList.add(piece)
                                                    scoreList.add(sc)
                                                    if (piece.length > maxLen && piece.length <= 48) {
                                                        maxLen = piece.length
                                                    }
                                                }
                                                reader.endArray()
                                            } else if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                                // Fallback dla formatu słownikowego { "token": id }
                                                val tempPairs = ArrayList<Pair<Int, String>>(64_000)
                                                reader.beginObject()
                                                while (reader.hasNext()) {
                                                    val piece = reader.nextName()
                                                    val id = reader.nextInt()
                                                    tempPairs.add(id to piece)
                                                    if (piece.length > maxLen && piece.length <= 48) {
                                                        maxLen = piece.length
                                                    }
                                                }
                                                reader.endObject()
                                                tempPairs.sortBy { it.first }
                                                for ((_, p) in tempPairs) {
                                                    pieceList.add(p)
                                                    scoreList.add(-5.0f + p.length * 0.15f)
                                                }
                                            } else {
                                                reader.skipValue()
                                            }
                                        }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            }
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                }
            }

            require(pieceList.size >= 1000) {
                "Nie udało się wczytać słownika z tokenizer.json (rozmiar=${pieceList.size})"
            }

            val total = pieceList.size
            val piecesArr = pieceList.toTypedArray()
            val scoresArr = FloatArray(total)
            val map = HashMap<String, Int>((total * 1.34f).toInt())

            for (idx in 0 until total) {
                scoresArr[idx] = scoreList[idx]
                map[piecesArr[idx]] = idx
            }

            val bos = map["<s>"] ?: map["[CLS]"] ?: 0
            val eos = map["</s>"] ?: map["[SEP]"] ?: 2
            val unk = map["<unk>"] ?: map["[UNK]"] ?: parsedUnkId.coerceIn(0, total - 1)

            return JoiUnigramTokenizer(
                pieces = piecesArr,
                scores = scoresArr,
                tokenToId = map,
                bosId = bos,
                eosId = eos,
                unkId = unk,
                maxPieceChars = maxLen.coerceIn(8, 48)
            )
        }
    }
}
