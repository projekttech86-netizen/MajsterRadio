package pl.majsterradio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class JoiSavedAlias(
    val aliasKey: String,
    val displayAlias: String,
    val targetName: String,
    val isPodcast: Boolean,
    val resumeStarted: Boolean = true,
    val subtitle: String = "",
    val streamUrl: String = "",
    val rssUrl: String = "",
    val itunesId: String = "",
    val artworkUrl: String = "",
    val updatedAt: Long = System.currentTimeMillis()
)

data class JoiDateRange(
    val startEpochMs: Long,
    val endEpochMs: Long,
    val humanLabel: String
)

object JoiBrainStore {
    private const val PREF_BRAIN = "k2049_joi_brain_v1"
    private const val KEY_ALIASES_JSON = "aliases_v2"
    private const val KEY_HABITS_JSON = "habits_v2"

    // Twardy budżet pamięci pliku XML: 512 KB (524 288 bajtów UTF-8)
    private const val MAX_BRAIN_BYTES = 512 * 1024
    private const val MAX_ALIASES_COUNT = 220
    private const val MAX_HABITS_PER_BUCKET = 120

    @Volatile private var loaded = false
    private val aliasMap = ConcurrentHashMap<String, JoiSavedAlias>()
    private val habitsMorning = ConcurrentHashMap<String, Int>()
    private val habitsDay = ConcurrentHashMap<String, Int>()
    private val habitsEvening = ConcurrentHashMap<String, Int>()
    private val habitTypeMap = ConcurrentHashMap<String, Boolean>() // true = podcast, false = radio

    private val phoneticReplacements = listOf(
        "dzoj" to "joi",
        "dzoi" to "joi",
        "tok efek" to "tok fm",
        "tok efem" to "tok fm",
        "tok efe" to "tok fm",
        "eska efem" to "eska",
        "woks" to "vox",
        "voks" to "vox",
        "gorczyk" to "przemek gorczyk",
        "korczyk" to "przemek gorczyk",
        "gurczyk" to "przemek gorczyk",
        "gornik podcast" to "przemek gorczyk",
        "nowy swiat" to "radio nowy swiat",
        "trzysta piecdziesiat siedem" to "357",
        "trzysta piecdziesiat" to "357"
    )

    private val polishUnits = mapOf(
        "zero" to 0, "jeden" to 1, "jedna" to 1, "jedno" to 1, "raz" to 1,
        "pierwszy" to 1, "pierwsza" to 1, "pierwszego" to 1, "pierwszej" to 1,
        "dwa" to 2, "dwie" to 2, "drugi" to 2, "druga" to 2, "drugiego" to 2, "drugiej" to 2,
        "trzy" to 3, "trzeci" to 3, "trzecia" to 3, "trzeciego" to 3, "trzeciej" to 3,
        "cztery" to 4, "czwarty" to 4, "czwarta" to 4, "czwartego" to 4, "czwartej" to 4,
        "piec" to 5, "piaty" to 5, "piata" to 5, "piatego" to 5, "piatej" to 5,
        "szesc" to 6, "szosty" to 6, "szosta" to 6, "szostego" to 6, "szostej" to 6,
        "siedem" to 7, "siodmy" to 7, "siodma" to 7, "siodmego" to 7, "siodmej" to 7,
        "osiem" to 8, "osmy" to 8, "osma" to 8, "osmego" to 8, "osmej" to 8,
        "dziewiec" to 9, "dziewiaty" to 9, "dziewiata" to 9, "dziewiatego" to 9, "dziewiatej" to 9
    )

    private val polishTeens = mapOf(
        "dziesiec" to 10, "dziesiaty" to 10, "dziesiata" to 10, "dziesiatego" to 10,
        "jedenascie" to 11, "jedenasty" to 11, "jedenasta" to 11, "jedenastego" to 11,
        "dwanascie" to 12, "dwunasty" to 12, "dwunasta" to 12, "dwunastego" to 12,
        "trzynascie" to 13, "trzynasty" to 13, "trzynasta" to 13, "trzynastego" to 13,
        "czternascie" to 14, "czternasty" to 14, "czternasta" to 14, "czternastego" to 14,
        "pietnascie" to 15, "pietnasty" to 15, "pietnasta" to 15, "pietnastego" to 15,
        "szesnascie" to 16, "szesnasty" to 16, "szesnasta" to 16, "szesnastego" to 16,
        "siedemnascie" to 17, "siedemnasty" to 17, "siedemnasta" to 17, "siedemnastego" to 17,
        "osiemnascie" to 18, "osiemnasty" to 18, "osiemnasta" to 18, "osiemnastego" to 18,
        "dziewietnascie" to 19, "dziewietnasty" to 19, "dziewietnasta" to 19, "dziewietnastego" to 19
    )

