package pl.majsterradio

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Trasa wejścia audio podczas sesji głosowej Joi.
 */
enum class JoiAudioRoute(val label: String) {
    BT_HEADSET_MIC("Słuchawki BT (mikrofon)"),
    PHONE_MIC("Mikrofon telefonu"),
    VOICE_GUARD_BG("Tryb Tło (VoiceGuard)"),
    ANDROID_AUTO("Android Auto"),
    UNKNOWN("Nieznana trasa")
}

/**
 * Pojedynczy wpis diagnostyczny sesji głosowej Joi 3.0.
 */
data class JoiLogEntry(
    val id: String = UUID.randomUUID().toString().take(8),
    val timestampMs: Long = System.currentTimeMillis(),
    val formattedTime: String = JoiLearningLogger.formatTimestamp(timestampMs),
    val primaryTranscript: String,
    val sttAlternatives: List<String> = emptyList(),
    val audioRoute: String = JoiAudioRoute.UNKNOWN.label,
    val playerContext: String = "",
    val matchedIntent: String = JoiIntentKey.UNKNOWN.name,
    val nluDiagnostic: String = "",
    val joiReply: String = "",
    val executedAction: String = "",
    val userNote: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestampMs", timestampMs)
        put("formattedTime", formattedTime)
        put("primaryTranscript", primaryTranscript)
        put("sttAlternatives", JSONArray(sttAlternatives))
        put("audioRoute", audioRoute)
        put("playerContext", playerContext)
        put("matchedIntent", matchedIntent)
        put("nluDiagnostic", nluDiagnostic)
        put("joiReply", joiReply)
        put("executedAction", executedAction)
        put("userNote", userNote)
    }

    companion object {
        fun fromJson(obj: JSONObject): JoiLogEntry {
            val altArray = obj.optJSONArray("sttAlternatives")
            val alts = mutableListOf<String>()
            if (altArray != null) {
                for (i in 0 until altArray.length()) {
                    val item = altArray.optString(i).trim()
                    if (item.isNotEmpty()) alts.add(item)
                }
            }
            val ts = obj.optLong("timestampMs", System.currentTimeMillis())
            return JoiLogEntry(
                id = obj.optString("id", UUID.randomUUID().toString().take(8)),
                timestampMs = ts,
                formattedTime = obj.optString("formattedTime", JoiLearningLogger.formatTimestamp(ts)),
                primaryTranscript = obj.optString("primaryTranscript", ""),
                sttAlternatives = alts,
                audioRoute = obj.optString("audioRoute", JoiAudioRoute.UNKNOWN.label),
                playerContext = obj.optString("playerContext", ""),
                matchedIntent = obj.optString("matchedIntent", JoiIntentKey.UNKNOWN.name),
                nluDiagnostic = obj.optString("nluDiagnostic", ""),
                joiReply = obj.optString("joiReply", ""),
                executedAction = obj.optString("executedAction", ""),
                userNote = obj.optString("userNote", "")
            )
        }
    }
}

/**
 * Lokalny rejestrator sesji głosowych Trybu Nauki Joi 3.0.
 * Zapisuje ostatnie MAX_ENTRIES wypowiedzi w prywatnym pliku JSON aplikacji
 * i umożliwia eksport raportu dla AI do schowka lub pliku .txt / .json.
 */
object JoiLearningLogger {

    private const val PREFS_NAME = "k2049_joi_learning_logger"
    private const val KEY_LOGGING_ENABLED = "logging_enabled"
    private const val LOG_FILE_NAME = "joi_learning_logs_v3.json"
    private const val MAX_ENTRIES = 250

    private val lock = Any()

