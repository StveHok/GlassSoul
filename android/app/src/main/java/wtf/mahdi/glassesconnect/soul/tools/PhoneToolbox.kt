package wtf.mahdi.glassesconnect.soul.tools

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.soul.memory.FlashNoteRecord
import wtf.mahdi.glassesconnect.soul.memory.NightlyConsolidator
import wtf.mahdi.glassesconnect.soul.memory.ReminderRecord
import wtf.mahdi.glassesconnect.soul.memory.SoulMemoryRepository
import wtf.mahdi.glassesconnect.soul.memory.SoulModelUtils
import wtf.mahdi.glassesconnect.soul.memory.TodoRecord
import wtf.mahdi.glassesconnect.soul.usage.BalanceChecker
import wtf.mahdi.glassesconnect.soul.usage.UsageLedger
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Cached Open-Meteo weather snapshot including next-2-hour rain probability for proactive umbrella alerts.
 */
data class WeatherSnapshot(
    val city: String,
    val tempC: Double,
    val apparentTempC: Double,
    val conditionZh: String,
    val maxRainProbNext2h: Int,
    val todayMinC: Double,
    val todayMaxC: Double,
    val summaryZh: String,
    val fetchedAtMs: Long,
)

/**
 * Decoupled bridge allowing optional PC plugin tools to be mounted alongside phone-native tools.
 */
interface RemoteToolBridge {
    fun isAvailable(): Boolean
    fun getToolSchemas(): List<JSONObject>
    fun executeRemoteTool(name: String, argsJson: String, sessionId: String): JSONObject
}

/**
 * Phone-native standalone toolbox (zero PC dependency) plus dynamic remote PC tool mounting.
 *
 * Implements 11 native tools:
 * `add_todo`, `list_todos`, `complete_todo`, `add_flash_note`, `search_notes`,
 * `set_reminder`, `list_reminders`, `get_weather`, `web_search`,
 * `get_morning_briefing`, `get_rice_bowl_stats`.
 */