    private val polishTens = mapOf(
        "dwadziescia" to 20, "dwudziesty" to 20, "dwudziesta" to 20, "dwudziestego" to 20,
        "trzydziesci" to 30, "trzydziesty" to 30, "trzydziesta" to 30, "trzydziestego" to 30,
        "czterdziesci" to 40, "czterdziesty" to 40, "czterdziesta" to 40, "czterdziestego" to 40,
        "piecdziesiat" to 50, "piecdziesiaty" to 50, "piecdziesiata" to 50,
        "szescdziesiat" to 60, "szescdziesiaty" to 60, "szescdziesiata" to 60,
        "siedemdziesiat" to 70, "siedemdziesiaty" to 70,
        "osiemdziesiat" to 80, "osiemdziesiaty" to 80,
        "dziewiecdziesiat" to 90, "dziewiecdziesiaty" to 90
    )

    private val polishHundreds = mapOf(
        "sto" to 100, "setny" to 100,
        "dwiescie" to 200,
        "trzysta" to 300,
        "czterysta" to 400,
        "piecset" to 500,
        "szescset" to 600,
        "siedemset" to 700,
        "osiemset" to 800,
        "dziewiecset" to 900
    )

    private val polishMonthsMap = mapOf(
        "styczen" to 1, "stycznia" to 1, "styczniu" to 1,
        "luty" to 2, "lutego" to 2, "lutym" to 2,
        "marzec" to 3, "marca" to 3, "marcu" to 3,
        "kwiecien" to 4, "kwietnia" to 4, "kwietniu" to 4,
        "maj" to 5, "maja" to 5, "maju" to 5,
        "czerwiec" to 6, "czerwca" to 6, "czerwcu" to 6,
        "lipiec" to 7, "lipca" to 7, "lipcu" to 7,
        "sierpien" to 8, "sierpnia" to 8, "sierpniu" to 8,
        "wrzesien" to 9, "wrzesnia" to 9, "wrzesniu" to 9,
        "pazdziernik" to 10, "pazdziernika" to 10, "pazdzierniku" to 10,
        "listopad" to 11, "listopada" to 11, "listopadzie" to 11,
        "grudzien" to 12, "grudnia" to 12, "grudniu" to 12
    )