    fun isEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_LOGGING_ENABLED, true)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LOGGING_ENABLED, enabled)
            .apply()
    }

    /**
     * Zapisuje pełną sesję rozpoznania i reakcji Joi. Zwraca ID wpisu (np. do dopisania notatki).
     */
    fun logSession(
        context: Context,
        allSttCandidates: List<String>,
        audioRoute: JoiAudioRoute = JoiAudioRoute.UNKNOWN,
        playerContext: String = "",
        matchedIntent: String = JoiIntentKey.UNKNOWN.name,
        nluDiagnostic: String = "",
        joiReply: String = "",
        executedAction: String = "",
        userNote: String = "",
        forceEvenIfDisabled: Boolean = false
    ): String? {
        if (!forceEvenIfDisabled && !isEnabled(context)) return null
        val cleaned = allSttCandidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val primary = cleaned.firstOrNull() ?: "(pusta wypowiedź)"
        val alternatives = if (cleaned.size > 1) cleaned.drop(1) else emptyList()

        val entry = JoiLogEntry(
            primaryTranscript = primary,
            sttAlternatives = alternatives,
            audioRoute = audioRoute.label,
            playerContext = playerContext,
            matchedIntent = matchedIntent,
            nluDiagnostic = nluDiagnostic,
            joiReply = joiReply,
            executedAction = executedAction,
            userNote = userNote
        )
        appendEntry(context, entry)
        return entry.id
    }

    /**
     * Rejestruje błąd mikrofonu / brak rozpoznania mowy (np. ERROR_NO_MATCH, timeout BT).
     */
    fun logSttError(
        context: Context,
        audioRoute: JoiAudioRoute,
        errorDescription: String,
        playerContext: String = ""
    ): String? {
        if (!isEnabled(context)) return null
        val entry = JoiLogEntry(
            primaryTranscript = "[BŁĄD STT]",
            sttAlternatives = emptyList(),
            audioRoute = audioRoute.label,
            playerContext = playerContext,
            matchedIntent = "STT_ERROR",
            nluDiagnostic = errorDescription,
            joiReply = "",
            executedAction = "Brak akcji (błąd nasłuchu)"
        )
        appendEntry(context, entry)
        return entry.id
    }

    /**
     * Dopisuje lub aktualizuje notatkę użytkownika („co powinno się wydarzyć”) w ostatnim wpisie.
     */
    fun attachUserNoteToLast(context: Context, note: String): Boolean {
        synchronized(lock) {
            val list = readAllInternal(context).toMutableList()
            if (list.isEmpty()) return false
            list[0] = list[0].copy(userNote = note.trim())
            writeAllInternal(context, list)
            return true
        }
    }

    /**
     * Dopisuje notatkę użytkownika do konkretnego wpisu po jego ID.
     */
    fun attachUserNoteById(context: Context, entryId: String, note: String): Boolean {
        synchronized(lock) {
            val list = readAllInternal(context).toMutableList()
            val idx = list.indexOfFirst { it.id == entryId }
            if (idx < 0) return false
            list[idx] = list[idx].copy(userNote = note.trim())
            writeAllInternal(context, list)
            return true
        }
    }

    /**
     * Zwraca listę logów od najnowszego do najstarszego.
     */
    fun getEntries(context: Context): List<JoiLogEntry> = synchronized(lock) {
        readAllInternal(context)
    }

    fun getCount(context: Context): Int = synchronized(lock) {
        readAllInternal(context).size
    }

    fun clearLogs(context: Context) {
        synchronized(lock) {
            val file = logFile(context)
            if (file.exists()) file.delete()
        }
    }

    /**
     * Buduje czytelny raport Markdown gotowy do wklejenia bezpośrednio w czat z AI.
     */
    fun buildAiDiagnosticReport(context: Context, maxEntries: Int = 100): String {
        val entries = getEntries(context).take(maxEntries)
        val sb = StringBuilder()
        sb.appendLine("# Raport Trybu Nauki Joi 3.0 — MajsterRadio (K-2049)")
        sb.appendLine("- Wygenerowano: ${formatTimestamp(System.currentTimeMillis())}")
        sb.appendLine("- Urządzenie: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("- Liczba zapisanych sesji: ${entries.size}")
        sb.appendLine()

        if (entries.isEmpty()) {
            sb.appendLine("_Brak zarejestrowanych wypowiedzi w logach._")
            return sb.toString()
        }

        entries.forEachIndexed { index, e ->
            sb.appendLine("### [${index + 1}] ${e.formattedTime} | ID: `${e.id}` | Trasa: ${e.audioRoute}")
            sb.appendLine("- **STT (główny):** \"${e.primaryTranscript}\"")
            if (e.sttAlternatives.isNotEmpty()) {
                sb.appendLine("- **STT (alternatywy):** ${e.sttAlternatives.joinToString(" | ") { "\"$it\"" }}")
            }
            if (e.playerContext.isNotBlank()) {
                sb.appendLine("- **Kontekst odtwarzacza:** ${e.playerContext}")
            }
            sb.appendLine("- **Intencja NLU:** `${e.matchedIntent}`${if (e.nluDiagnostic.isNotBlank()) " — ${e.nluDiagnostic}" else ""}")
            if (e.joiReply.isNotBlank()) {
                sb.appendLine("- **Odpowiedź Joi:** \"${e.joiReply}\"")
            }
            if (e.executedAction.isNotBlank()) {
                sb.appendLine("- **Wykonano:** ${e.executedAction}")
            }
            if (e.userNote.isNotBlank()) {
                sb.appendLine("- **UWAGA UŻYTKOWNIKA (co powinno się stać):** ${e.userNote}")
            }
            sb.appendLine()
        }
        return sb.toString()
    }

    /**
     * Zwraca pełny zrzut logów w formacie JSON.
     */
    fun exportJsonString(context: Context): String {
        val entries = getEntries(context)
        val root = JSONObject().apply {
            put("app", "MajsterRadio K-2049")
            put("generatedAt", formatTimestamp(System.currentTimeMillis()))
            put("device", "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
            put("count", entries.size)
            val arr = JSONArray()
            entries.forEach { arr.put(it.toJson()) }
            put("entries", arr)
        }
        return root.toString(2)
    }

    /**
     * Kopiuje sformatowany raport dla AI do schowka systemowego.
     */
    fun copyLogsForAiToClipboard(context: Context): Boolean {
        return try {
            val report = buildAiDiagnosticReport(context)
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Joi 3.0 Logi dla AI", report))
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Zapisuje plik (.txt lub .json) w Pobranych (Android 10+) i otwiera arkusz udostępniania.
     * Nie wymaga FileProvider w AndroidManifest.xml.
     */
    fun shareLogsFile(context: Context, asJson: Boolean = false): Boolean {
        val ext = if (asJson) "json" else "txt"
        val mime = if (asJson) "application/json" else "text/plain"
        val content = if (asJson) exportJsonString(context) else buildAiDiagnosticReport(context)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "MajsterRadio_JoiLogs_$stamp.$ext"

        val savedUri: Uri? = saveToDownloadsMediaStore(context, fileName, mime, content)
        return try {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_SUBJECT, "Logi Trybu Nauki Joi 3.0 ($fileName)")
                if (savedUri != null) {
                    putExtra(Intent.EXTRA_STREAM, savedUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } else {
                    putExtra(Intent.EXTRA_TEXT, content)
                }
            }
            val chooser = Intent.createChooser(sendIntent, "Udostępnij logi Joi 3.0").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun formatTimestamp(ms: Long): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale("pl", "PL")).format(Date(ms))
    }

    private fun saveToDownloadsMediaStore(
        context: Context,
        fileName: String,
        mimeType: String,
        content: String
    ): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.applicationContext.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            uri
        } catch (_: Exception) {
            null
        }
    }

    private fun appendEntry(context: Context, entry: JoiLogEntry) {
        synchronized(lock) {
            val current = readAllInternal(context).toMutableList()
            current.add(0, entry)
            val trimmed = if (current.size > MAX_ENTRIES) current.take(MAX_ENTRIES) else current
            writeAllInternal(context, trimmed)
        }
    }

    private fun logFile(context: Context): File =
        File(context.applicationContext.filesDir, LOG_FILE_NAME)

    private fun readAllInternal(context: Context): List<JoiLogEntry> {
        val file = logFile(context)
        if (!file.exists()) return emptyList()
        return try {
            val raw = file.readText(Charsets.UTF_8)
            val arr = JSONArray(raw)
            val result = ArrayList<JoiLogEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                result.add(JoiLogEntry.fromJson(obj))
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeAllInternal(context: Context, entries: List<JoiLogEntry>) {
        try {
            val arr = JSONArray()
            entries.forEach { arr.put(it.toJson()) }
            logFile(context).writeText(arr.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }
}
