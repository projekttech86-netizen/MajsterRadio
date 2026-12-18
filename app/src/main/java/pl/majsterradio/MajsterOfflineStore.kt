package pl.majsterradio

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class OfflineEpisodeEntry(
    val audioUrl: String,
    val podcastName: String,
    val episodeTitle: String,
    val pubDate: String,
    val durationLabel: String,
    val description: String,
    val durationMs: Long,
    val artworkUrl: String,
    val accentHex: String,
    val localFilePath: String,
    val fileSizeBytes: Long,
    val downloadedAt: Long,
    val rssUrl: String = "",
    val itunesId: String = ""
) {
    fun toEpisodeItem(): EpisodeItem = EpisodeItem(
        title = episodeTitle,
        audioUrl = audioUrl,
        pubDate = pubDate,
        durationLabel = durationLabel,
        description = description,
        durationMs = durationMs,
        artworkUrl = artworkUrl
    )

    fun toPodcastPreset(context: Context): PodcastPreset {
        OnlineCatalogRepository.findPodcastByName(context, podcastName)?.let { existing ->
            return if (existing.artworkUrl.isBlank() && artworkUrl.isNotBlank()) {
                existing.copy(artworkUrl = artworkUrl)
            } else {
                existing
            }
        }
        return OnlineCatalogRepository.buildDynamicPodcastPreset(
            name = podcastName.ifBlank { "Podcast Offline" },
            subtitle = "Zapisano w pamięci Offline",
            rssUrl = rssUrl,
            artworkUrl = artworkUrl,
            itunesId = itunesId
        )
    }
}

object MajsterOfflineStore {
    private const val PREF_NAME = "k2049_offline_podcasts_v1"
    private const val KEY_ENTRIES_JSON = "offline_entries_json"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeProgress = ConcurrentHashMap<String, Int>()
    private val listeners = ConcurrentHashMap.newKeySet<() -> Unit>()