    private val polishMonthNamesDisplay = listOf(
        "", "stycznia", "lutego", "marca", "kwietnia", "maja", "czerwca",
        "lipca", "sierpnia", "września", "października", "listopada", "grudnia"
    )

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val prefs = context.applicationContext.getSharedPreferences(PREF_BRAIN, Context.MODE_PRIVATE)
            loadAliasesInternal(prefs.getString(KEY_ALIASES_JSON, null))
            loadHabitsInternal(prefs.getString(KEY_HABITS_JSON, null))
            loaded = true
        }
    }

    private fun loadAliasesInternal(raw: String?) {
        aliasMap.clear()
        if (raw.isNullOrBlank()) return
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val key = normalizePl(o.optString("k"))
                val target = o.optString("tn").trim()
                if (key.isNotBlank() && target.isNotBlank()) {
                    aliasMap.put(
                        key,
                        JoiSavedAlias(
                            aliasKey = key,
                            displayAlias = o.optString("da", key),
                            targetName = target,
                            isPodcast = o.optBoolean("pod", false),
                            resumeStarted = o.optBoolean("res", true),
                            subtitle = o.optString("sub", ""),
                            streamUrl = o.optString("su", ""),
                            rssUrl = o.optString("ru", ""),
                            itunesId = o.optString("id", ""),
                            artworkUrl = o.optString("art", ""),
                            updatedAt = o.optLong("ts", 0L)
                        )
                    )
                }
            }
        }
    }

    private fun loadHabitsInternal(raw: String?) {
        habitsMorning.clear()
        habitsDay.clear()
        habitsEvening.clear()
        habitTypeMap.clear()
        if (raw.isNullOrBlank()) return
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("n").trim()
                if (name.isBlank()) continue
                val bucket = o.optInt("b", 1)
                val count = o.optInt("c", 1).coerceAtLeast(1)
                val isPod = o.optBoolean("p", false)
                habitTypeMap.put(name, isPod)
                when (bucket) {
                    0 -> habitsMorning.put(name, count)
                    1 -> habitsDay.put(name, count)
                    else -> habitsEvening.put(name, count)
                }
            }
        }
    }

    @Synchronized
    private fun persistWithBudget512Kb(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREF_BRAIN, Context.MODE_PRIVATE)

        var maxAliases = MAX_ALIASES_COUNT
        var maxHabitsBucket = MAX_HABITS_PER_BUCKET

        var aliasesJsonStr = buildAliasesJson(maxAliases)
        var habitsJsonStr = buildHabitsJson(maxHabitsBucket)

        // Gwarancja twardego limitu 512 KB (524 288 bajtów UTF-8)
        while ((aliasesJsonStr.toByteArray(Charsets.UTF_8).size + habitsJsonStr.toByteArray(Charsets.UTF_8).size) > MAX_BRAIN_BYTES &&
            (maxAliases > 20 || maxHabitsBucket > 15)
        ) {
            maxAliases = (maxAliases * 3) / 4
            maxHabitsBucket = (maxHabitsBucket * 3) / 4
            aliasesJsonStr = buildAliasesJson(maxAliases)
            habitsJsonStr = buildHabitsJson(maxHabitsBucket)
        }

        prefs.edit()
            .putString(KEY_ALIASES_JSON, aliasesJsonStr)
            .putString(KEY_HABITS_JSON, habitsJsonStr)
            .apply()
    }

    private fun buildAliasesJson(limit: Int): String {
        val sorted = aliasMap.values.sortedByDescending { it.updatedAt }.take(limit.coerceAtLeast(10))
        if (aliasMap.size > sorted.size) {
            val keepKeys = sorted.map { it.aliasKey }.toSet()
            aliasMap.keys.removeIf { it !in keepKeys }
        }
        val arr = JSONArray()
        for (a in sorted) {
            arr.put(JSONObject().apply {
                put("k", a.aliasKey)
                put("da", a.displayAlias.take(60))
                put("tn", a.targetName.take(90))
                put("pod", a.isPodcast)
                put("res", a.resumeStarted)
                put("sub", a.subtitle.take(90))
                put("su", a.streamUrl.take(260))
                put("ru", a.rssUrl.take(260))
                put("id", a.itunesId.take(30))
                put("art", a.artworkUrl.take(260))
                put("ts", a.updatedAt)
            })
        }
        return arr.toString()
    }

    private fun buildHabitsJson(limitPerBucket: Int): String {
        val arr = JSONArray()
        fun appendBucket(map: ConcurrentHashMap<String, Int>, bucketId: Int) {
            val top = map.entries.sortedByDescending { it.value }.take(limitPerBucket.coerceAtLeast(10))
            if (map.size > top.size) {
                val keep = top.map { it.key }.toSet()
                map.keys.removeIf { it !in keep }
            }
            for (e in top) {
                arr.put(JSONObject().apply {
                    put("n", e.key.take(90))
                    put("b", bucketId)
                    put("c", e.value)
                    put("p", habitTypeMap.get(e.key) == true)
                })
            }
        }
        appendBucket(habitsMorning, 0)
        appendBucket(habitsDay, 1)
        appendBucket(habitsEvening, 2)
        return arr.toString()
    }

    fun saveAlias(context: Context, alias: JoiSavedAlias) {
        ensureLoaded(context)
        val cleanKey = normalizePl(alias.aliasKey)
        if (cleanKey.isBlank()) return
        aliasMap.put(cleanKey, alias.copy(aliasKey = cleanKey, updatedAt = System.currentTimeMillis()))
        persistWithBudget512Kb(context)
    }

    fun removeAlias(context: Context, rawAlias: String): Boolean {
        ensureLoaded(context)
        val cleanKey = normalizePl(rawAlias)
        if (cleanKey.isBlank()) return false
        val removedDirect = aliasMap.remove(cleanKey) != null
        val removedStem = if (!removedDirect) {
            val stem = polishStem(cleanKey)
            val hit = aliasMap.keys.firstOrNull { polishStem(it) == stem }
            if (hit != null) aliasMap.remove(hit) != null else false
        } else false

        if (removedDirect || removedStem) {
            persistWithBudget512Kb(context)
            return true
        }
        return false
    }

    fun getAllAliases(context: Context): List<JoiSavedAlias> {
        ensureLoaded(context)
        return aliasMap.values.sortedByDescending { it.updatedAt }
    }

    /**
     * Rozpoznaje zapisany alias na początku lub wewnątrz zapytania (również w polskiej odmianie, np. "Majchera" -> "Majcher")
     * i zwraca (DopasowanyAlias, PozostałySelektorOdcinka).
     */
    fun matchAliasWithRemainder(context: Context, normTargetQuery: String): Pair<JoiSavedAlias, String>? {
        ensureLoaded(context)
        if (aliasMap.isEmpty() || normTargetQuery.isBlank()) return null

        val queryTokens = normTargetQuery.split(" ").filter { it.isNotBlank() }
        if (queryTokens.isEmpty()) return null

        val candidates = aliasMap.values.sortedByDescending { it.aliasKey.length }

        // 1. Dokładne dopasowanie prefiksu wielowyrazowego lub jednowyrazowego
        for (al in candidates) {
            val ak = al.aliasKey
            if (normTargetQuery == ak) return al to ""
            if (normTargetQuery.startsWith("$ak ")) {
                return al to normTargetQuery.removePrefix("$ak ").trim()
            }
        }

        // 2. Dopasowanie po rdzeniu polskim lub małej odległości Levenshteina (np. "majchera" / "majcherem" -> "majcher")
        for (al in candidates) {
            val alTokens = al.aliasKey.split(" ").filter { it.isNotBlank() }
            if (alTokens.isEmpty() || queryTokens.size < alTokens.size) continue

            var allMatch = true
            for (i in alTokens.indices) {
                val qt = queryTokens.get(i)
                val at = alTokens.get(i)
                val sameStem = polishStem(qt) == polishStem(at)
                val closeEdit = at.length >= 5 && levenshteinDistance(qt, at) <= 1
                if (qt != at && !sameStem && !closeEdit) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) {
                val rem = queryTokens.drop(alTokens.size).joinToString(" ").trim()
                return al to rem
            }
        }

        return null
    }

    fun recordPlayHabit(context: Context, itemName: String, isPodcast: Boolean) {
        if (itemName.isBlank()) return
        ensureLoaded(context)
        val bucket = currentDayBucket()
        val map = when (bucket) {
            0 -> habitsMorning
            1 -> habitsDay
            else -> habitsEvening
        }
        habitTypeMap.put(itemName, isPodcast)
        val cur = map.get(itemName) ?: 0
        map.put(itemName, (cur + 1).coerceAtMost(99_999))
        persistWithBudget512Kb(context)
    }

    fun getFavoriteHabitForNow(context: Context, filterPodcastOnly: Boolean? = null): Pair<String, Boolean>? {
        ensureLoaded(context)
        val bucket = currentDayBucket()
        val primary = when (bucket) {
            0 -> habitsMorning
            1 -> habitsDay
            else -> habitsEvening
        }
        fun pickFrom(map: ConcurrentHashMap<String, Int>): Pair<String, Boolean>? {
            return map.entries
                .filter { e ->
                    val isPod = habitTypeMap.get(e.key) == true
                    filterPodcastOnly == null || filterPodcastOnly == isPod
                }
                .maxByOrNull { it.value }
                ?.let { it.key to (habitTypeMap.get(it.key) == true) }
        }
        pickFrom(primary)?.let { return it }
        pickFrom(habitsDay)?.let { return it }
        pickFrom(habitsMorning)?.let { return it }
        return pickFrom(habitsEvening)
    }

    private fun currentDayBucket(): Int {
        val hour = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).get(Calendar.HOUR_OF_DAY)
        return when (hour) {
            in 5..10 -> 0
            in 11..17 -> 1
            else -> 2
        }
    }

    // =========================================================================
    // NARZĘDZIA JĘZYKA POLSKIEGO: FONETYKA, RDZENIE, LICZEBNIKI I FUZZY MATCH
    // =========================================================================

    fun applyPhoneticFixes(normInput: String): String {
        var s = " $normInput "
        for ((wrong, right) in phoneticReplacements) {
            if (s.contains(" $wrong ")) {
                s = s.replace(" $wrong ", " $right ")
            }
        }
        return s.trim().replace(Regex("\\s+"), " ")
    }

    fun polishStem(word: String): String {
        val w = word.trim()
        if (w.length <= 4) return w
        val suffixes = listOf(
            "owego", "owemu", "owymi", "owych", "iemu", "ami", "ach", "owi", "iem",
            "ego", "emu", "iej", "ym", "im", "em", "ie", "ka", "ke", "ki", "ko", "ce", "ze", "a", "u", "y", "i", "e", "o"
        )
        for (suf in suffixes) {
            if (w.length - suf.length >= 4 && w.endsWith(suf)) {
                return w.dropLast(suf.length)
            }
        }
        return w
    }

    fun convertSpokenNumbersToDigits(normText: String): String {
        if (normText.isBlank()) return normText
        val tokens = normText.split(" ").filter { it.isNotBlank() }
        val out = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            var sum = 0
            var consumed = 0
            var j = i
            while (j < tokens.size) {
                val tok = tokens.get(j)
                val h = polishHundreds.get(tok)
                val te = polishTeens.get(tok)
                val tn = polishTens.get(tok)
                val u = polishUnits.get(tok)
                when {
                    h != null && sum == 0 -> { sum += h; consumed++; j++ }
                    tn != null && (sum == 0 || sum >= 100) && (sum % 100 == 0) -> { sum += tn; consumed++; j++ }
                    te != null && (sum == 0 || sum >= 100) && (sum % 100 == 0) -> { sum += te; consumed++; j++; break }
                    u != null && (sum == 0 || sum % 10 == 0) -> { sum += u; consumed++; j++; break }
                    else -> break
                }
            }
            if (consumed > 0) {
                out.add(sum.toString())
                i += consumed
            } else {
                out.add(tokens.get(i))
                i++
            }
        }
        return out.joinToString(" ")
    }

    fun parseSingleSpokenOrDigitNumber(normText: String): Int? {
        val converted = convertSpokenNumbersToDigits(normText)
        return Regex("\\b(\\d{1,4})\\b").find(converted)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    fun levenshteinDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)

        for (i in a.indices) {
            curr.set(0, i + 1)
            val ca = a.get(i)
            for (j in b.indices) {
                val cost = if (ca == b.get(j)) 0 else 1
                val del = prev.get(j + 1) + 1
                val ins = curr.get(j) + 1
                val sub = prev.get(j) + cost
                curr.set(j + 1, min(min(del, ins), sub))
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev.get(b.length)
    }

    fun similarityScore(queryNorm: String, candidateNorm: String): Float {
        if (queryNorm.isBlank() || candidateNorm.isBlank()) return 0f
        if (queryNorm == candidateNorm) return 1.0f
        if (candidateNorm.contains(queryNorm)) return 0.92f
        if (queryNorm.contains(candidateNorm) && candidateNorm.length >= 4) return 0.86f

        val qTokens = queryNorm.split(" ").filter { it.length >= 2 }
        val cTokens = candidateNorm.split(" ").filter { it.length >= 2 }
        if (qTokens.isEmpty() || cTokens.isEmpty()) return 0f

        var matchedScore = 0f
        for (qt in qTokens) {
            val qStem = polishStem(qt)
            var bestForToken = 0f
            for (ct in cTokens) {
                val cStem = polishStem(ct)
                val sc = when {
                    qt == ct -> 1.0f
                    qStem.length >= 3 && qStem == cStem -> 0.94f
                    ct.startsWith(qStem) || qt.startsWith(cStem) -> 0.84f
                    else -> {
                        val maxLen = max(qt.length, ct.length)
                        if (maxLen >= 4) {
                            val dist = levenshteinDistance(qt, ct)
                            (1f - dist.toFloat() / maxLen.toFloat()).coerceAtLeast(0f)
                        } else 0f
                    }
                }
                if (sc > bestForToken) bestForToken = sc
            }
            matchedScore += bestForToken
        }
        return (matchedScore / qTokens.size.toFloat()).coerceIn(0f, 1f)
    }

    // =========================================================================
    // PARSER ZAKRESÓW DAT PO POLSKU I DAT PUBLIKACJI RSS
    // =========================================================================

    fun extractPolishDateRange(normRaw: String): Pair<JoiDateRange, String>? {
        val converted = convertSpokenNumbersToDigits(normRaw)
        val calNow = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw"))
        val defaultYear = calNow.get(Calendar.YEAR)

        // Wzorzec 1: "(z okresu / od) 1 (maja)? do 15 maja (2026)? (roku)?"
        val rangeRegex = Regex("(?:z okresu\\s+)?(?:od\\s+)?(\\d{1,2})(?:\\s+([a-z]{3,13}))?\\s+do\\s+(\\d{1,2})\\s+([a-z]{3,13})(?:\\s+(\\d{4}))?(?:\\s+roku)?")
        val m1 = rangeRegex.find(converted)
        if (m1 != null) {
            val d1 = m1.groupValues.getOrNull(1)?.toIntOrNull()
            val m1Word = m1.groupValues.getOrNull(2).orEmpty()
            val d2 = m1.groupValues.getOrNull(3)?.toIntOrNull()
            val m2Word = m1.groupValues.getOrNull(4).orEmpty()
            val yr = m1.groupValues.getOrNull(5)?.toIntOrNull() ?: defaultYear

            val month2 = polishMonthsMap.get(m2Word)
            val month1 = if (m1Word.isNotBlank()) polishMonthsMap.get(m1Word) else month2

            if (d1 != null && d2 != null && month1 != null && month2 != null) {
                val startMs = buildDayEpochMs(yr, month1, d1, endOfDay = false)
                val endMs = buildDayEpochMs(yr, month2, d2, endOfDay = true)
                val stripped = converted.removeRange(m1.range).replace(Regex("\\b(z|w|okresu|roku)\\b"), " ").replace(Regex("\\s+"), " ").trim()
                val label = "$d1 ${polishMonthNamesDisplay.get(month1)} – $d2 ${polishMonthNamesDisplay.get(month2)} $yr"
                return JoiDateRange(min(startMs, endMs), max(startMs, endMs), label) to stripped
            }
        }

        // Wzorzec 2: cały miesiąc np. "z maja 2026 (roku)" lub "w maju 2026"
        val monthOnlyRegex = Regex("(?:z|w)\\s+([a-z]{3,13})\\s+(\\d{4})(?:\\s+roku)?")
        val m2 = monthOnlyRegex.find(converted)
        if (m2 != null) {
            val mWord = m2.groupValues.getOrNull(1).orEmpty()
            val yr = m2.groupValues.getOrNull(2)?.toIntOrNull()
            val month = polishMonthsMap.get(mWord)
            if (month != null && yr != null) {
                val startMs = buildDayEpochMs(yr, month, 1, endOfDay = false)
                val calEnd = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw")).apply {
                    set(yr, month - 1, 1)
                }
                val lastDay = calEnd.getActualMaximum(Calendar.DAY_OF_MONTH)
                val endMs = buildDayEpochMs(yr, month, lastDay, endOfDay = true)
                val stripped = converted.removeRange(m2.range).replace(Regex("\\s+"), " ").trim()
                val label = "${polishMonthNamesDisplay.get(month)} $yr"
                return JoiDateRange(startMs, endMs, label) to stripped
            }
        }

        return null
    }

    private fun buildDayEpochMs(year: Int, month1Based: Int, day: Int, endOfDay: Boolean): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Warsaw"))
        cal.set(Calendar.YEAR, year)
        cal.set(Calendar.MONTH, (month1Based - 1).coerceIn(0, 11))
        cal.set(Calendar.DAY_OF_MONTH, day.coerceIn(1, 31))
        if (endOfDay) {
            cal.set(Calendar.HOUR_OF_DAY, 23)
            cal.set(Calendar.MINUTE, 59)
            cal.set(Calendar.SECOND, 59)
            cal.set(Calendar.MILLISECOND, 999)
        } else {
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    fun parseEpisodePubDateMs(rawPubDate: String): Long? {
        val clean = rawPubDate.trim()
        if (clean.isBlank()) return null
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, d MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm Z",
            "dd MMM yyyy HH:mm:ss Z",
            "dd MMM yyyy",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd"
        )
        for (pat in patterns) {
            try {
                val sdf = SimpleDateFormat(pat, Locale.ENGLISH)
                val parsed = sdf.parse(clean)
                if (parsed != null) return parsed.time
            } catch (_: Throwable) {}
        }
        // Fallback dla skróconego stringa typu "Tue, 12 May 2026" (np. przyciętego do 16-28 znaków)
        val fallbackMatch = Regex("(\\d{1,2})\\s+([A-Za-z]{3})\\s+(\\d{4})").find(clean)
        if (fallbackMatch != null) {
            val d = fallbackMatch.groupValues.getOrNull(1)?.toIntOrNull() ?: return null
            val monStr = fallbackMatch.groupValues.getOrNull(2)?.lowercase(Locale.ENGLISH).orEmpty()
            val yr = fallbackMatch.groupValues.getOrNull(3)?.toIntOrNull() ?: return null
            val monMap = mapOf(
                "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
                "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12
            )
            val m = monMap.get(monStr) ?: return null
            return buildDayEpochMs(yr, m, d, endOfDay = false) + 12L * 3600_000L
        }
        return null
    }
}