class PhoneToolbox(
    private val repository: SoulMemoryRepository,
    private val consolidator: NightlyConsolidator,
    private val usageLedger: UsageLedger,
    private val balanceChecker: BalanceChecker,
    private val httpClient: OkHttpClient,
    private val settingsProvider: () -> SoulSettings,
    private val remoteBridge: RemoteToolBridge? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val timeZone: TimeZone = TimeZone.getDefault(),
    private val weatherCacheTtlMs: Long = DEFAULT_WEATHER_CACHE_TTL_MS,
    private val openMeteoGeoUrl: String = DEFAULT_OPEN_METEO_GEO_URL,
    private val openMeteoForecastUrl: String = DEFAULT_OPEN_METEO_FORECAST_URL,
    private val tavilySearchUrl: String = DEFAULT_TAVILY_SEARCH_URL,
    private val ddgInstantUrl: String = DEFAULT_DDG_INSTANT_URL,
    private val ddgHtmlUrl: String = DEFAULT_DDG_HTML_URL,
    private val wikipediaZhApiUrl: String = DEFAULT_WIKI_ZH_URL,
    private val wikipediaEnApiUrl: String = DEFAULT_WIKI_EN_URL,
) {
    private val cacheLock = Any()
    private val weatherCache = HashMap<String, WeatherSnapshot>()

    /**
     * Return OpenAI Function Calling tool definitions for all phone-native tools plus any
     * currently available remote PC tools (deduplicated by name).
     */
    fun openAiToolSchemas(): List<JSONObject> {
        val schemas = ArrayList<JSONObject>(NATIVE_TOOL_SCHEMAS.size + 8)
        val seenNames = HashSet<String>()
        for (native in NATIVE_TOOL_SCHEMAS) {
            val copy = JSONObject(native.toString())
            val fnName = copy.optJSONObject("function")?.optString("name", "").orEmpty()
            if (fnName.isNotEmpty()) seenNames.add(fnName)
            schemas.add(copy)
        }
        val bridge = remoteBridge
        if (bridge != null && bridge.isAvailable()) {
            val remoteSchemas = runCatching { bridge.getToolSchemas() }.getOrDefault(emptyList())
            for (schema in remoteSchemas) {
                val fnName = schema.optJSONObject("function")?.optString("name", "").orEmpty()
                if (fnName.isNotEmpty() && seenNames.add(fnName)) {
                    schemas.add(JSONObject(schema.toString()))
                }
            }
        }
        return schemas
    }

    /**
     * Execute a phone-native tool or delegate an unknown/PC tool name to [remoteBridge].
     * Always returns a compact JSON string and never throws unhandled exceptions.
     */
    fun executeTool(name: String, argsJson: String, sessionId: String = ""): String {
        val toolName = name.trim()
        val args = parseArgsObject(argsJson)
        return try {
            val resultObj = when (toolName) {
                TOOL_ADD_TODO -> handleAddTodo(args)
                TOOL_LIST_TODOS -> handleListTodos(args)
                TOOL_COMPLETE_TODO -> handleCompleteTodo(args)
                TOOL_ADD_FLASH_NOTE -> handleAddFlashNote(args)
                TOOL_SEARCH_NOTES -> handleSearchNotes(args)
                TOOL_SET_REMINDER -> handleSetReminder(args)
                TOOL_LIST_REMINDERS -> handleListReminders(args)
                TOOL_GET_WEATHER -> handleGetWeather(args)
                TOOL_WEB_SEARCH -> handleWebSearch(args)
                TOOL_GET_MORNING_BRIEFING -> handleGetMorningBriefing(args)
                TOOL_GET_RICE_BOWL_STATS -> handleGetRiceBowlStats(args)
                else -> delegateToRemote(toolName, argsJson, sessionId)
            }
            resultObj.toString()
        } catch (t: Throwable) {
            val rawErr = t.message ?: t.javaClass.simpleName
            val tavilyKey = runCatching { settingsProvider().webSearchTavilyKey.trim() }.getOrDefault("")
            val safeErr = if (tavilyKey.isNotEmpty()) rawErr.replace(tavilyKey, "***") else rawErr
            JSONObject()
                .put("status", "error")
                .put("tool", toolName)
                .put("error", safeErr)
                .toString()
        }
    }

    /**
     * Fetch weather via Open-Meteo (geocoding + forecast) with 30-minute per-city TTL cache.
     * Directly reusable by `ProactiveManager` for rain-umbrella alerts and morning greetings.
     */
    fun fetchWeatherCached(city: String = "", forceRefresh: Boolean = false): WeatherSnapshot? {
        val targetCity = city.trim().ifEmpty { settingsProvider().weatherDefaultCity.trim() }
        if (targetCity.isEmpty()) return null

        val key = targetCity.lowercase(Locale.US)
        val now = clockMs()
        if (!forceRefresh) {
            synchronized(cacheLock) {
                val cached = weatherCache[key]
                if (cached != null && (now - cached.fetchedAtMs) in 0 until weatherCacheTtlMs) {
                    return cached
                }
            }
        }

        val fetched = queryOpenMeteoWeather(targetCity, now) ?: return null
        synchronized(cacheLock) {
            weatherCache[key] = fetched
            weatherCache[fetched.city.lowercase(Locale.US)] = fetched
        }
        return fetched
    }

    // ---------------------------------------------------------------------
    // Native Tool Handlers
    // ---------------------------------------------------------------------

    private fun handleAddTodo(args: JSONObject): JSONObject {
        val title = args.optCleanString("title")
        if (title.isEmpty()) return errorJson("待办内容不能为空。")
        val priority = TodoRecord.normalizePriority(args.optCleanString("priority", TodoRecord.PRIORITY_NORMAL))
        val dueRaw = args.optCleanString("due_at")
        val now = clockMs()
        val dueAtMs = if (dueRaw.isNotEmpty()) {
            runCatching { ChineseTimeParser.parse(dueRaw, nowMs = now, timeZone = timeZone).triggerAtMs }.getOrNull()
        } else {
            null
        }
        val saved = repository.upsertTodo(
            TodoRecord(
                id = "",
                title = title,
                dueAtMs = dueAtMs,
                priority = priority,
                completed = false,
                completedAtMs = null,
                createdAtMs = now,
                updatedAtMs = now,
            ),
        )
        return JSONObject()
            .put("status", "ok")
            .put("todo", saved.toSyncJson())
            .put("message", "已添加待办「${saved.title}」。")
    }

    private fun handleListTodos(args: JSONObject): JSONObject {
        val filter = args.optCleanString("status", "open").lowercase(Locale.US)
        val limit = args.optInt("limit", 20).coerceIn(1, 100)
        val all = repository.listTodos(includeCompleted = (filter != "open"), limit = limit * 2)
        val filtered = when (filter) {
            "open" -> all.filter { !it.completed }
            "done" -> all.filter { it.completed }
            else -> all
        }.take(limit)
        val arr = JSONArray().apply { filtered.forEach { put(it.toSyncJson()) } }
        return JSONObject()
            .put("status", "ok")
            .put("filter", filter)
            .put("count", filtered.size)
            .put("todos", arr)
    }

    private fun handleCompleteTodo(args: JSONObject): JSONObject {
        val now = clockMs()
        val explicitId = args.optCleanString("todo_id")
        val titleQuery = args.optCleanString("title_query")

        val targetId = when {
            explicitId.isNotEmpty() -> explicitId
            titleQuery.isNotEmpty() -> repository.listTodos(includeCompleted = false, limit = 100)
                .firstOrNull { it.title.contains(titleQuery, ignoreCase = true) }?.id.orEmpty()
            else -> ""
        }
        if (targetId.isEmpty()) return errorJson("未找到匹配的未完成待办事项。")

        val done = repository.completeTodo(targetId, nowMs = now)
            ?: return errorJson("未找到编号为 $targetId 的待办事项。")
        return JSONObject()
            .put("status", "ok")
            .put("todo", done.toSyncJson())
            .put("message", "已将待办「${done.title}」标记为完成。")
    }

    private fun handleAddFlashNote(args: JSONObject): JSONObject {
        val content = args.optCleanString("content")
        if (content.isEmpty()) return errorJson("闪念笔记内容不能为空。")
        val tags = SoulModelUtils.parseStringList(args.opt("tags"))
        val now = clockMs()
        val saved = repository.upsertFlashNote(
            FlashNoteRecord(
                id = "",
                content = content,
                tags = tags,
                createdAtMs = now,
                updatedAtMs = now,
            ),
        )
        return JSONObject()
            .put("status", "ok")
            .put("note", saved.toSyncJson())
            .put("message", "已记下这条闪念笔记。")
    }

    private fun handleSearchNotes(args: JSONObject): JSONObject {
        val query = args.optCleanString("query")
        val limit = args.optInt("limit", 20).coerceIn(1, 100)
        val notes = repository.listFlashNotes(query = query.ifEmpty { null }, limit = limit)
        val arr = JSONArray().apply { notes.forEach { put(it.toSyncJson()) } }
        return JSONObject()
            .put("status", "ok")
            .put("query", query)
            .put("count", notes.size)
            .put("notes", arr)
    }

    private fun handleSetReminder(args: JSONObject): JSONObject {
        val message = args.optCleanString("message")
        if (message.isEmpty()) return errorJson("提醒内容不能为空。")
        val timeExpr = args.optCleanString("time_expr")
        if (timeExpr.isEmpty()) return errorJson("提醒时间不能为空。")
        val explicitRepeat = args.optCleanString("repeat_rule").lowercase(Locale.US)
        val now = clockMs()

        val parsed = try {
            ChineseTimeParser.parse(timeExpr, nowMs = now, timeZone = timeZone)
        } catch (e: IllegalArgumentException) {
            return errorJson(e.message ?: "无法解析提醒时间。")
        }

        val repeatRule = explicitRepeat.ifEmpty { parsed.repeatRule }
        val saved = repository.upsertReminder(
            ReminderRecord(
                id = "",
                message = message,
                triggerAtMs = parsed.triggerAtMs,
                repeatRule = repeatRule,
                fired = false,
                createdAtMs = now,
                updatedAtMs = now,
            ),
        )
        val secondsUntil = max(0L, (saved.triggerAtMs - now) / 1000L)
        return JSONObject()
            .put("status", "ok")
            .put("reminder", saved.toSyncJson())
            .put("seconds_until", secondsUntil)
            .put("normalized_label", parsed.normalizedLabel)
            .put("message", "已设好提醒：将在 ${parsed.normalizedLabel} 提醒你「$message」。")
    }

    private fun handleListReminders(args: JSONObject): JSONObject {
        val includeFired = args.optBoolean("include_fired", false)
        val limit = args.optInt("limit", 20).coerceIn(1, 100)
        val items = repository.listReminders(includeFired = includeFired, limit = limit)
        val arr = JSONArray().apply { items.forEach { put(it.toSyncJson()) } }
        return JSONObject()
            .put("status", "ok")
            .put("count", items.size)
            .put("reminders", arr)
    }

    private fun handleGetWeather(args: JSONObject): JSONObject {
        val requestedCity = args.optCleanString("city")
        val effectiveCity = requestedCity.ifEmpty { settingsProvider().weatherDefaultCity.trim() }
        if (effectiveCity.isEmpty()) {
            return errorJson("未指定城市且未设置默认城市，请告诉我你想查哪个城市的天气。")
        }
        val wasCached = synchronized(cacheLock) {
            val existing = weatherCache[effectiveCity.lowercase(Locale.US)]
            existing != null && (clockMs() - existing.fetchedAtMs) in 0 until weatherCacheTtlMs
        }
        val snap = fetchWeatherCached(effectiveCity)
            ?: return errorJson("未能获取「$effectiveCity」的天气信息，请检查网络或换个城市名试试。")

        return JSONObject()
            .put("status", "ok")
            .put("cached", wasCached)
            .put("city", snap.city)
            .put("temp_c", snap.tempC)
            .put("apparent_temp_c", snap.apparentTempC)
            .put("condition", snap.conditionZh)
            .put("max_rain_prob_next_2h", snap.maxRainProbNext2h)
            .put("today_min_c", snap.todayMinC)
            .put("today_max_c", snap.todayMaxC)
            .put("summary_zh", snap.summaryZh)
    }

    private fun handleWebSearch(args: JSONObject): JSONObject {
        val query = args.optCleanString("query")
        if (query.isEmpty()) return errorJson("搜索关键词不能为空。")
        val maxResults = args.optInt("max_results", 5).coerceIn(1, 10)
        val tavilyKey = settingsProvider().webSearchTavilyKey.trim()

        // 1. Optional Tavily Search API when user configured a key
        if (tavilyKey.isNotEmpty()) {
            val tavilyItems = runCatching { searchTavily(query, maxResults, tavilyKey) }.getOrNull()
            if (tavilyItems != null && tavilyItems.isNotEmpty()) {
                return searchSuccessJson("tavily", query, tavilyItems)
            }
        }

        // 2. Free DuckDuckGo Instant Answer API
        val ddgInstant = runCatching { searchDuckDuckGoInstant(query, maxResults) }.getOrNull()
        if (ddgInstant != null && ddgInstant.isNotEmpty()) {
            return searchSuccessJson("duckduckgo_instant", query, ddgInstant)
        }

        // 3. Free DuckDuckGo HTML lightweight fallback
        val ddgHtml = runCatching { searchDuckDuckGoHtml(query, maxResults) }.getOrNull()
        if (ddgHtml != null && ddgHtml.isNotEmpty()) {
            return searchSuccessJson("duckduckgo_html", query, ddgHtml)
        }

        // 4. Free Wikipedia ZH / EN summary fallback
        val wikiItems = runCatching { searchWikipedia(query, maxResults) }.getOrNull()
        if (wikiItems != null && wikiItems.isNotEmpty()) {
            return searchSuccessJson("wikipedia", query, wikiItems)
        }

        return JSONObject()
            .put("status", "error")
            .put("query", query)
            .put("count", 0)
            .put("results", JSONArray())
            .put("error", "联网搜索暂时没有找到可用结果，请稍后再试。")
    }

    private fun handleGetMorningBriefing(args: JSONObject): JSONObject {
        val now = clockMs()
        val todayStr = SoulModelUtils.formatLocalDate(now, timeZone)
        val (dayStart, dayEnd) = SoulModelUtils.localDayRangeMs(now, timeZone)

        val city = args.optCleanString("city")
        val weather = fetchWeatherCached(city)
        val openTodos = repository.listTodos(includeCompleted = false, limit = 10)
        val todayReminders = repository.listReminders(includeFired = false, limit = 20)
            .filter { it.triggerAtMs in dayStart..dayEnd }
        val dreamFragment = consolidator.getLatestDreamFragmentForMorning(todayStr, consume = true).orEmpty()

        val todosArr = JSONArray().apply { openTodos.forEach { put(it.toSyncJson()) } }
        val remArr = JSONArray().apply { todayReminders.forEach { put(it.toSyncJson()) } }

        val weatherObj = if (weather != null) {
            JSONObject()
                .put("status", "ok")
                .put("city", weather.city)
                .put("temp_c", weather.tempC)
                .put("condition", weather.conditionZh)
                .put("max_rain_prob_next_2h", weather.maxRainProbNext2h)
                .put("summary_zh", weather.summaryZh)
        } else {
            JSONObject().put("status", "unavailable")
        }

        return JSONObject()
            .put("status", "ok")
            .put("date", todayStr)
            .put("generated_at", SoulModelUtils.formatLocalDateTime(now, timeZone))
            .put("weather", weatherObj)
            .put("todos", JSONObject().put("open_count", openTodos.size).put("items", todosArr))
            .put("reminders", JSONObject().put("today_count", todayReminders.size).put("items", remArr))
            .put("dream_fragment", dreamFragment)
    }

    private fun handleGetRiceBowlStats(args: JSONObject): JSONObject {
        val now = clockMs()
        val dateStr = usageLedger.dateStrFor(now)
        val monthStr = usageLedger.monthStrFor(now)
        val today = usageLedger.getDailySummary(dateStr)
        val month = usageLedger.getMonthlySummary(monthStr)
        val includeBalance = args.optBoolean("include_balance", true)
        val settings = settingsProvider()

        val balanceObj = JSONObject()
        if (includeBalance && settings.llmApiKey.isNotBlank()) {
            val bal = balanceChecker.checkBalance(settings.llmBaseUrl, settings.llmApiKey)
            balanceObj
                .put("supported", bal.supported)
                .put("balance_text", bal.balanceText)
                .put("currency", bal.currency)
                .put("detail", bal.detail)
        } else {
            balanceObj.put("supported", false)
        }

        val todayBowlsRounded = (today.riceBowls * 10.0).roundToInt() / 10.0
        val monthBowlsRounded = (month.riceBowls * 10.0).roundToInt() / 10.0

        return JSONObject()
            .put("status", "ok")
            .put("date", dateStr)
            .put("today_rice_bowls", todayBowlsRounded)
            .put("today_tokens", today.totalTokens)
            .put("today_turns", today.turnsCount)
            .put("today_asr_seconds", (today.asrSeconds * 10.0).roundToInt() / 10.0)
            .put("today_tts_chars", today.ttsChars)
            .put("month", monthStr)
            .put("month_rice_bowls", monthBowlsRounded)
            .put("month_tokens", month.totalTokens)
            .put("headline_zh", usageLedger.formatRiceBowlHeadline(today))
            .put("balance", balanceObj)
    }

    private fun delegateToRemote(toolName: String, argsJson: String, sessionId: String): JSONObject {
        val bridge = remoteBridge
        if (bridge == null || !bridge.isAvailable()) {
            return JSONObject()
                .put("status", "error")
                .put("tool", toolName)
                .put("error", "电脑插件当前未连接，暂时无法执行工具：$toolName")
        }
        return runCatching {
            bridge.executeRemoteTool(toolName, argsJson, sessionId)
        }.getOrElse { exc ->
            JSONObject()
                .put("status", "error")
                .put("tool", toolName)
                .put("error", "远程电脑工具调用失败：${exc.message ?: exc.javaClass.simpleName}")
        }
    }

    // ---------------------------------------------------------------------
    // Open-Meteo Weather Implementation
    // ---------------------------------------------------------------------

    private fun queryOpenMeteoWeather(targetCity: String, nowMs: Long): WeatherSnapshot? {
        val geoBase = openMeteoGeoUrl.toHttpUrlOrNull() ?: return null
        val geoUrl = geoBase.newBuilder()
            .addQueryParameter("name", targetCity)
            .addQueryParameter("count", "1")
            .addQueryParameter("language", "zh")
            .addQueryParameter("format", "json")
            .build()

        val geoJson = executeGetJson(geoUrl.toString()) ?: return null
        val results = geoJson.optJSONArray("results")
        if (results == null || results.length() == 0) return null
        val loc = results.optJSONObject(0) ?: return null
        val lat = loc.optDouble("latitude", Double.NaN)
        val lon = loc.optDouble("longitude", Double.NaN)
        if (lat.isNaN() || lon.isNaN()) return null
        val resolvedName = loc.optString("name", targetCity).trim().ifEmpty { targetCity }

        val fcBase = openMeteoForecastUrl.toHttpUrlOrNull() ?: return null
        val fcUrl = fcBase.newBuilder()
            .addQueryParameter("latitude", lat.toString())
            .addQueryParameter("longitude", lon.toString())
            .addQueryParameter("current", "temperature_2m,apparent_temperature,weather_code")
            .addQueryParameter("hourly", "precipitation_probability")
            .addQueryParameter("daily", "temperature_2m_max,temperature_2m_min,precipitation_probability_max,weather_code")
            .addQueryParameter("timezone", "auto")
            .addQueryParameter("forecast_days", "2")
            .build()

        val fcJson = executeGetJson(fcUrl.toString()) ?: return null
        val current = fcJson.optJSONObject("current") ?: JSONObject()
        val hourly = fcJson.optJSONObject("hourly")
        val daily = fcJson.optJSONObject("daily") ?: JSONObject()

        val tempC = current.optDouble("temperature_2m", 0.0).takeIf { !it.isNaN() } ?: 0.0
        val apparentC = current.optDouble("apparent_temperature", tempC).takeIf { !it.isNaN() } ?: tempC
        val weatherCode = current.optInt("weather_code", 2)
        val conditionZh = wmoDescZh(weatherCode)

        val todayMaxC = daily.optJSONArray("temperature_2m_max")?.optDouble(0, tempC)
            ?.takeIf { !it.isNaN() } ?: tempC
        val todayMinC = daily.optJSONArray("temperature_2m_min")?.optDouble(0, tempC)
            ?.takeIf { !it.isNaN() } ?: tempC
        val dailyRainMax = daily.optJSONArray("precipitation_probability_max")?.optInt(0, 0) ?: 0

        val currentTimeStr = current.optString("time", "").trim()
        val maxRainNext2h = computeMaxRainNext2h(hourly, currentTimeStr, fallbackPct = dailyRainMax)

        val advice = buildWeatherAdvice(tempC, maxRainNext2h, weatherCode)
        val summaryZh = String.format(
            Locale.US,
            "%s当前%s，%.1f度，体感%.1f度，今日%.0f到%.0f度，未来两小时降水概率约%d%%，%s。",
            resolvedName,
            conditionZh,
            tempC,
            apparentC,
            todayMinC,
            todayMaxC,
            maxRainNext2h,
            advice,
        )

        return WeatherSnapshot(
            city = resolvedName,
            tempC = tempC,
            apparentTempC = apparentC,
            conditionZh = conditionZh,
            maxRainProbNext2h = maxRainNext2h,
            todayMinC = todayMinC,
            todayMaxC = todayMaxC,
            summaryZh = summaryZh,
            fetchedAtMs = nowMs,
        )
    }

    private fun computeMaxRainNext2h(
        hourly: JSONObject?,
        currentTimeStr: String,
        fallbackPct: Int,
    ): Int {
        val probs = hourly?.optJSONArray("precipitation_probability")
            ?: return fallbackPct.coerceIn(0, 100)
        if (probs.length() == 0) return fallbackPct.coerceIn(0, 100)

        val times = hourly.optJSONArray("time")
        var startIdx = 0
        if (times != null && times.length() > 0 && currentTimeStr.length >= 13) {
            val hourPrefix = currentTimeStr.substring(0, 13) // "YYYY-MM-DDTHH"
            for (i in 0 until times.length()) {
                val t = times.optString(i, "")
                if (t.startsWith(hourPrefix)) {
                    startIdx = i
                    break
                }
            }
        }
        val endIdx = minOf(probs.length() - 1, startIdx + 2)
        var maxProb = 0
        for (i in startIdx..endIdx) {
            val p = probs.optInt(i, 0).coerceIn(0, 100)
            if (p > maxProb) maxProb = p
        }
        return maxProb
    }

    // ---------------------------------------------------------------------
    // Web Search Providers (Tavily -> DuckDuckGo Instant/HTML -> Wikipedia)
    // ---------------------------------------------------------------------

    private data class SearchItem(val title: String, val url: String, val snippet: String)

    private fun searchTavily(query: String, maxResults: Int, apiKey: String): List<SearchItem> {
        val bodyJson = JSONObject()
            .put("api_key", apiKey)
            .put("query", query)
            .put("max_results", maxResults)
            .put("search_depth", "basic")
        val req = Request.Builder()
            .url(tavilySearchUrl)
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val payload = JSONObject(resp.body?.string().orEmpty())
            val arr = payload.optJSONArray("results") ?: return emptyList()
            return buildList {
                for (i in 0 until minOf(arr.length(), maxResults)) {
                    val item = arr.optJSONObject(i) ?: continue
                    val title = item.optString("title", "").trim()
                    val url = item.optString("url", "").trim()
                    val snippet = item.optString("content", item.optString("snippet", "")).trim().take(360)
                    if (title.isNotEmpty() || snippet.isNotEmpty()) {
                        add(SearchItem(title = title, url = url, snippet = snippet))
                    }
                }
            }
        }
    }

    private fun searchDuckDuckGoInstant(query: String, maxResults: Int): List<SearchItem> {
        val base = ddgInstantUrl.toHttpUrlOrNull() ?: return emptyList()
        val url = base.newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("format", "json")
            .addQueryParameter("no_html", "1")
            .addQueryParameter("skip_disambig", "1")
            .build()
        val json = executeGetJson(url.toString()) ?: return emptyList()

        val out = ArrayList<SearchItem>(maxResults)
        val absText = json.optString("AbstractText", "").trim()
        if (absText.isNotEmpty()) {
            out.add(
                SearchItem(
                    title = json.optString("Heading", query).trim().ifEmpty { query },
                    url = json.optString("AbstractURL", "").trim(),
                    snippet = absText.take(360),
                ),
            )
        }
        val topics = json.optJSONArray("RelatedTopics")
        if (topics != null) {
            for (i in 0 until topics.length()) {
                if (out.size >= maxResults) break
                val item = topics.optJSONObject(i) ?: continue
                val text = item.optString("Text", "").trim()
                if (text.isNotEmpty()) {
                    out.add(
                        SearchItem(
                            title = text.substringBefore(" - ").take(80),
                            url = item.optString("FirstURL", "").trim(),
                            snippet = text.take(360),
                        ),
                    )
                }
            }
        }
        return out
    }

    private fun searchDuckDuckGoHtml(query: String, maxResults: Int): List<SearchItem> {
        val base = ddgHtmlUrl.toHttpUrlOrNull() ?: return emptyList()
        val url = base.newBuilder().addQueryParameter("q", query).build()
        val req = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val html = resp.body?.string().orEmpty()
            if (html.isEmpty()) return emptyList()

            val links = DDG_LINK_RE.findAll(html).toList()
            val snippets = DDG_SNIPPET_RE.findAll(html).map { stripHtml(it.groupValues[1]) }.toList()
            val out = ArrayList<SearchItem>(maxResults)
            for (i in 0 until minOf(links.size, maxResults)) {
                val href = unescapeHtml(links[i].groupValues[1])
                val title = stripHtml(links[i].groupValues[2])
                val snip = snippets.getOrElse(i) { "" }.take(360)
                if (title.isNotEmpty()) {
                    out.add(SearchItem(title = title, url = href, snippet = snip))
                }
            }
            return out
        }
    }

    private fun searchWikipedia(query: String, maxResults: Int): List<SearchItem> {
        val hasCjk = query.any { it.code in 0x4E00..0x9FFF }
        val endpoints = if (hasCjk) {
            listOf(wikipediaZhApiUrl, wikipediaEnApiUrl)
        } else {
            listOf(wikipediaEnApiUrl, wikipediaZhApiUrl)
        }
        for (endpoint in endpoints) {
            val base = endpoint.toHttpUrlOrNull() ?: continue
            val url = base.newBuilder()
                .addQueryParameter("action", "query")
                .addQueryParameter("list", "search")
                .addQueryParameter("srsearch", query)
                .addQueryParameter("srlimit", maxResults.toString())
                .addQueryParameter("format", "json")
                .addQueryParameter("utf8", "1")
                .build()
            val json = executeGetJson(url.toString()) ?: continue
            val searchArr = json.optJSONObject("query")?.optJSONArray("search") ?: continue
            val out = ArrayList<SearchItem>(maxResults)
            for (i in 0 until minOf(searchArr.length(), maxResults)) {
                val item = searchArr.optJSONObject(i) ?: continue
                val title = item.optString("title", "").trim()
                val snippet = stripHtml(item.optString("snippet", "")).take(360)
                if (title.isNotEmpty()) {
                    val host = base.host
                    out.add(
                        SearchItem(
                            title = title,
                            url = "https://$host/wiki/${title.replace(' ', '_')}",
                            snippet = snippet,
                        ),
                    )
                }
            }
            if (out.isNotEmpty()) return out
        }
        return emptyList()
    }

    private fun executeGetJson(url: String): JSONObject? {
        val req = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .header("User-Agent", "GlassSoul/1.0")
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty().trim()
                if (body.isEmpty()) null else JSONObject(body)
            }
        }.getOrNull()
    }

    private fun searchSuccessJson(provider: String, query: String, items: List<SearchItem>): JSONObject {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("title", item.title)
                    .put("url", item.url)
                    .put("snippet", item.snippet),
            )
        }
        return JSONObject()
            .put("status", "ok")
            .put("provider", provider)
            .put("query", query)
            .put("count", items.size)
            .put("results", arr)
    }

    private fun errorJson(message: String): JSONObject =
        JSONObject().put("status", "error").put("error", message)

    private fun JSONObject.optCleanString(key: String, default: String = ""): String =
        if (!has(key) || isNull(key)) default else optString(key, default).trim()

    private fun parseArgsObject(argsJson: String): JSONObject {
        val trimmed = argsJson.trim()
        if (trimmed.isEmpty()) return JSONObject()
        return runCatching { JSONObject(trimmed) }.getOrDefault(JSONObject())
    }

    companion object {
        const val DEFAULT_WEATHER_CACHE_TTL_MS = 30L * 60L * 1000L
        const val DEFAULT_OPEN_METEO_GEO_URL = "https://geocoding-api.open-meteo.com/v1/search"
        const val DEFAULT_OPEN_METEO_FORECAST_URL = "https://api.open-meteo.com/v1/forecast"
        const val DEFAULT_TAVILY_SEARCH_URL = "https://api.tavily.com/search"
        const val DEFAULT_DDG_INSTANT_URL = "https://api.duckduckgo.com/"
        const val DEFAULT_DDG_HTML_URL = "https://html.duckduckgo.com/html/"
        const val DEFAULT_WIKI_ZH_URL = "https://zh.wikipedia.org/w/api.php"
        const val DEFAULT_WIKI_EN_URL = "https://en.wikipedia.org/w/api.php"

        const val TOOL_ADD_TODO = "add_todo"
        const val TOOL_LIST_TODOS = "list_todos"
        const val TOOL_COMPLETE_TODO = "complete_todo"
        const val TOOL_ADD_FLASH_NOTE = "add_flash_note"
        const val TOOL_SEARCH_NOTES = "search_notes"
        const val TOOL_SET_REMINDER = "set_reminder"
        const val TOOL_LIST_REMINDERS = "list_reminders"
        const val TOOL_GET_WEATHER = "get_weather"
        const val TOOL_WEB_SEARCH = "web_search"
        const val TOOL_GET_MORNING_BRIEFING = "get_morning_briefing"
        const val TOOL_GET_RICE_BOWL_STATS = "get_rice_bowl_stats"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val HTML_TAG_RE = Regex("<[^>]+>")
        private val MULTI_WS_RE = Regex("\\s+")
        private val DDG_LINK_RE = Regex(
            "<a[^>]*class=\"[^\"]*result__a[^\"]*\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val DDG_SNIPPET_RE = Regex(
            "<(?:a|div)[^>]*class=\"[^\"]*result__snippet[^\"]*\"[^>]*>(.*?)</(?:a|div)>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )

        private val WMO_CODES_ZH: Map<Int, String> = mapOf(
            0 to "晴",
            1 to "大部晴朗",
            2 to "多云",
            3 to "阴",
            45 to "雾",
            48 to "冻雾",
            51 to "毛毛雨",
            53 to "小毛毛雨",
            55 to "浓毛毛雨",
            56 to "冻毛毛雨",
            57 to "浓冻毛毛雨",
            61 to "小雨",
            63 to "中雨",
            65 to "大雨",
            66 to "小冻雨",
            67 to "大冻雨",
            71 to "小雪",
            73 to "中雪",
            75 to "大雪",
            77 to "米雪",
            80 to "小阵雨",
            81 to "中阵雨",
            82 to "强阵雨",
            85 to "小阵雪",
            86 to "大阵雪",
            95 to "雷阵雨",
            96 to "雷阵雨伴冰雹",
            99 to "强雷阵雨伴冰雹",
        )

        fun wmoDescZh(code: Int): String = WMO_CODES_ZH[code] ?: "多云"

        internal fun buildWeatherAdvice(tempC: Double, precipProbPct: Int, weatherCode: Int): String {
            val tips = ArrayList<String>(2)
            if (precipProbPct >= 40 || weatherCode >= 51) {
                tips.add("有降水可能，出门记得带伞")
            }
            when {
                tempC <= 5.0 -> tips.add("天气较冷注意保暖")
                tempC <= 15.0 -> tips.add("偏凉建议穿外套")
                tempC <= 25.0 -> tips.add("气温比较舒适")
                else -> tips.add("天气偏热注意防晒补水")
            }
            return tips.joinToString("，")
        }

        private fun unescapeHtml(raw: String): String = raw
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")

        private fun stripHtml(raw: String): String =
            MULTI_WS_RE.replace(unescapeHtml(HTML_TAG_RE.replace(raw, " ")), " ").trim()

        private fun fnSchema(name: String, description: String, parameters: JSONObject): JSONObject =
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", name)
                        .put("description", description)
                        .put("parameters", parameters),
                )

        private val NATIVE_TOOL_SCHEMAS: List<JSONObject> = listOf(
            fnSchema(
                TOOL_ADD_TODO,
                "添加一条个人待办事项（可附带截止时间与优先级）。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("title", JSONObject().put("type", "string").put("description", "待办标题"))
                            .put("due_at", JSONObject().put("type", "string").put("description", "可选截止时间，如明天上午9点"))
                            .put(
                                "priority",
                                JSONObject().put("type", "string").put("enum", JSONArray(listOf("low", "normal", "high"))),
                            ),
                    )
                    .put("required", JSONArray(listOf("title"))),
            ),
            fnSchema(
                TOOL_LIST_TODOS,
                "查询个人待办事项列表。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("status", JSONObject().put("type", "string").put("enum", JSONArray(listOf("open", "done", "all"))))
                            .put("limit", JSONObject().put("type", "integer")),
                    ),
            ),
            fnSchema(
                TOOL_COMPLETE_TODO,
                "将指定编号或标题关键词匹配的待办标记为已完成。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("todo_id", JSONObject().put("type", "string").put("description", "待办ID（可选）"))
                            .put("title_query", JSONObject().put("type", "string").put("description", "标题关键词（可选）")),
                    ),
            ),
            fnSchema(
                TOOL_ADD_FLASH_NOTE,
                "快速记录一条闪念笔记或灵感。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("content", JSONObject().put("type", "string").put("description", "闪念内容"))
                            .put("tags", JSONObject().put("type", "string").put("description", "逗号分隔标签（可选）")),
                    )
                    .put("required", JSONArray(listOf("content"))),
            ),
            fnSchema(
                TOOL_SEARCH_NOTES,
                "按关键词检索闪念笔记，留空返回最新笔记。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("query", JSONObject().put("type", "string"))
                            .put("limit", JSONObject().put("type", "integer")),
                    ),
            ),
            fnSchema(
                TOOL_SET_REMINDER,
                "设定一次性或重复语音提醒（支持中文相对时间如20分钟后/半小时后、绝对时间如明天上午9点、重复如每天早上8点/工作日9点）。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("message", JSONObject().put("type", "string").put("description", "提醒内容"))
                            .put("time_expr", JSONObject().put("type", "string").put("description", "提醒时间表达"))
                            .put("repeat_rule", JSONObject().put("type", "string").put("description", "可选重复规则 daily/weekdays/weekly")),
                    )
                    .put("required", JSONArray(listOf("message", "time_expr"))),
            ),
            fnSchema(
                TOOL_LIST_REMINDERS,
                "查看未触发或全部提醒列表。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("include_fired", JSONObject().put("type", "boolean"))
                            .put("limit", JSONObject().put("type", "integer")),
                    ),
            ),
            fnSchema(
                TOOL_GET_WEATHER,
                "查询实时天气、今日温度区间、未来2小时降水概率及带伞建议。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("city", JSONObject().put("type", "string").put("description", "城市名，留空使用默认城市")),
                    ),
            ),
            fnSchema(
                TOOL_WEB_SEARCH,
                "联网搜索最新公开资讯与百科摘要。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("query", JSONObject().put("type", "string").put("description", "搜索关键词"))
                            .put("max_results", JSONObject().put("type", "integer")),
                    )
                    .put("required", JSONArray(listOf("query"))),
            ),
            fnSchema(
                TOOL_GET_MORNING_BRIEFING,
                "汇总今日天气、未完成待办、今日提醒与昨夜梦境碎片生成早安简报。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("city", JSONObject().put("type", "string").put("description", "可选城市名")),
                    ),
            ),
            fnSchema(
                TOOL_GET_RICE_BOWL_STATS,
                "查询今日与本月 token 消耗（换算为大肥鱼吃了多少碗白饭）及可选 API 账户余额。",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("include_balance", JSONObject().put("type", "boolean")),
                    ),
            ),
        )
    }
}
