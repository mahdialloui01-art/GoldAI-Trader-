package com.goldaitrader.mobile

import android.os.Bundle
import android.content.Intent
import android.os.Build
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

private val Night = Color(0xFF0B1018)
private val Panel = Color(0xFF151F2D)
private val PanelSoft = Color(0xFF1B2939)
private val Gold = Color(0xFFFFC857)
private val Muted = Color(0xFF91A0B4)
private val Green = Color(0xFF39D6A0)
private val Red = Color(0xFFFF7373)
private val Blue = Color(0xFF69B7FF)

private data class ChartCandle(val time: String, val open: Double, val high: Double, val low: Double, val close: Double)
private data class ChartTradeLevels(
    val direction: String = "WAIT",
    val entry: Double? = null,
    val zoneLow: Double? = null,
    val zoneHigh: Double? = null,
    val zoneBasis: String = "",
    val stop: Double? = null,
    val target: Double? = null,
    val quality: Int = -1,
    val support: Double? = null,
    val resistance: Double? = null,
    val supportZoneLow: Double? = null,
    val supportZoneHigh: Double? = null,
    val resistanceZoneLow: Double? = null,
    val resistanceZoneHigh: Double? = null,
    val srDirection: String = "WAIT",
    val srEntryZoneLow: Double? = null,
    val srEntryZoneHigh: Double? = null,
    val srStop: Double? = null,
    val srTarget1: Double? = null,
    val srTarget2: Double? = null,
    val srStatus: String = "NO_SETUP",
    val srScore: Int = 0
)
private fun JSONObject?.priceValue(vararg keys: String): Double? {
    if (this == null) return null
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        val value = opt(key)
        val number = when (value) {
            is Number -> value.toDouble()
            else -> value.toString().replace(",", "").replace("$", "").trim().toDoubleOrNull()
        }
        if (number != null && number.isFinite() && number > 0.0) return number
    }
    return null
}

private fun mergeChartCandles(base: List<ChartCandle>, updates: List<ChartCandle>): List<ChartCandle> {
    // Compare instants, not raw ISO strings: MT5/REST and the live stream may encode UTC differently.
    val byTime = sortedMapOf<Long, ChartCandle>()
    (base + updates).forEach { candle ->
        val instant = try { java.time.OffsetDateTime.parse(candle.time).toInstant().toEpochMilli() }
            catch (_: Exception) { return@forEach }
        byTime[instant] = candle
    }
    return byTime.values.toList().takeLast(500)
}

private enum class AppTab(val title: String, val symbol: String) {
    HOME("الرئيسية", "⌂"),
    CHART("الشارت", "▥"),
    ANALYSIS("التحليل", "⌁"),
    RISK("المخاطر", "◈"),
    SYSTEM("النظام", "⚙")
}