    private val downloadHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        mainHandler.post {
            for (l in listeners) {
                runCatching { l.invoke() }
            }
        }
    }

    private fun getOfflineDir(context: Context): File {
        val ext = runCatching { context.getExternalFilesDir("offline_podcasts") }.getOrNull()
        val base = ext ?: File(context.filesDir, "offline_podcasts")
        if (!base.exists()) base.mkdirs()
        return base
    }

    private fun buildSafeFileName(audioUrl: String): String {
        val md5 = MessageDigest.getInstance("MD5")
            .digest(audioUrl.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val cleanPath = audioUrl.substringBefore('?').lowercase(Locale.ROOT)
        val ext = when {
            cleanPath.endsWith(".m4a") -> ".m4a"
            cleanPath.endsWith(".aac") -> ".aac"
            cleanPath.endsWith(".ogg") -> ".ogg"
            cleanPath.endsWith(".opus") -> ".opus"
            else -> ".mp3"
        }
        return "ep_$md5$ext"
    }

    fun isDownloaded(context: Context, audioUrl: String): Boolean {
        if (audioUrl.isBlank()) return false
        val entry = getEntry(context, audioUrl) ?: return false
        val f = File(entry.localFilePath)
        return f.exists() && f.length() > 8_192L
    }

    fun isDownloading(audioUrl: String): Boolean {
        if (audioUrl.isBlank()) return false
        return activeJobs[audioUrl]?.isActive == true
    }

    fun getDownloadProgress(audioUrl: String): Int? = activeProgress[audioUrl]

    fun getLocalFile(context: Context, audioUrl: String): File? {
        if (audioUrl.isBlank()) return null
        val entry = getEntry(context, audioUrl) ?: return null
        val f = File(entry.localFilePath)
        return if (f.exists() && f.length() > 8_192L) f else null
    }

    fun resolvePlayableUriOrUrl(context: Context, audioUrl: String): String {
        val local = getLocalFile(context, audioUrl)
        return if (local != null) Uri.fromFile(local).toString() else audioUrl
    }

    fun getEntry(context: Context, audioUrl: String): OfflineEpisodeEntry? {
        if (audioUrl.isBlank()) return null
        return getAllEntries(context).firstOrNull { it.audioUrl == audioUrl }
    }

    fun getAllEntries(context: Context): List<OfflineEpisodeEntry> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ENTRIES_JSON, null) ?: return emptyList()
        val out = mutableListOf<OfflineEpisodeEntry>()
        var dirty = false
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val url = o.optString("audioUrl")
                val path = o.optString("localFilePath")
                if (url.isBlank() || path.isBlank()) continue
                val file = File(path)
                if (!file.exists() || file.length() <= 8_192L) {
                    dirty = true
                    continue
                }
                out.add(
                    OfflineEpisodeEntry(
                        audioUrl = url,
                        podcastName = o.optString("podcastName"),
                        episodeTitle = o.optString("episodeTitle"),
                        pubDate = o.optString("pubDate"),
                        durationLabel = o.optString("durationLabel"),
                        description = o.optString("description"),
                        durationMs = o.optLong("durationMs", 0L),
                        artworkUrl = o.optString("artworkUrl"),
                        accentHex = o.optString("accentHex", "#00DCEB"),
                        localFilePath = path,
                        fileSizeBytes = file.length(),
                        downloadedAt = o.optLong("downloadedAt", 0L),
                        rssUrl = o.optString("rssUrl", ""),
                        itunesId = o.optString("itunesId", "")
                    )
                )
            }
        } catch (_: Exception) {}

        if (dirty) {
            saveEntriesInternal(context, out)
        }
        return out.sortedByDescending { it.downloadedAt }
    }

    fun getEntriesForPodcast(context: Context, podcastName: String): List<OfflineEpisodeEntry> {
        val normTarget = normalizePl(podcastName)
        if (normTarget.isBlank()) return emptyList()
        return getAllEntries(context).filter { normalizePl(it.podcastName) == normTarget }
    }

    fun getTotalStorageBytes(context: Context): Long =
        getAllEntries(context).sumOf { it.fileSizeBytes }

    fun formatSizeMb(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mb >= 100.0) {
            String.format(Locale.US, "%.0f MB", mb)
        } else {
            String.format(Locale.US, "%.1f MB", mb)
        }
    }

    fun toggleDownload(
        context: Context,
        podcastName: String,
        episode: EpisodeItem,
        fallbackArtworkUrl: String = "",
        accentHex: String = "#00DCEB",
        rssUrl: String = "",
        itunesId: String = ""
    ) {
        val url = episode.audioUrl.trim()
        if (url.isBlank()) return
        when {
            isDownloading(url) -> cancelDownload(context, url)
            isDownloaded(context, url) -> deleteEpisode(context, url)
            else -> startDownload(context, podcastName, episode, fallbackArtworkUrl, accentHex, rssUrl, itunesId)
        }
    }

    fun startDownload(
        context: Context,
        podcastName: String,
        episode: EpisodeItem,
        fallbackArtworkUrl: String = "",
        accentHex: String = "#00DCEB",
        rssUrl: String = "",
        itunesId: String = ""
    ) {
        val app = context.applicationContext
        val url = episode.audioUrl.trim()
        if (!url.startsWith("http")) return
        if (isDownloading(url) || isDownloaded(app, url)) return

        activeProgress[url] = 0
        notifyChanged()

        val job = scope.launch {
            val dir = getOfflineDir(app)
            val targetFile = File(dir, buildSafeFileName(url))
            val tempFile = File(dir, "${targetFile.name}.part")

            try {
                val artToSave = episode.artworkUrl.ifBlank { fallbackArtworkUrl }
                if (artToSave.startsWith("http")) {
                    runCatching { OnlineArtworkCache.fetchAndCacheBytes(app, artToSave, 360) }
                }

                val matchedPreset = OnlineCatalogRepository.findPodcastByName(app, podcastName)
                val resolvedRss = rssUrl.ifBlank { matchedPreset?.feedUrl.orEmpty() }
                val resolvedItunesId = itunesId.ifBlank { matchedPreset?.itunesId.orEmpty() }

                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 MajsterRadio/2.9")
                    .build()

                var success = false
                downloadHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body ?: return@use
                    val totalBytes = body.contentLength()
                    var downloadedBytes = 0L
                    var lastReportedPct = 0
                    var lastNotifyMs = System.currentTimeMillis()

                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buffer = ByteArray(32 * 1024)
                            while (isActive) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                downloadedBytes += read

                                val now = System.currentTimeMillis()
                                if (totalBytes > 0L) {
                                    val pct = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                    if (pct != lastReportedPct && now - lastNotifyMs >= 220L) {
                                        lastReportedPct = pct
                                        lastNotifyMs = now
                                        activeProgress[url] = pct
                                        notifyChanged()
                                    }
                                } else if (now - lastNotifyMs >= 500L) {
                                    lastNotifyMs = now
                                    val pseudoPct = ((downloadedBytes / (256L * 1024L)).toInt() * 4).coerceIn(1, 95)
                                    activeProgress[url] = pseudoPct
                                    notifyChanged()
                                }
                            }
                            output.flush()
                        }
                    }

                    if (isActive && tempFile.exists() && tempFile.length() > 8_192L) {
                        if (targetFile.exists()) targetFile.delete()
                        success = tempFile.renameTo(targetFile)
                    }
                }

                if (success && targetFile.exists()) {
                    val newEntry = OfflineEpisodeEntry(
                        audioUrl = url,
                        podcastName = podcastName,
                        episodeTitle = episode.title,
                        pubDate = episode.pubDate,
                        durationLabel = episode.durationLabel,
                        description = episode.description,
                        durationMs = episode.durationMs,
                        artworkUrl = episode.artworkUrl.ifBlank { fallbackArtworkUrl },
                        accentHex = accentHex,
                        localFilePath = targetFile.absolutePath,
                        fileSizeBytes = targetFile.length(),
                        downloadedAt = System.currentTimeMillis(),
                        rssUrl = resolvedRss,
                        itunesId = resolvedItunesId
                    )
                    upsertEntry(app, newEntry)
                } else {
                    runCatching { tempFile.delete() }
                }
            } catch (_: Throwable) {
                runCatching { tempFile.delete() }
            } finally {
                activeJobs.remove(url)
                activeProgress.remove(url)
                notifyChanged()
            }
        }
        activeJobs[url] = job
    }

    fun cancelDownload(context: Context, audioUrl: String) {
        val app = context.applicationContext
        activeJobs.remove(audioUrl)?.cancel()
        activeProgress.remove(audioUrl)
        scope.launch {
            runCatching {
                val dir = getOfflineDir(app)
                val partFile = File(dir, "${buildSafeFileName(audioUrl)}.part")
                if (partFile.exists()) partFile.delete()
            }
        }
        notifyChanged()
    }

    fun deleteEpisode(context: Context, audioUrl: String) {
        val app = context.applicationContext
        activeJobs.remove(audioUrl)?.cancel()
        activeProgress.remove(audioUrl)

        val current = getAllEntries(app).toMutableList()
        val toRemove = current.filter { it.audioUrl == audioUrl }
        current.removeAll { it.audioUrl == audioUrl }
        saveEntriesInternal(app, current)

        for (entry in toRemove) {
            runCatching { File(entry.localFilePath).delete() }
        }
        runCatching {
            val fallback = File(getOfflineDir(app), buildSafeFileName(audioUrl))
            if (fallback.exists()) fallback.delete()
        }
        notifyChanged()
    }

    fun clearAllDownloads(context: Context) {
        val app = context.applicationContext
        for ((url, job) in activeJobs) {
            job.cancel()
            activeJobs.remove(url)
        }
        activeProgress.clear()

        val all = getAllEntries(app)
        for (entry in all) {
            runCatching { File(entry.localFilePath).delete() }
        }
        runCatching {
            getOfflineDir(app).listFiles()?.forEach { it.delete() }
        }
        app.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ENTRIES_JSON)
            .apply()
        notifyChanged()
    }

    @Synchronized
    private fun upsertEntry(context: Context, entry: OfflineEpisodeEntry) {
        val existing = getAllEntries(context).toMutableList()
        existing.removeAll { it.audioUrl == entry.audioUrl }
        existing.add(0, entry)
        saveEntriesInternal(context, existing)
    }

    @Synchronized
    private fun saveEntriesInternal(context: Context, entries: List<OfflineEpisodeEntry>) {
        val arr = JSONArray()
        for (e in entries.take(250)) {
            arr.put(
                JSONObject().apply {
                    put("audioUrl", e.audioUrl)
                    put("podcastName", e.podcastName)
                    put("episodeTitle", e.episodeTitle)
                    put("pubDate", e.pubDate)
                    put("durationLabel", e.durationLabel)
                    put("description", e.description)
                    put("durationMs", e.durationMs)
                    put("artworkUrl", e.artworkUrl)
                    put("accentHex", e.accentHex)
                    put("localFilePath", e.localFilePath)
                    put("fileSizeBytes", e.fileSizeBytes)
                    put("downloadedAt", e.downloadedAt)
                    put("rssUrl", e.rssUrl)
                    put("itunesId", e.itunesId)
                }
            )
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENTRIES_JSON, arr.toString())
            .apply()
    }
}