class MainActivity : ComponentActivity() {
    private var backendStatus by mutableStateOf("لم يتم فحص الاتصال")
    private var goldPrice by mutableStateOf("—")
    private var quoteStatus by mutableStateOf("في انتظار بيانات الوسيط")
    private var quoteReceived by mutableStateOf(false)
    private var quoteLoading = false
    private val quoteStreamClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private var quoteWebSocket: WebSocket? = null
    private var macroSummary by mutableStateOf("لم يتم جلب البيانات الاقتصادية")
    private var calendarSummary by mutableStateOf("لم يتم فحص الأخبار")
    private var newsEngineSummary by mutableStateOf("في انتظار أول تحديث آلي")
    private var newsHeadlinesSummary by mutableStateOf("في انتظار العناوين الرسمية")
    private var expertSummary by mutableStateOf("لم يتم جلب التحليل بعد")
    private var reversalSummary by mutableStateOf("في انتظار تحليل بوادر الانعكاس")
    private var rangeSummary by mutableStateOf("في انتظار تصنيف حالة السوق")
    private var candleSummary by mutableStateOf("لم يتم فحص استقبال الشموع")
    private var candlesReceived by mutableStateOf(false)
    private var chartRowsByFrame by mutableStateOf<Map<String, List<ChartCandle>>>(emptyMap())
    private var chartReportsByFrame by mutableStateOf<Map<String, String>>(emptyMap())
    private var chartMeta by mutableStateOf("بانتظار بيانات التحليل")
    private var chartTradeLevels by mutableStateOf(ChartTradeLevels())
    private var selectedChartFrame by mutableStateOf("M5")
    private var selectedTab by mutableStateOf(AppTab.HOME)
    private var manualTradeStatus by mutableStateOf("لا توجد أوامر يدوية مرسلة")
    private val backendConfigured: Boolean get() = BuildConfig.API_BASE_URL.trim().startsWith("https://") || BuildConfig.API_BASE_URL.trim().startsWith("http://")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(Intent(this, MarketMonitorService::class.java))
        } else {
            startService(Intent(this, MarketMonitorService::class.java))
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7402)
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                background = Night, surface = Panel, primary = Gold,
                onBackground = Color.White, onSurface = Color.White
            )) {
                GoldAiApp(
                    selectedTab = selectedTab,
                    onSelectTab = { selectedTab = it },
                    backendStatus = backendStatus,
                    goldPrice = goldPrice,
                    quoteStatus = quoteStatus,
                    quoteReceived = quoteReceived,
                    macroSummary = macroSummary,
                    calendarSummary = calendarSummary,
                    newsEngineSummary = newsEngineSummary,
                    newsHeadlinesSummary = newsHeadlinesSummary,
                    expertSummary = expertSummary,
                    reversalSummary = reversalSummary,
                    rangeSummary = rangeSummary,
                    candleSummary = candleSummary,
                    candlesReceived = candlesReceived,
                    chartRowsByFrame = chartRowsByFrame,
                    chartReportsByFrame = chartReportsByFrame,
                    chartMeta = chartMeta,
                    chartTradeLevels = chartTradeLevels,
                    selectedChartFrame = selectedChartFrame,
                    onSelectChartFrame = { selectedChartFrame = it },
                    onCheckBackend = ::checkBackend,
                    onRefreshGold = ::refreshGold,
                    onRefreshContext = ::refreshEconomicContext,
                    manualTradeStatus = manualTradeStatus,
                    onManualTrade = ::submitManualTrade
                )
            }
        }
        startQuoteStream()
    }

    override fun onDestroy() {
        quoteWebSocket?.close(1000, "Activity destroyed")
        quoteStreamClient.dispatcher.executorService.shutdown()
        super.onDestroy()
    }

    private fun startQuoteStream() {
        if (!backendConfigured || quoteWebSocket != null) return
        val base = BuildConfig.API_BASE_URL
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
        val request = Request.Builder().url("$base/api/v1/market/stream").build()
        quoteWebSocket = quoteStreamClient.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val j = JSONObject(text)
                    if (j.optString("type") != "quote") return
                    val bid = j.getDouble("bid")
                    val ask = j.getDouble("ask")
                    val midValue = j.getDouble("mid")
                    val spread = j.optDouble("spread_points", 0.0) * j.optDouble("point", 0.0)
                    val mid = "$" + String.format(Locale.US, "%,.2f", midValue)
                    val details = "Bid ${String.format(Locale.US, "%.2f", bid)}  •  Ask ${String.format(Locale.US, "%.2f", ask)}  •  Spread ${String.format(Locale.US, "%.2f", spread)}  •  بث مباشر"
                    val liveCandles = j.optJSONArray("live_candles")
                    runOnUiThread {
                        goldPrice = mid
                        quoteReceived = true
                        quoteStatus = details
                        if (liveCandles != null) {
                            val nextRows = chartRowsByFrame.toMutableMap()
                            for (index in 0 until liveCandles.length()) {
                                val item = liveCandles.optJSONObject(index) ?: continue
                                val frame = item.optString("timeframe", "")
                                val time = item.optString("time", "")
                                if (frame.isBlank() || time.isBlank()) continue
                                val candle = ChartCandle(
                                    time, item.optDouble("open"), item.optDouble("high"),
                                    item.optDouble("low"), item.optDouble("close")
                                )
                                nextRows[frame] = mergeChartCandles(nextRows[frame].orEmpty(), listOf(candle))
                            }
                            chartRowsByFrame = nextRows
                        }
                    }
                } catch (_: Exception) { }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                quoteWebSocket = null
                runOnUiThread { quoteStatus = "انقطع البث المباشر؛ إعادة الاتصال..." }
                lifecycleScope.launch {
                    delay(2_000)
                    startQuoteStream()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                quoteWebSocket = null
                if (!isFinishing) lifecycleScope.launch {
                    delay(2_000)
                    startQuoteStream()
                }
            }
        })
    }

    private fun checkBackend() {
        if (!backendConfigured) {
            backendStatus = "عنوان الخادم غير مضبوط — يلزم نشر Backend وربط عنوان HTTPS"
            return
        }
        backendStatus = "جارٍ فحص الخادم..."
        lifecycleScope.launch {
            backendStatus = withContext(Dispatchers.IO) {
                try {
                    val c = URL("${BuildConfig.API_BASE_URL}/health").openConnection() as HttpURLConnection
                    c.requestMethod = "GET"
                    c.connectTimeout = 5000
                    c.readTimeout = 5000
                    try {
                        if (c.responseCode == 200) "متصل بالخادم بنجاح"
                        else "الخادم ردّ برمز ${c.responseCode}"
                    } finally { c.disconnect() }
                } catch (_: Exception) { "تعذر الاتصال — تحقق من الخادم والشبكة" }
            }
        }
    }

    private fun refreshEconomicContext() {
        if (!backendConfigured) {
            macroSummary = "متوقف: لم يُضبط عنوان خادم HTTPS بعد"
            calendarSummary = "متوقف: لم يُضبط عنوان خادم HTTPS بعد"
            expertSummary = "متوقف: لم يُضبط عنوان خادم HTTPS بعد"
            reversalSummary = "كاشف الانعكاس متوقف: الخادم غير مضبوط"
            return
        }
        macroSummary = "جارٍ جلب مؤشرات الدولار والعوائد..."
        calendarSummary = "جارٍ فحص الأخبار الأمريكية عالية التأثير..."
        expertSummary = "جارٍ جلب التحليل الفني متعدد الأطر..."
        reversalSummary = "جارٍ تحليل بوادر انعكاس الذهب..."
        candleSummary = "جارٍ فحص شموع MT5..."
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                fun request(path: String): JSONObject {
                    val c = URL("${BuildConfig.API_BASE_URL}$path").openConnection() as HttpURLConnection
                    c.requestMethod = "GET"
                    c.connectTimeout = 8000
                    c.readTimeout = 10000
                    try {
                        val code = c.responseCode
                        val stream = if (code in 200..299) c.inputStream else c.errorStream
                        val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        if (code !in 200..299) {
                            val detail = try { JSONObject(body).optString("detail", "HTTP $code") } catch (_: Exception) { "HTTP $code" }
                            throw IllegalStateException(detail)
                        }
                        return JSONObject(body)
                    } finally { c.disconnect() }
                }
                val macro = try {
                    val j = request("/api/v1/analysis/gold-macro")
                    val bias = j.optString("bias", "غير محدد")
                    val explanation = j.optString("explanation", "لا يوجد تفسير")
                    "الانحياز: $bias — $explanation"
                } catch (e: Exception) {
                    "غير متاح: ${e.message ?: "تعذر الاتصال بمصدر FRED"}"
                }
                val news = try {
                    val j = request("/api/v1/analysis/news-filter")
                    val decision = j.optString("decision", "غير محدد")
                    val reason = j.optString("reason", "لا يوجد تفسير")
                    val count = j.optJSONArray("active_events")?.length() ?: 0
                    val upcoming = j.optJSONArray("upcoming_events")
                    val nextEvent = if (upcoming != null && upcoming.length() > 0) {
                        val item = upcoming.optJSONObject(0)
                        if (item != null) " — القادم: ${item.optString("event")} (${item.optString("date")})" else ""
                    } else {
                        " — لا توجد أحداث عالية التأثير مجدولة في الأيام القادمة"
                    }
                    val attribution = j.optString("calendar_attribution", "Data: XOOMAR — xoomar.com/markets/api/calendar")
                    "القرار: $decision — أحداث نشطة: $count — $reason$nextEvent — المصدر: $attribution"
                } catch (e: Exception) {
                    "غير متاح: ${e.message ?: "التقويم الاقتصادي غير متصل"}"
                }
                val engine = try {
                    val j = request("/api/v1/news/status")
                    val state = j.optString("overall_status", "UNKNOWN")
                    val interval = (j.optInt("poll_interval_seconds", 300) / 60).coerceAtLeast(1)
                    val age = j.optInt("calendar_age_seconds", -1)
                    val last = j.optString("calendar_last_success_at", "لم يصل بعد")
                    "الحالة: $state — التحديث الآلي كل $interval دقائق — عمر التقويم: ${if (age >= 0) "$age ثانية" else "غير متاح"} — آخر نجاح: $last"
                } catch (e: Exception) {
                    "حالة المحرك غير متاحة حالياً: ${e.message ?: "تعذر الاتصال"}"
                }
                val headlines = try {
                    val j = request("/api/v1/news/feed")
                    val items = j.optJSONArray("headlines")
                    if (items == null || items.length() == 0) {
                        "لا توجد عناوين جديدة متاحة حالياً — الحالة: ${j.optString("status", "غير محدد")}"
                    } else {
                        (0 until minOf(3, items.length())).joinToString("\n") { index ->
                            val item = items.optJSONObject(index)
                            "• ${item?.optString("title", "عنوان غير متاح") ?: "عنوان غير متاح"} — ${item?.optString("source", "") ?: ""}"
                        }
                    }
                } catch (e: Exception) {
                    "العناوين الرسمية غير متاحة: ${e.message ?: "تعذر الاتصال"}"
                }
                var candles = "لم يرجع الخادم تفاصيل استقبال الشموع"
                var hasCandles = false
                val expert = try {
                    val j = request("/api/v1/analysis/expert/live")
                    val market = j.optJSONObject("market_data")
                    if (market != null) {
                        val counts = market.optJSONObject("candle_counts")
                        val m5 = counts?.optInt("M5", 0) ?: 0
                        val m15 = counts?.optInt("M15", 0) ?: 0
                        val h1 = counts?.optInt("H1", 0) ?: 0
                        val h4 = counts?.optInt("H4", 0) ?: 0
                        val age = market.optInt("feed_age_seconds", -1)
                        hasCandles = listOf(m5, m15, h1, h4).all { it >= 60 } && age in 0..180
                        candles = "شموع MT5: M5=$m5، M15=$m15، H1=$h1، H4=$h4 — عمر آخر دفعة: ${if (age >= 0) "$age ثانية" else "غير معروف"}"
                        if (hasCandles) candles = "وصلت الشموع بنجاح — $candles"
                        else candles = "بيانات الشموع غير مكتملة أو قديمة — $candles"
                    }
                    val dossier = j.optJSONObject("technical_dossier")
                    val entryEngine = j.optJSONObject("entry_engine")
                    val decision = entryEngine?.optString("direction", j.optString("decision", "WAIT"))
                        ?: j.optString("decision", "WAIT")
                    val score = entryEngine?.optInt("entry_quality_score_0_to_100", -1)
                        ?.takeIf { it >= 0 }?.toDouble()
                        ?: (dossier?.optDouble("confluence_score", 0.0) ?: 0.0)
                    val strategy = entryEngine?.optString("selected_strategy", "لا توجد استراتيجية")
                        ?: "لا توجد استراتيجية"
                    val blockers = entryEngine?.optJSONArray("blockers") ?: j.optJSONArray("blockers")
                    val blockText = if (blockers != null && blockers.length() > 0) {
                        (0 until minOf(4, blockers.length())).joinToString("، ") { blockers.optString(it) }
                    } else "لا توجد موانع مسجلة"
                    val setup = entryEngine?.optJSONObject("setup")
                    val entryText = if (setup != null) {
                        "دخول ${setup.optString("entry_reference")} — وقف ${setup.optString("stop_loss")} — TP2 ${setup.optJSONObject("take_profit")?.optString("TP2_2R") ?: "—"}"
                    } else "لا يوجد دخول مؤكد حالياً"
                    "محرك الدخول: $decision — جودة: ${score.toInt()}/100 — الاستراتيجية: $strategy — $entryText — الموانع: $blockText"
                } catch (e: Exception) {
                    candles = "تعذر جلب حالة شموع MT5: ${e.message ?: "خطأ اتصال"}"
                    "تعذر جلب التحليل: ${e.message ?: "خطأ اتصال بالخادم"}"
                }
                val liveReportText = try {
                    val live = request("/api/v1/analysis/live-report")
                    val candidate = live.optString("candidate_direction", "NEUTRAL")
                    val strength = live.optDouble("directional_strength_score_0_to_100", 0.0)
                    val finalDecision = live.optString("decision", "WAIT")
                    val projection = live.optJSONObject("price_projection")
                    val projectionText = when (projection?.optString("status")) {
                        "ESTIMATE" -> {
                            val dir = projection.optString("direction", candidate)
                            val directionArabic = if (dir == "SELL") "هبوط مرجعي" else "صعود مرجعي"
                            "$directionArabic — المرجعي ${projection.optDouble("reference_price")} — الأهداف ${projection.optDouble("target_1")} / ${projection.optDouble("target_2")} / ${projection.optDouble("target_3")} — الإبطال ${projection.optDouble("invalidation_level")} (المسافة ${projection.optDouble("invalidation_distance_price")} = ${projection.optDouble("invalidation_distance_atr_m5")} ATR) — عائد/مخاطرة TP2: ${projection.optDouble("target_2_reward_risk")} — ${projection.optString("quality_note")}"
                        }
                        "RISK_GEOMETRY_REJECTED" -> {
                            "سيناريو ${projection.optString("direction")} مرفوض هندسياً — المرجعي ${projection.optDouble("reference_price")} — الإبطال ${projection.optDouble("invalidation_level")} — مسافة الإبطال ${projection.optDouble("invalidation_distance_price")} (${projection.optDouble("invalidation_distance_atr_m5")} ATR) — عائد/مخاطرة TP2: ${projection.optDouble("target_2_reward_risk")} — ${projection.optString("quality_note")}"
                        }
                        else -> "مسار السعر غير متاح حالياً؛ لا توجد أفضلية اتجاهية كافية أو بيانات M5 صالحة."
                    }
                    val liveBars = live.optJSONArray("live_candles")
                    val m5Live = (0 until (liveBars?.length() ?: 0)).mapNotNull { liveBars?.optJSONObject(it) }.firstOrNull { it.optString("timeframe") == "M5" }
                    val candleText = if (m5Live != null) {
                        "M5 الحية O=${m5Live.optDouble("open")} H=${m5Live.optDouble("high")} L=${m5Live.optDouble("low")} C=${m5Live.optDouble("close")} — تقدم ${m5Live.optDouble("progress_percent")}% — ticks ${m5Live.optInt("tick_count")} — ضغط تغير السعر ${m5Live.optDouble("tick_direction_pressure_proxy")}% (تقريبي)"
                    } else "في انتظار أول Tick لتكوين الشمعة الحية"
                    val report = live.optJSONObject("closed_candle_expert_report")
                    val frameReports = report?.optJSONObject("timeframe_reports")
                    val frameText = listOf("M5", "M15", "H1", "H4").joinToString(" | ") { frame ->
                        val f = frameReports?.optJSONObject(frame)
                        if (f == null) "$frame: غير متاح" else "$frame ${f.optString("direction", "WAIT")} RSI=${f.optDouble("rsi14", 0.0)} ADX=${f.optDouble("adx14", 0.0)} بنية=${f.optString("market_structure", "غير متاحة")} نظام=${f.optString("market_regime", "غير متاح")}"
                    }
                    val reasons = report?.optJSONArray("reasons")
                    val reasonText = if (reasons != null && reasons.length() > 0) (0 until minOf(5, reasons.length())).joinToString("؛ ") { reasons.optString(it) } else "لا توجد أسباب إضافية"
                    val blockers = report?.optJSONArray("blockers")
                    val blockerText = if (blockers != null && blockers.length() > 0) (0 until minOf(5, blockers.length())).joinToString("؛ ") { blockers.optString(it) } else "لا توجد موانع مسجلة"
                    "الاتجاه المرشح: $candidate — قوة الأدلة: ${"%.1f".format(Locale.US, strength)}/100 — القرار: $finalDecision\nتوقع المسار: $projectionText\n$candleText\nالأطر: $frameText\nالأسباب: $reasonText\nأسباب WAIT/الموانع: $blockerText"
                } catch (e: Exception) {
                    "تقرير الشمعة الحية غير متاح: ${e.message ?: "تعذر الاتصال"}"
                }
                val entryPayload = try { request("/api/v1/analysis/expert/live").toString() } catch (_: Exception) { "{}" }
                val reversal = try {
                    val r = JSONObject(entryPayload).optJSONObject("early_reversal")
                    if (r == null) "الخادم لم يرسل بيانات كاشف الانعكاس؛ يلزم نشر Backend المحدّث."
                    else {
                        val stage = when (r.optString("stage")) {
                            "NO_EARLY_SIGNAL" -> "لا توجد بوادر واضحة"
                            "EARLY_WARNING" -> "إنذار مبكر"
                            "DEVELOPING" -> "انعكاس قيد التطور"
                            "CONFIRMED" -> "انعكاس فني مؤكد بالقواعد"
                            else -> "غير متاح"
                        }
                        val direction = when (r.optString("direction")) { "BUY" -> "صعود محتمل"; "SELL" -> "هبوط محتمل"; else -> "محايد" }
                        val score = r.optDouble("score_0_to_100", 0.0)
                        val target = r.opt("reference_target_level")?.takeUnless { it == JSONObject.NULL }?.toString() ?: "—"
                        val invalidation = r.opt("invalidation_level")?.takeUnless { it == JSONObject.NULL }?.toString() ?: "—"
                        val signals = r.optJSONArray("signals")
                        val evidence = if (signals != null && signals.length() > 0) (0 until minOf(6, signals.length())).joinToString("\n") { "• ${signals.optString(it)}" } else "لم تظهر أدلة انعكاس كافية بعد."
                        "${r.optString("summary", "لا يوجد تفسير")}\nالمرحلة: $stage — الاتجاه: $direction — نقاط الأدلة: ${"%.1f".format(Locale.US, score)}/100 (ليست نسبة نجاح)\nمستوى مرجعي: $target — إبطال السيناريو: $invalidation\n${r.optString("live_h4_note", "زخم H4 الحي غير متاح")}\n$evidence\nمراقبة معلوماتية فقط؛ لا تغيّر اتجاه المحرك ولا تسمح بفتح صفقة."
                    }
                } catch (e: Exception) { "كاشف الانعكاس غير متاح: ${e.message ?: "تعذر الاتصال"}" }
                val rangeSummaryText = try {
                    val regime = JSONObject(entryPayload).optJSONObject("market_regime")
                    if (regime == null) "الخادم لم يرسل تصنيف السوق؛ يلزم نشر Backend المحدّث."
                    else {
                        val state = when (regime.optString("market_regime")) {
                            "RANGE" -> "عرضي"
                            "TREND_UP" -> "اتجاه صاعد"
                            "TREND_DOWN" -> "اتجاه هابط"
                            "TRANSITION" -> "انتقالي / غير محسوم"
                            else -> "غير معروف"
                        }
                        val watch = regime.optString("range_trade_watch", "NO_RANGE_ENTRY")
                        val candidates = regime.optJSONArray("range_entry_candidates")
                        val candidateText = if (candidates != null && candidates.length() > 0) {
                            val c = candidates.optJSONObject(0) ?: JSONObject()
                            val zone = c.optJSONArray("entry_zone")
                            "فرصة ${c.optString("direction")} — منطقة ${zone?.optDouble(0)} إلى ${zone?.optDouble(1)} — إبطال ${c.optDouble("stop_invalidation")} — هدف1 ${c.optDouble("target_1")} — هدف2 ${c.optDouble("target_2")} — ${c.optString("confirmation")}"
                        } else "لا توجد صفقة مؤكدة الآن؛ حالة المراقبة: $watch"
                        val frames = regime.optJSONObject("timeframes")
                        val m15 = frames?.optJSONObject("M15")
                        val h1 = frames?.optJSONObject("H1")
                        val levels = if (m15?.optBoolean("available") == true) {
                            "M15 دعم ${m15.optDouble("support")} / مقاومة ${m15.optDouble("resistance")} / ADX ${m15.optDouble("adx14")}; H1=${h1?.optString("regime", "غير متاح")}"
                        } else "مستويات M15 غير متاحة"
                        "${regime.optString("summary")}\nالحالة: $state — إجماع النطاق: ${regime.optDouble("range_consensus_0_to_100")}/100\n$levels\n$candidateText\nالاختراق: ${regime.optString("breakout_state")}\nتحليل معلوماتي فقط؛ لا يفتح الصفقات ولا يغير شروط الدخول."
                    }
                } catch (e: Exception) { "تحليل النطاق غير متاح: ${e.message ?: "تعذر الاتصال"}" }
                val chartPayload = try { request("/api/v1/analysis/chart?timeframe=ALL").toString() } catch (_: Exception) { "{}" }
                listOf(macro, news, engine, headlines, "$expert\n$liveReportText", candles, hasCandles.toString(), chartPayload, entryPayload, reversal, rangeSummaryText)
            }
            macroSummary = result[0]
            calendarSummary = result[1]
            newsEngineSummary = result[2]
            newsHeadlinesSummary = result[3]
            expertSummary = result[4]
            reversalSummary = result[9]
            rangeSummary = result[10]
            candleSummary = result[5]
            candlesReceived = result[6] == "true"
            try {
                val chart = JSONObject(result[7])
                val candleObject = chart.optJSONObject("candles_by_timeframe")
                val reportObject = chart.optJSONObject("reports_by_timeframe")
                val parsedRows = mutableMapOf<String, List<ChartCandle>>()
                val parsedReports = mutableMapOf<String, String>()
                listOf("M1", "M5", "M15", "H1", "H4").filter { candleObject?.has(it) == true || reportObject?.has(it) == true }.forEach { frame ->
                    val rows = candleObject?.optJSONArray(frame)
                    if (rows != null) parsedRows[frame] = (0 until rows.length()).mapNotNull { i ->
                        val item = rows.optJSONObject(i) ?: return@mapNotNull null
                        ChartCandle(item.optString("time", ""), item.optDouble("open"), item.optDouble("high"), item.optDouble("low"), item.optDouble("close"))
                    }
                    val report = reportObject?.optJSONObject(frame)
                    if (report != null) {
                        val direction = report.optString("direction", "WAIT")
                        val regime = report.optString("market_regime", "غير محدد")
                        val structure = report.optString("market_structure", "غير محدد")
                        val rsi = report.optString("rsi14", "—")
                        val adx = report.optString("adx14", "—")
                        val atr = report.optString("atr14", "—")
                        val macd = report.optString("macd_histogram", "—")
                        val events = report.optJSONArray("confirmed_events")?.toString() ?: "لا يوجد"
                        val liquidity = report.optJSONArray("liquidity_pools")?.toString() ?: "غير متاحة"
                        val gaps = report.optJSONArray("recent_fair_value_gaps")?.toString() ?: "غير متاحة"
                        val evidence = report.optJSONArray("evidence")?.toString() ?: "غير متاحة"
                        parsedReports[frame] = listOf(
                            "الاتجاه: $direction",
                            "حالة السوق: $regime",
                            "هيكل السوق: $structure",
                            "RSI: $rsi  •  ADX: $adx",
                            "ATR: $atr  •  MACD: $macd",
                            "الأحداث المؤكدة: $events",
                            "مناطق السيولة: $liquidity",
                            "فجوات القيمة العادلة FVG: $gaps",
                            "الأدلة: $evidence"
                        ).joinToString("\n")
                    }
                }
                chartRowsByFrame = parsedRows.mapValues { (frame, closedRows) ->
                    // Closed MT5 bars from REST take precedence over the live provisional bar at the same timestamp.
                    mergeChartCandles(chartRowsByFrame[frame].orEmpty(), closedRows)
                }
                chartReportsByFrame = parsedReports
                val generalScore = chart.optString("confluence_score", "—")
                val generalGrade = chart.optString("confluence_grade", "غير محدد")
                val entryResponse = JSONObject(result[8])
                val entry = entryResponse.optJSONObject("entry_engine")
                if (entry == null) {
                    chartTradeLevels = ChartTradeLevels()
                    chartMeta = "محرك الدخول غير متاح حالياً؛ لا نخلط درجة توافق الاتجاه العام ($generalScore/100 — $generalGrade) مع درجة الدخول. أعد المحاولة بعد وصول دفعة شموع MT5 مكتملة."
                } else {
                    val decision = entry.optString("direction", "WAIT")
                    val score = entry.optInt("entry_quality_score_0_to_100", -1)
                    val threshold = entry.optInt("score_threshold", -1)
                    val strategyName = entry.optString("selected_strategy").takeIf { it.isNotBlank() && it != "null" } ?: "لا توجد استراتيجية مؤكدة"
                    val blockers = entry.optJSONArray("blockers")
                    val blockerText = if (blockers != null && blockers.length() > 0)
                        (0 until minOf(5, blockers.length())).joinToString("، ") { blockers.optString(it) }
                    else "لا توجد موانع مسجلة"
                    val setup = entry.optJSONObject("setup")
                    val zoneObject = setup?.optJSONObject("entry_zone") ?: setup?.optJSONObject("zone")
                    val zoneLow = zoneObject.priceValue("low", "lower", "min") ?: setup.priceValue("entry_zone_low", "zone_low")
                    val zoneHigh = zoneObject.priceValue("high", "upper", "max") ?: setup.priceValue("entry_zone_high", "zone_high")
                    val regime = entryResponse.optJSONObject("market_regime")
                    val m15Levels = regime?.optJSONObject("timeframes")?.optJSONObject("M15")
                    val m15Atr = m15Levels?.optDouble("atr14", 0.0)?.takeIf { it > 0.0 }
                    val supportLevel = m15Levels.priceValue("support")
                    val resistanceLevel = m15Levels.priceValue("resistance")
                    val srSignal = entryResponse.optJSONObject("technical_dossier")
                        ?.optJSONObject("support_resistance_reversal_signal")
                    val srZone = srSignal?.optJSONArray("entry_zone")
                    val srZoneLow = srZone?.optDouble(0)?.takeIf { it > 0.0 }
                    val srZoneHigh = srZone?.optDouble(1)?.takeIf { it > 0.0 }
                    chartTradeLevels = ChartTradeLevels(
                        direction = decision.uppercase(Locale.US),
                        entry = setup.priceValue("entry_reference", "entry", "entry_price"),
                        zoneLow = zoneLow,
                        zoneHigh = zoneHigh,
                        zoneBasis = setup?.optString("entry_zone_basis", zoneObject?.optString("basis", "") ?: "") ?: "",
                        stop = setup.priceValue("stop_loss", "stop_loss_reference", "sl"),
                        target = setup.optJSONObject("take_profit").priceValue("TP2_2R", "tp2", "target")
                            ?: setup.optJSONObject("targets").priceValue("target_2R", "target_2", "TP2_2R"),
                        quality = score,
                        support = supportLevel,
                        resistance = resistanceLevel,
                        supportZoneLow = if (supportLevel != null && m15Atr != null) supportLevel - 0.20 * m15Atr else null,
                        supportZoneHigh = if (supportLevel != null && m15Atr != null) supportLevel + 0.20 * m15Atr else null,
                        resistanceZoneLow = if (resistanceLevel != null && m15Atr != null) resistanceLevel - 0.20 * m15Atr else null,
                        resistanceZoneHigh = if (resistanceLevel != null && m15Atr != null) resistanceLevel + 0.20 * m15Atr else null,
                        srDirection = srSignal?.optString("direction", "WAIT") ?: "WAIT",
                        srEntryZoneLow = srZoneLow,
                        srEntryZoneHigh = srZoneHigh,
                        srStop = srSignal.priceValue("stop_invalidation"),
                        srTarget1 = srSignal.priceValue("target_1"),
                        srTarget2 = srSignal.priceValue("target_2"),
                        srStatus = srSignal?.optString("status", "NO_SETUP") ?: "NO_SETUP",
                        srScore = srSignal?.optInt("score", 0) ?: 0
                    )
                    val entryText = if (setup != null) {
                        "دخول ${setup.optString("entry_reference")} — وقف ${setup.optString("stop_loss")} — هدف 2R ${setup.optJSONObject("take_profit")?.optString("TP2_2R") ?: "—"}"
                    } else "لا يوجد دخول مؤكد"
                    chartMeta = "القرار: $decision  •  جودة الدخول: ${if (score >= 0) "$score/100" else "غير متاحة"} (الحد $threshold)\nالاستراتيجية: $strategyName — $entryText\nسبب الانتظار/الموانع: $blockerText\nتوافق الاتجاه العام: $generalScore/100 — $generalGrade"
                }
            } catch (_: Exception) {
                chartRowsByFrame = emptyMap()
                chartReportsByFrame = emptyMap()
                chartMeta = "تعذر قراءة بيانات الرسم والتحليل."
            }
        }
    }

    private fun submitManualTrade(direction: String, lots: String, stopPoints: String, targetPoints: String, pin: String) {
        val lotValue = lots.toDoubleOrNull()
        val stopValue = stopPoints.toDoubleOrNull()
        val targetValue = targetPoints.toDoubleOrNull()
        if (pin.length < 16 || lotValue == null || stopValue == null || targetValue == null ||
            lotValue <= 0.0 || stopValue <= 0.0 || targetValue <= 0.0) {
            manualTradeStatus = "تحقق من رمز الأمان والأرقام المدخلة؛ الرمز يجب أن يكون 16 حرفاً على الأقل."
            return
        }
        manualTradeStatus = "جارٍ إرسال طلب الصفقة اليدوية..."
        lifecycleScope.launch {
            manualTradeStatus = withContext(Dispatchers.IO) {
                try {
                    val c = URL("${BuildConfig.API_BASE_URL}/api/v1/manual/demo/request")
                        .openConnection() as HttpURLConnection
                    c.requestMethod = "POST"
                    c.connectTimeout = 8000
                    c.readTimeout = 10000
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.setRequestProperty("X-Manual-Trade-Pin", pin)
                    val payload = JSONObject()
                        .put("direction", direction)
                        .put("lots", lotValue)
                        .put("stop_loss_points", stopValue)
                        .put("take_profit_points", targetValue)
                    try {
                        c.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                        val code = c.responseCode
                        val stream = if (code in 200..299) c.inputStream else c.errorStream
                        val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        val response = JSONObject(body.ifBlank { "{}" })
                        if (code !in 200..299) {
                            response.optString("detail", "رفض الخادم الطلب (HTTP $code)")
                        } else {
                            "تم وضع طلب $direction في قائمة MT5 — رقم: ${response.optString("command_id")} — المخاطرة المقدرة: ${response.optString("estimated_risk_percent")}% . هذا ليس تأكيداً بفتح الصفقة؛ انتظر سجل قبول الأمر في MT5."
                        }
                    } finally { c.disconnect() }
                } catch (e: Exception) {
                    "تعذر إرسال الطلب: ${e.message ?: "خطأ اتصال"}"
                }
            }
        }
    }

    private fun refreshGold() {
        if (quoteLoading) return
        if (!backendConfigured) {
            goldPrice = "غير متاح"
            quoteReceived = false
            quoteStatus = "يلزم خادم HTTPS متاح؛ لا يوجد اتصال محلي من الهاتف"
            return
        }
        quoteLoading = true
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    try {
                        val c = URL("${BuildConfig.API_BASE_URL}/api/v1/market/snapshot")
                            .openConnection() as HttpURLConnection
                        c.requestMethod = "GET"
                        c.connectTimeout = 8000
                        c.readTimeout = 8000
                        try {
                            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
                            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                            val bid = j.getDouble("bid")
                            val ask = j.getDouble("ask")
                            val age = j.optInt("age_seconds", -1)
                            val spread = j.optDouble("spread_points", 0.0) * j.optDouble("point", 0.0)
                            val mid = "$" + String.format(Locale.US, "%,.2f", j.getDouble("mid"))
                            val details = "Bid ${String.format(Locale.US, "%.2f", bid)}  •  Ask ${String.format(Locale.US, "%.2f", ask)}  •  Spread ${String.format(Locale.US, "%.2f", spread)}  •  عمر السعر ${if (age >= 0) "${age}ث" else "؟"}"
                            Pair(mid, details)
                        } finally { c.disconnect() }
                    } catch (_: Exception) { null }
                }
                if (result == null) {
                    goldPrice = "غير متاح"
                    quoteReceived = false
                    quoteStatus = "تعذر جلب سعر حديث من MT5 — تحقق من اتصال المنصة"
                } else {
                    goldPrice = result.first
                    quoteReceived = true
                    quoteStatus = result.second
                }
            } finally {
                quoteLoading = false
            }
        }
    }
}

@Composable
private fun GoldAiApp(
    selectedTab: AppTab,
    onSelectTab: (AppTab) -> Unit,
    backendStatus: String,
    goldPrice: String,
    quoteStatus: String,
    quoteReceived: Boolean,
    macroSummary: String,
    calendarSummary: String,
    newsEngineSummary: String,
    newsHeadlinesSummary: String,
    expertSummary: String,
    reversalSummary: String,
    rangeSummary: String,
    candleSummary: String,
    candlesReceived: Boolean,
    chartRowsByFrame: Map<String, List<ChartCandle>>,
    chartReportsByFrame: Map<String, String>,
    chartMeta: String,
    chartTradeLevels: ChartTradeLevels,
    selectedChartFrame: String,
    onSelectChartFrame: (String) -> Unit,
    onCheckBackend: () -> Unit,
    onRefreshGold: () -> Unit,
    onRefreshContext: () -> Unit,
    manualTradeStatus: String,
    onManualTrade: (String, String, String, String, String) -> Unit
) {
    LaunchedEffect(Unit) {
        onCheckBackend()
        onRefreshGold()
        onRefreshContext()
        launch {
            while (true) {
                delay(1_000)
                onRefreshGold()
            }
        }
        launch {
            while (true) {
                delay(60_000)
                onRefreshContext()
            }
        }
    }
    Surface(Modifier.fillMaxSize(), color = Night) {
        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState())
                    .padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                TopHeader()
                when (selectedTab) {
                    AppTab.HOME -> HomePage(goldPrice, quoteStatus, quoteReceived, onRefreshGold, manualTradeStatus, onManualTrade)
                    AppTab.CHART -> ChartPage(goldPrice, quoteStatus, chartRowsByFrame, chartReportsByFrame, chartMeta, chartTradeLevels, selectedChartFrame, onSelectChartFrame, onRefreshContext)
                    AppTab.ANALYSIS -> AnalysisPage(candlesReceived, candleSummary, macroSummary, calendarSummary, newsEngineSummary, newsHeadlinesSummary, expertSummary, reversalSummary, rangeSummary, chartRowsByFrame, chartReportsByFrame, chartMeta, selectedChartFrame, onSelectChartFrame, onRefreshContext)
                    AppTab.RISK -> RiskPage()
                    AppTab.SYSTEM -> SystemPage(backendStatus, quoteReceived, onCheckBackend, onRefreshGold)
                }
                Text(
                    "GoldAI Trader  •  وضع تجريبي آمن — تنفيذ الصفقات الحقيقية معطّل",
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    color = Muted, fontSize = 10.sp
                )
            }
            NavigationBar(
                containerColor = Color(0xFF101925),
                contentColor = Color.White,
                tonalElevation = 0.dp
            ) {
                AppTab.values().forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { onSelectTab(tab) },
                        icon = { Text(tab.symbol, fontSize = 19.sp, fontWeight = FontWeight.Bold) },
                        label = { Text(tab.title, fontSize = 11.sp) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = Gold,
                            selectedTextColor = Gold,
                            indicatorColor = Color(0xFF3A3020),
                            unselectedIconColor = Muted,
                            unselectedTextColor = Muted
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun TopHeader() {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("GOLDAI", color = Gold, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 3.sp)
            Text("TRADER", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Black, letterSpacing = 1.sp)
            Text("منصة تحليل الذهب الذكية", color = Muted, fontSize = 11.sp)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Surface(color = Color(0xFF19392F), shape = RoundedCornerShape(50)) {
                Text("●  DEMO MODE", Modifier.padding(horizontal = 11.dp, vertical = 6.dp), color = Green, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
            Text("XM  /  GOLD", color = Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun HomePage(price: String, quoteStatus: String, quoteReceived: Boolean, onRefresh: () -> Unit, manualTradeStatus: String, onManualTrade: (String, String, String, String, String) -> Unit) {
    SectionHeading("نظرة عامة", "ملخص السوق وحالة التحليل")
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(22.dp)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("XAU / USD  •  GOLD", color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    Text(price, color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                    Text(quoteStatus, color = if (quoteReceived) Green else Gold, fontSize = 10.sp)
                }
                Surface(color = Color(0xFF30291C), shape = RoundedCornerShape(14.dp)) {
                    Text("AU", Modifier.padding(13.dp), color = Gold, fontSize = 20.sp, fontWeight = FontWeight.Black)
                }
            }
            Divider(color = Color(0xFF2A3748))
            Text("مصدر السعر: وسيط XM عبر جسر MetaTrader 5 — لا نعتمد سعراً خارجياً للتنفيذ.", color = Muted, fontSize = 11.sp)
            GoldButton("تحديث سعر الوسيط", onRefresh)
        }
    }

    ManualTradePanel(manualTradeStatus, onManualTrade)

    SectionHeading("قرار النظام", "الإشارة لا تتحول إلى أمر تداول تلقائي")
    Card(colors = CardDefaults.cardColors(containerColor = PanelSoft), shape = RoundedCornerShape(20.dp)) {
        Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text("WAIT  /  انتظار", color = Gold, fontSize = 21.sp, fontWeight = FontWeight.ExtraBold)
                Text("لا توجد حالياً إشارة مؤكدة صالحة للتنفيذ.", color = Color.White, fontSize = 12.sp)
                Text("سيتم تفعيل التحليل عند وصول بيانات شموع حديثة ومكتملة.", color = Muted, fontSize = 10.sp)
            }
            Surface(color = Color(0xFF3B3020), shape = RoundedCornerShape(50)) {
                Text("Ⅱ", Modifier.padding(horizontal = 15.dp, vertical = 10.dp), color = Gold, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
        }
    }

    SectionHeading("مؤشرات سريعة", "إعدادات الحماية الحالية")
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MiniMetric("رأس المال المحتسب", "80$", "حتى لو كان رصيد الحساب أكبر", Modifier.weight(1f))
        MiniMetric("الخسارة اليومية", "15$", "إجمالي اليوم، وليس لكل صفقة", Modifier.weight(1f))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MiniMetric("المخاطرة اليدوية", "0.5%", "حد أقصى من 80$ = 0.40$", Modifier.weight(1f))
        MiniMetric("المخاطرة الآلية", "0.25%", "حد أقصى من 80$ = 0.20$", Modifier.weight(1f))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MiniMetric("وضع الحساب", "PAPER", "بدون أموال حقيقية", Modifier.weight(1f))
        MiniMetric("التنفيذ الآلي", "OFF", "مغلق للحماية", Modifier.weight(1f))
    }

    SectionHeading("أقسام المنصة", "كل أداة في مساحة مستقلة")
    FeatureTile("01", "التحليل الفني", "هيكل السوق • BOS • السيولة • FVG")
    FeatureTile("02", "التحليل متعدد الأطر", "M5 • M15 • H1 • H4")
    FeatureTile("03", "إدارة رأس المال", "حجم العقد • وقف الخسارة • حدود اليوم")
    FeatureTile("04", "اختبار الاستراتيجيات", "Backtesting • الأداء • السحب")
}

@Composable
private fun ManualTradePanel(status: String, onSubmit: (String, String, String, String, String) -> Unit) {
    var direction by remember { mutableStateOf("BUY") }
    var lots by remember { mutableStateOf("") }
    var stopPoints by remember { mutableStateOf("") }
    var targetPoints by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var defaultsStatus by remember { mutableStateOf("جارٍ حساب حجم العقد ووقف الخسارة والهدف من بيانات MT5...") }
    var manualOverride by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun loadDefaults(force: Boolean = false): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val connection = URL("${BuildConfig.API_BASE_URL}/api/v1/manual/demo/defaults")
                    .openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.connectTimeout = 8000
                connection.readTimeout = 10000
                try {
                    val code = connection.responseCode
                    val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                        ?.bufferedReader()?.use { it.readText() }.orEmpty()
                    if (code !in 200..299) {
                        val detail = try { JSONObject(body).optString("detail", "HTTP $code") } catch (_: Exception) { "HTTP $code" }
                        throw IllegalStateException(detail)
                    }
                    val data = JSONObject(body)
                    withContext(Dispatchers.Main) {
                        // Auto-fill on first load/explicit refresh. Preserve user edits until reset.
                        if (force || !manualOverride) {
                            lots = data.getDouble("recommended_lots").toString()
                            stopPoints = data.getInt("stop_loss_points").toString()
                            targetPoints = data.getInt("take_profit_points").toString()
                            manualOverride = false
                        }
                        defaultsStatus = "الحساب التلقائي من MT5 جاهز: مخاطرة ${data.optString("estimated_risk_percent")}% — يمكنك تعديل اللوت وSL وTP يدوياً."
                    }
                    true
                } finally { connection.disconnect() }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    defaultsStatus = "في انتظار بيانات MT5: ${e.message ?: "تعذر حساب الإعدادات"}"
                }
                false
            }
        }
    }

    // Recalculate the manual ticket continuously from the latest broker quote and closed M5 candles.
    // A direction change also triggers an immediate refresh so the displayed ticket is never left stale.
    LaunchedEffect(direction) {
        while (true) {
            val ready = if (!manualOverride) loadDefaults() else true
            if (!ready && !manualOverride) {
                lots = ""
                stopPoints = ""
                targetPoints = ""
            }
            delay(10_000)
        }
    }

    SectionHeading("فتح صفقة يدوية", "تجاوز شروط التحليل — مع بقاء حماية الحساب إلزامية")
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { direction = "BUY" }, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = if (direction == "BUY") Green else PanelSoft, contentColor = Night)) {
                    Text("BUY / شراء", fontWeight = FontWeight.Bold)
                }
                Button(onClick = { direction = "SELL" }, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = if (direction == "SELL") Red else PanelSoft, contentColor = Color.White)) {
                    Text("SELL / بيع", fontWeight = FontWeight.Bold)
                }
            }
            OutlinedTextField(value = lots, onValueChange = { lots = it; manualOverride = true },
                modifier = Modifier.fillMaxWidth(), label = { Text("حجم العقد — تلقائي وقابل للتعديل (Lots)") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            OutlinedTextField(value = stopPoints, onValueChange = { stopPoints = it; manualOverride = true },
                modifier = Modifier.fillMaxWidth(), label = { Text("وقف الخسارة — تلقائي وقابل للتعديل (نقاط)") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(value = targetPoints, onValueChange = { targetPoints = it; manualOverride = true },
                modifier = Modifier.fillMaxWidth(), label = { Text("جني الأرباح — تلقائي وقابل للتعديل (نقاط)") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Text(defaultsStatus, color = if (lots.isNotBlank()) Green else Gold, fontSize = 10.sp)
            TextButton(onClick = { manualOverride = false; scope.launch { loadDefaults(force = true) } }) {
                Text("إعادة الحساب التلقائي من MT5 واستبدال التعديلات")
            }
            OutlinedTextField(value = pin, onValueChange = { pin = it }, modifier = Modifier.fillMaxWidth(),
                label = { Text("رمز أمان التداول اليدوي") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation())
            Text("المخاطرة القصوى 0.5% من سقف رأس مال 80$ (0.40$ للصفقة). يعاد حساب اللوت وSL وTP كل 10 ثوانٍ من Tick Value والسبريد وATR لشموع M5 المغلقة؛ SL لا يقل عن 1.5×ATR و3×السبريد، وTP=2R. عند غياب بيانات MT5 الحديثة تتوقف الإتاحة ولا يُرسل أمر قديم. DEMO فقط ويتطلب MT5 وEA شغالين.", color = Muted, fontSize = 10.sp)
            Button(
                onClick = { onSubmit(direction, lots, stopPoints, targetPoints, pin) },
                modifier = Modifier.fillMaxWidth(),
                enabled = lots.isNotBlank() && stopPoints.isNotBlank() && targetPoints.isNotBlank() && pin.length >= 16,
                colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Night)
            ) { Text("فتح الصفقة الآن", fontWeight = FontWeight.Bold) }
            Text(status, color = Gold, fontSize = 11.sp)
        }
    }
}

@Composable
private fun ChartPage(
    price: String,
    quoteStatus: String,
    chartRowsByFrame: Map<String, List<ChartCandle>>,
    chartReportsByFrame: Map<String, String>,
    chartMeta: String,
    chartTradeLevels: ChartTradeLevels,
    selectedChartFrame: String,
    onSelectChartFrame: (String) -> Unit,
    onRefreshAnalysis: () -> Unit
) {
    val availableFrames = listOf("M1", "M5", "M15", "H1", "H4")
    val effectiveFrame = selectedChartFrame
    val candles = chartRowsByFrame[effectiveFrame].orEmpty()
    val report = chartReportsByFrame[effectiveFrame] ?: "لم يصل التقرير الفني لهذا الإطار بعد."
    SectionHeading("الشارت والتحليل المباشر", "مساحة مستقلة لحركة XAUUSD ومناطق المتابعة")
    GoldButton("تحديث الشموع والتحليل الآن", onRefreshAnalysis)
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("XAUUSD  ·  GOLD", color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(price, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            Text(quoteStatus, color = Gold, fontSize = 10.sp)
        }
    }
    SectionHeading("الإطار الزمني", "الأولوية لإشارات M1 وM5 — والأطر الأكبر للسياق")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        availableFrames.forEach { frame ->
            FilterChip(
                selected = effectiveFrame == frame,
                onClick = { onSelectChartFrame(frame) },
                label = { Text(frame, fontSize = 11.sp, fontWeight = if (frame == "M1" || frame == "M5") FontWeight.Bold else FontWeight.Normal) }
            )
        }
    }
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("GOLD / USD", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(effectiveFrame, color = Gold, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
            }
            if (candles.size > 1) {
                CandlestickChart(candles, tradeLevels = chartTradeLevels, modifier = Modifier.height(390.dp))
                val last = candles.last()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("O ${String.format(Locale.US, "%.2f", last.open)}", color = Muted, fontSize = 10.sp)
                    Text("H ${String.format(Locale.US, "%.2f", last.high)}", color = Green, fontSize = 10.sp)
                    Text("L ${String.format(Locale.US, "%.2f", last.low)}", color = Red, fontSize = 10.sp)
                    Text("C ${String.format(Locale.US, "%.2f", last.close)}", color = Gold, fontSize = 10.sp)
                }
                Text("عدد الشموع المحمّلة: ${candles.size}  •  المعروض على الرسم: آخر 150 شمعة", color = Muted, fontSize = 10.sp)
            } else {
                Text("لا توجد شموع كافية لإطار $effectiveFrame. يلزم أن يرسل MT5 بيانات هذا الإطار أولاً.", color = Gold, modifier = Modifier.padding(vertical = 55.dp), fontSize = 12.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("━ EMA 9", color = Gold, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Text("━ EMA 21", color = Blue, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Text("BUY أخضر  •  SELL أحمر", color = Muted, fontSize = 10.sp)
            }
        }
    }
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("مناطق الدعم والمقاومة — M15", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(
                "الدعم: ${chartTradeLevels.support?.let { String.format(Locale.US, "%.2f", it) } ?: "بانتظار بيانات"}" +
                    "   |   منطقة الشراء: ${chartTradeLevels.supportZoneLow?.let { String.format(Locale.US, "%.2f", it) } ?: "—"} – ${chartTradeLevels.supportZoneHigh?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}",
                color = Green, fontSize = 11.sp
            )
            Text(
                "المقاومة: ${chartTradeLevels.resistance?.let { String.format(Locale.US, "%.2f", it) } ?: "بانتظار بيانات"}" +
                    "   |   منطقة البيع: ${chartTradeLevels.resistanceZoneLow?.let { String.format(Locale.US, "%.2f", it) } ?: "—"} – ${chartTradeLevels.resistanceZoneHigh?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}",
                color = Red, fontSize = 11.sp
            )
            val srStatusText = when (chartTradeLevels.srStatus) {
                "CONFIRMED_REVERSAL_CANDIDATE" -> "ارتداد مؤكد بالقواعد"
                "POTENTIAL_REVERSAL" -> "ارتداد محتمل — يحتاج متابعة"
                "WATCHING_ZONE" -> "السعر يراقب المنطقة"
                "WAITING_FOR_ZONE" -> "السعر بعيد عن مناطق الارتداد"
                "ZONE_BROKEN_WAIT" -> "تم كسر المنطقة — انتظار"
                "HIGHER_TIMEFRAME_PRESSURE_WAIT" -> "ضغط الإطار الأكبر — لا دخول"
                "DATA_INSUFFICIENT" -> "بيانات غير كافية"
                else -> "لا توجد فرصة ارتداد حالياً"
            }
            Text("حالة الارتداد: $srStatusText • قوة الإعداد ${chartTradeLevels.srScore}/100 (ليست نسبة نجاح)", color = Gold, fontSize = 11.sp)
            if (chartTradeLevels.srEntryZoneLow != null && chartTradeLevels.srEntryZoneHigh != null &&
                chartTradeLevels.srDirection in listOf("BUY", "SELL")) {
                val sideLabel = if (chartTradeLevels.srDirection == "BUY") "مرشح شراء" else "مرشح بيع"
                Text("$sideLabel داخل النطاق ${String.format(Locale.US, "%.2f", chartTradeLevels.srEntryZoneLow)} – ${String.format(Locale.US, "%.2f", chartTradeLevels.srEntryZoneHigh)}", color = if (chartTradeLevels.srDirection == "BUY") Green else Red, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text("إبطال: ${chartTradeLevels.srStop?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}  •  هدف 1: ${chartTradeLevels.srTarget1?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}  •  هدف 2: ${chartTradeLevels.srTarget2?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}", color = Muted, fontSize = 10.sp)
            }
            Text("نطاقات السعر تتغير حسب ATR وحدود M15 الفعلية؛ لا يتم تثبيت نطاق 10$ أو إصدار مرشح إلا مع تحقق شروط الارتداد. هذه توصية تحليلية وليست أمراً منفذاً.", color = Muted, fontSize = 10.sp)
        }
    }
    SectionHeading("قراءة المؤشرات والإشارات", "تقرير الإطار المختار — لا يتم اختلاق قيم عند غيابها")
    AnalysisCard("01", "تحليل فني $effectiveFrame", "EMA • RSI • MACD • ADX • ATR • البنية والسيولة", report)
    AnalysisCard("02", "قرار محرك الدخول", "الاتجاه • جودة الإعداد • منطقة الدخول • وقف الخسارة • الأهداف", chartMeta)
    Text("ملاحظة: خطوط EMA تُحسب من أسعار الإغلاق الظاهرة. بقية المؤشرات ومناطق الدخول تُعرض من تقرير الخادم فقط. البيانات المتأخرة أو غير المكتملة لا تصلح لتأكيد صفقة.", color = Muted, fontSize = 11.sp)
}

@Composable
private fun AnalysisPage(
    candlesReceived: Boolean,
    candleSummary: String,
    macroSummary: String,
    calendarSummary: String,
    newsEngineSummary: String,
    newsHeadlinesSummary: String,
    expertSummary: String,
    reversalSummary: String,
    rangeSummary: String,
    chartRowsByFrame: Map<String, List<ChartCandle>>,
    chartReportsByFrame: Map<String, String>,
    chartMeta: String,
    selectedChartFrame: String,
    onSelectChartFrame: (String) -> Unit,
    onRefreshAnalysis: () -> Unit
) {
    SectionHeading("مركز التحليل الاحترافي", "تحليل متعدد الطبقات للذهب")
    GoldButton("تحديث التحليل الآن", onRefreshAnalysis)
    StatusBanner(if (candlesReceived) "تم استلام شموع MT5 للأطر الأربعة" else "لم يتم تأكيد حداثة واكتمال شموع MT5", if (candlesReceived) Green else Gold)
    SectionHeading("التقارير الفنية", "M1 وM5 للدخول — M15 وH1 وH4 للسياق")
    listOf("M1", "M5", "M15", "H1", "H4").forEach { frame ->
        AnalysisCard(frame, "تحليل $frame", "الاتجاه • RSI • MACD • ADX • ATR • الهيكل • السيولة • FVG", chartReportsByFrame[frame] ?: "بانتظار التقرير.")
    }
    AnalysisCard("00", "حالة شموع MT5 الفعلية", "M5 • M15 • H1 • H4 — قراءة مباشرة من رد الخادم", candleSummary)
    AnalysisCard("01", "Price Action & Structure", "اتجاه السوق • Swing High/Low • BOS / CHoCH", if (candlesReceived) "تعمل على أحدث شموع MT5 المستلمة" else candleSummary)
    AnalysisCard("02", "Liquidity & Imbalance", "Equal Highs/Lows • Sweep • Fair Value Gap", if (candlesReceived) "بيانات الشموع متاحة للتحليل" else candleSummary)
    AnalysisCard("03", "Multi-Timeframe", "توافق M5 و M15 مع سياق H1 و H4", if (candlesReceived) "تم تحميل الأطر الأربعة؛ التوافق يحدده المحرك" else candleSummary)
    AnalysisCard("04", "Market Regime", "Trend • Range • Transition • Volatility", if (candlesReceived) "يتم تصنيف السوق من الشموع المستلمة" else candleSummary)
    AnalysisCard("05", "Gold Macro — FRED", "العوائد الأمريكية والدولار الأمريكي", macroSummary)
    AnalysisCard("06", "Economic News Filter", "الأحداث الأمريكية عالية التأثير ونافذة الحظر", calendarSummary)
    AnalysisCard("07", "Auto News Monitor", "تحديث تلقائي للخادم كل 5 دقائق ولعرض التطبيق كل دقيقة", newsEngineSummary)
    AnalysisCard("08", "Official Economic Headlines", "آخر العناوين من BLS والاحتياطي الفيدرالي", newsHeadlinesSummary)
    AnalysisCard("09", "Expert GOLD Technical Engine", "توافق M5/M15/H1/H4 • السيولة • BOS • FVG • خطة المخاطر", expertSummary)
    AnalysisCard("10", "Early Reversal Detector", "دايفرجنس RSI • تحوّل MACD • CHoCH/BOS • سحب السيولة • توافق M5/M15/H1/H4", reversalSummary)
    AnalysisCard("11", "Range & Entry Zone Engine", "ADX • EMA slope • Efficiency Ratio • حدود الدعم والمقاومة • رفض السعر • الاختراق الكاذب", rangeSummary)
    Text("البيانات الاقتصادية والأخبار تُعرض فقط إذا نجح الاتصال بمصادرها. تحليل الشموع لا يعمل قبل وصول OHLC حديث من MT5 Desktop/VPS.", color = Muted, fontSize = 11.sp)
}

@Composable
private fun CandlestickChart(
    candles: List<ChartCandle>,
    tradeLevels: ChartTradeLevels = ChartTradeLevels(),
    modifier: Modifier = Modifier.height(230.dp)
) {
    val visible = candles.takeLast(150)
    fun ema(period: Int): List<Double> {
        if (visible.isEmpty()) return emptyList()
        val alpha = 2.0 / (period + 1.0)
        val values = ArrayList<Double>(visible.size)
        var current = visible.first().close
        visible.forEachIndexed { index, candle ->
            current = if (index == 0) candle.close else alpha * candle.close + (1.0 - alpha) * current
            values.add(current)
        }
        return values
    }
    val ema9 = ema(9)
    val ema21 = ema(21)
    val low = visible.minOf { it.low }
    val high = visible.maxOf { it.high }
    val range = (high - low).takeIf { it > 0.0 } ?: 1.0
    Canvas(modifier.fillMaxWidth().background(PanelSoft, RoundedCornerShape(12.dp))) {
        val pad = 8.dp.toPx()
        val plotHeight = size.height - 2 * pad
        val step = size.width / visible.size
        val bodyWidth = (step * 0.58f).coerceAtLeast(2f)
        repeat(5) { n ->
            val y = pad + plotHeight * n / 4f
            drawLine(Color(0xFF344356), Offset(0f, y), Offset(size.width, y), 1f)
        }
        fun py(v: Double) = pad + ((high - v) / range * plotHeight).toFloat()
        fun drawBand(bandLow: Double?, bandHigh: Double?, tint: Color, label: String) {
            if (bandLow == null || bandHigh == null || bandHigh <= bandLow ||
                bandHigh < low || bandLow > high) return
            val top = py(minOf(bandHigh, high))
            val bottom = py(maxOf(bandLow, low))
            drawRect(tint.copy(alpha = 0.12f), Offset(0f, top), Size(size.width, (bottom - top).coerceAtLeast(2f)))
            drawContext.canvas.nativeCanvas.drawText(
                label,
                12.dp.toPx(), (top + 14.dp.toPx()).coerceIn(14.dp.toPx(), size.height - 4.dp.toPx()),
                android.graphics.Paint().apply { color = tint.toArgb(); textSize = 10.dp.toPx(); isFakeBoldText = true; isAntiAlias = true }
            )
        }
        drawBand(tradeLevels.supportZoneLow, tradeLevels.supportZoneHigh, Green, "SUPPORT BUY AREA")
        drawBand(tradeLevels.resistanceZoneLow, tradeLevels.resistanceZoneHigh, Red, "RESISTANCE SELL AREA")
        drawBand(
            tradeLevels.srEntryZoneLow, tradeLevels.srEntryZoneHigh,
            if (tradeLevels.srDirection == "BUY") Green else Red,
            if (tradeLevels.srDirection == "BUY") "SR BUY ENTRY" else "SR SELL ENTRY"
        )
        val zoneLow = tradeLevels.zoneLow
        val zoneHigh = tradeLevels.zoneHigh
        if (zoneLow != null && zoneHigh != null && zoneHigh > zoneLow &&
            zoneHigh >= low && zoneLow <= high &&
            tradeLevels.direction in listOf("BUY", "SELL")) {
            val top = py(minOf(zoneHigh, high))
            val bottom = py(maxOf(zoneLow, low))
            val zoneColor = if (tradeLevels.direction == "BUY") Green else Red
            drawRect(zoneColor.copy(alpha = 0.16f), Offset(0f, top), Size(size.width, (bottom - top).coerceAtLeast(2f)))
            drawContext.canvas.nativeCanvas.drawText(
                if (tradeLevels.zoneBasis == "M5_CLOSED_TRIGGER_CANDLE_RANGE") {
                    if (tradeLevels.direction == "BUY") "BUY TRIGGER RANGE · M5" else "SELL TRIGGER RANGE · M5"
                } else if (tradeLevels.direction == "BUY") "BUY ZONE" else "SELL ZONE",
                12.dp.toPx(), (top + 18.dp.toPx()).coerceIn(18.dp.toPx(), size.height - 4.dp.toPx()),
                android.graphics.Paint().apply { color = zoneColor.toArgb(); textSize = 12.dp.toPx(); isFakeBoldText = true; isAntiAlias = true }
            )
        }
        fun drawLevel(value: Double?, color: Color, label: String) {
            if (value == null || value < low || value > high) return
            val y = py(value)
            drawLine(color, Offset(0f, y), Offset(size.width, y), 1.8f)
            drawContext.canvas.nativeCanvas.drawText(
                "$label  ${String.format(Locale.US, "%.2f", value)}",
                12.dp.toPx(), (y - 5.dp.toPx()).coerceAtLeast(13.dp.toPx()),
                android.graphics.Paint().apply { this.color = color.toArgb(); textSize = 10.dp.toPx(); isFakeBoldText = true; isAntiAlias = true }
            )
        }
        drawLevel(tradeLevels.support, Green, "SUPPORT")
        drawLevel(tradeLevels.resistance, Red, "RESISTANCE")
        drawLevel(tradeLevels.stop, Red, "SL")
        drawLevel(tradeLevels.entry, Gold, "ENTRY")
        drawLevel(tradeLevels.target, Green, "TP")
        visible.forEachIndexed { i, c ->
            val x = step * i + step / 2f
            val tint = if (c.close >= c.open) Green else Red
            drawLine(tint, Offset(x, py(c.high)), Offset(x, py(c.low)), 1.4f)
            val y1 = py(c.open)
            val y2 = py(c.close)
            drawRect(tint, Offset(x - bodyWidth / 2f, minOf(y1, y2)), Size(bodyWidth, maxOf(2f, kotlin.math.abs(y2 - y1))))
        }
        fun drawEmaLine(values: List<Double>, tint: Color) {
            for (i in 1 until values.size) {
                val x1 = step * (i - 1) + step / 2f
                val x2 = step * i + step / 2f
                drawLine(tint, Offset(x1, py(values[i - 1])), Offset(x2, py(values[i])), 2.2f)
            }
        }
        drawEmaLine(ema9, Gold)
        drawEmaLine(ema21, Blue)
    }
}


@Composable
private fun RiskPage() {
    SectionHeading("مركز إدارة المخاطر", "الحماية تسبق البحث عن الربح")
    StatusBanner("التداول الحقيقي معطّل — Paper mode فقط", Green)
    RiskRow("رأس المال الذي يُبنى عليه الحساب", "80$ كحد أقصى — لا يعتمد الرصيد الأكبر")
    RiskRow("المخاطرة اليدوية القصوى", "0.5% من 80$ = 0.40$ — ديمو فقط")
    RiskRow("المخاطرة الآلية القصوى", "0.25% من 80$ = 0.20$ — ديمو فقط")
    RiskRow("حد الخسارة اليومية", "15$ إجمالي خسائر اليوم، وليس لكل صفقة")
    RiskRow("حساب حجم العقد", "حسب مواصفات XM من MT5")
    RiskRow("تقريب حجم العقد", "للأسفل حسب Volume Step")
    RiskRow("الحد الأدنى للعقد", "رفض الصفقة إذا تجاوز المخاطرة")
    RiskRow("بيانات العقد", "Tick Size / Tick Value / Contract Size")
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("قاعدة الحماية", color = Gold, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text("إذا كانت بيانات الوسيط ناقصة أو قديمة، أو كان الحد الأدنى للعقد يرفع المخاطرة فوق المسموح، يرفض النظام الحساب بدلاً من التخمين.", color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun SystemPage(backendStatus: String, quoteReceived: Boolean, onCheckBackend: () -> Unit, onRefresh: () -> Unit) {
    SectionHeading("مركز النظام والاتصال", "حالة الخدمات ومصدر البيانات")
    StatusRow("خادم التحليل", backendStatus, backendStatus.contains("بنجاح"))
    StatusRow("سعر GOLD من MT5", if (quoteReceived) "تم استلام السعر" else "في انتظار السعر", quoteReceived)
    StatusRow("وسيط XM", "يحتاج تأكيد الربط من MT5 Desktop", false)
    StatusRow("تنفيذ الصفقات الحقيقية", "معطّل للحماية", false)
    GoldButton("اختبار اتصال الخادم", onCheckBackend)
    OutlinedButton(
        onClick = onRefresh, modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(13.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Gold)
    ) { Text("تحديث بيانات السوق") }
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("متطلبات الربط الكامل", color = Color.White, fontWeight = FontWeight.Bold)
            Text("• تشغيل MetaTrader 5 Desktop أو VPS مع Quote Bridge", color = Muted, fontSize = 11.sp)
            Text("• تأكيد الرمز GOLD ومواصفات العقد لدى XM", color = Muted, fontSize = 11.sp)
            Text("• اختبار تدفق الأسعار والشموع قبل أي اختبار تنفيذ", color = Muted, fontSize = 11.sp)
        }
    }
    Text("API: ${BuildConfig.API_BASE_URL}", color = Muted, fontSize = 10.sp)
}

@Composable
private fun SectionHeading(title: String, subtitle: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(subtitle, color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun MiniMetric(label: String, value: String, note: String, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(13.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(label, color = Muted, fontSize = 10.sp)
            Text(value, color = Gold, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
            Text(note, color = Muted, fontSize = 9.sp)
        }
    }
}

@Composable
private fun FeatureTile(number: String, title: String, details: String) {
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(14.dp)) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(number, color = Gold, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Spacer(Modifier.width(13.dp))
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(details, color = Muted, fontSize = 10.sp)
            }
        }
    }
}

@Composable
private fun AnalysisCard(number: String, title: String, details: String, status: String) {
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Text(number, color = Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
            Text(details, color = Muted, fontSize = 10.sp)
            Text("• $status", color = Gold, fontSize = 10.sp)
        }
    }
}

@Composable
private fun RiskRow(label: String, value: String) {
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(13.dp)) {
        Row(Modifier.fillMaxWidth().padding(15.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(10.dp))
            Text(value, color = Gold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun StatusBanner(message: String, tint: Color) {
    Card(colors = CardDefaults.cardColors(containerColor = PanelSoft), shape = RoundedCornerShape(14.dp)) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("●", color = tint, fontSize = 13.sp)
            Spacer(Modifier.width(9.dp))
            Text(message, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String, good: Boolean) {
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(13.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(label, color = Muted, fontSize = 10.sp)
            Text(value, color = if (good) Green else Gold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun GoldButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick, modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Night),
        shape = RoundedCornerShape(13.dp), contentPadding = PaddingValues(vertical = 13.dp)
    ) { Text(label, fontWeight = FontWeight.Bold, fontSize = 12.sp) }
}
