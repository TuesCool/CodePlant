package com.codeplant.portal.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LlmCallResult(
    val ok: Boolean,
    val message: JSONObject? = null,
    val text: String = "",
    val toolCalls: JSONArray? = null,
    val usedEndpointName: String = "",
    val inputTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val outputTokens: Int = 0,
    val error: String = "",
)

/**
 * Pure Kotlin direct-to-LLM HTTP client enforcing user's exact routing policy:
 * 1. Always try the user's actively selected Primary Model ("主模型") first.
 * 2. If the active Primary Model hits API/token exhaustion (402/429/quota/balance/rate-limit) or error:
 *    - First fail over across any OTHER verified ("已填Key且测试连通OK") Primary Models in the persistent vault.
 *    - Only after all available Primary Models are exhausted, fail over to verified Auxiliary Models ("辅模型").
 * 3. Instant OkHttp Call.cancel() on Floating Stop Pill tap (<100ms abort).
 * 4. Prompt Cache hit telemetry capture (prompt_cache_hit_tokens / cached_tokens).
 */
class NativeLlmClient(private val cfg: SecureConfigStore) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(65, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private suspend fun Call.awaitCancellable(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { cancel() } }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) cont.resume(response) else response.close()
                }
            },
        )
    }

    private fun resolveChatUrl(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        return when {
            clean.endsWith("/chat/completions") -> clean
            clean.endsWith("/v1") || clean.endsWith("/v4") -> "$clean/chat/completions"
            clean.contains("/openai") -> "$clean/chat/completions"
            else -> "$clean/v1/chat/completions"
        }
    }

    /**
     * Ordered candidate list following user's exact routing rule:
     * [Active Primary] -> [Other Verified Primary Models] -> [Active Verified Backup] -> [Other Verified Backup Models]
     */
    private fun buildRoutingQueue(): List<ModelEndpoint> {
        val queue = mutableListOf<ModelEndpoint>()
        val seen = HashSet<String>()
        fun addIfValid(ep: ModelEndpoint) {
            if (ep.apiKey.isBlank() || ep.baseUrl.isBlank() || ep.model.isBlank()) return
            val sig = "${ep.id}|${ep.providerId}|${ep.model}"
            if (seen.add(sig)) queue.add(ep)
        }

        // 1) Active user-selected primary model
        addIfValid(cfg.getEndpoint("primary"))

        // 2) Other primary models that have key + verifiedOk == true
        cfg.listVerifiedPoolEndpoints("primary").forEach { addIfValid(it) }

        // 3) Active auxiliary (backup) model — prioritized if verifiedOk, still kept if user saved key
        val activeAux = cfg.getEndpoint("backup")
        if (activeAux.verifiedOk) addIfValid(activeAux)

        // 4) Other verified auxiliary models
        cfg.listVerifiedPoolEndpoints("backup").forEach { addIfValid(it) }

        // 5) Fallback to activeAux if configured with key even if user didn't click test yet
        if (!activeAux.verifiedOk) addIfValid(activeAux)

        return queue
    }

    suspend fun chatWithFailover(
        messages: JSONArray,
        tools: JSONArray? = null,
        maxTokens: Int = 2048,
    ): LlmCallResult {
        val queue = buildRoutingQueue()
        if (queue.isEmpty()) {
            return LlmCallResult(
                ok = false,
                error = "尚未配置可用的主模型或辅模型 API Key。请前往「设置」选择模型、粘贴 API Key 并保存测试。",
            )
        }

        val errors = mutableListOf<String>()
        for (ep in queue) {
            val res = callEndpoint(ep, messages, tools, maxTokens)
            if (res.ok) {
                cfg.setActiveRuntimeEndpoint(ep)
                return res
            }
            val roleLabel = if (ep.id == "primary") "主模型" else "辅模型"
            errors.add("$roleLabel(${ep.model}): ${res.error}")
        }
        return LlmCallResult(
            ok = false,
            error = "所有已配置的主模型与辅模型均调用失败 → ${errors.joinToString("；")}",
        )
    }

    suspend fun callEndpoint(
        ep: ModelEndpoint,
        messages: JSONArray,
        tools: JSONArray? = null,
        maxTokens: Int = 2048,
    ): LlmCallResult = withContext(Dispatchers.IO) {
        val url = resolveChatUrl(ep.baseUrl)
        val lowerModel = ep.model.lowercase()
        val isFrontierReasoning = lowerModel.startsWith("gpt-5") || lowerModel.startsWith("gpt-6") ||
            lowerModel.contains("claude-opus-5") || lowerModel.contains("claude-sonnet-5") ||
            lowerModel.contains("deepseek-reasoner")

        val payload = JSONObject().apply {
            put("model", ep.model)
            put("messages", messages)
            put("max_tokens", maxTokens.coerceIn(64, 4096))
            if (!isFrontierReasoning) {
                put("temperature", 0.2)
            }
            if (tools != null && tools.length() > 0) {
                put("tools", tools)
                put("tool_choice", "auto")
            }
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${ep.apiKey}")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        try {
            http.newCall(req).awaitCancellable().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errDetail = runCatching {
                        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
                    }.getOrDefault("")
                    return@withContext LlmCallResult(
                        ok = false,
                        usedEndpointName = "${ep.providerId}/${ep.model}",
                        error = "HTTP ${resp.code}: ${errDetail.ifBlank { raw.take(220) }}",
                    )
                }
                val json = JSONObject(raw)
                val msg = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    ?: return@withContext LlmCallResult(ok = false, error = "模型响应缺少 choices[0].message")
                val usage = json.optJSONObject("usage")
                val rawIn = usage?.optInt("prompt_tokens", 0) ?: 0
                val rawOut = usage?.optInt("completion_tokens", 0) ?: 0
                val replyTxt = msg.optString("content", "").trim()
                val inputTok = if (rawIn > 0) rawIn else ModelQuotaEngine.estimateTokens(messages.toString())
                val outTok = if (rawOut > 0) rawOut else ModelQuotaEngine.estimateTokens(replyTxt)
                val cacheHit = usage?.optInt("prompt_cache_hit_tokens", -1)?.takeIf { it >= 0 }
                    ?: usage?.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens", 0)
                    ?: 0
                val hdrLimit = resp.header("x-ratelimit-limit-tokens")?.toLongOrNull()
                val hdrRem = resp.header("x-ratelimit-remaining-tokens")?.toLongOrNull()
                cfg.recordModelUsage(ep.providerId, ep.model, inputTok, outTok, cacheHit, hdrLimit, hdrRem)
                return@withContext LlmCallResult(
                    ok = true,
                    message = msg,
                    text = replyTxt,
                    toolCalls = msg.optJSONArray("tool_calls"),
                    usedEndpointName = "${ep.providerId}/${ep.model}",
                    inputTokens = inputTok,
                    cacheReadTokens = cacheHit,
                    outputTokens = outTok,
                )
            }
        } catch (e: Exception) {
            return@withContext LlmCallResult(
                ok = false,
                usedEndpointName = "${ep.providerId}/${ep.model}",
                error = e.message ?: e.javaClass.simpleName,
            )
        }
    }

    suspend fun testEndpoint(role: String): JSONObject {
        val started = System.currentTimeMillis()
        val ep = cfg.getEndpoint(role)
        if (ep.apiKey.isBlank()) {
            return JSONObject().put("ok", false).put("error", "请先填写 API Key 并保存配置")
        }
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "Reply with OK only."))
            .put(JSONObject().put("role", "user").put("content", "请回复 OK"))
        val res = callEndpoint(ep, msgs, null, 64)
        val latency = System.currentTimeMillis() - started
        // Record verified status so smart failover strictly prioritizes verified primary/aux models!
        cfg.markModelVerified(role, ep, res.ok)
        return JSONObject()
            .put("ok", res.ok)
            .put("model", ep.model)
            .put("providerId", ep.providerId)
            .put("latencyMs", latency)
            .put("reply", res.text)
            .put("cacheHitTokens", res.cacheReadTokens)
            .put("error", res.error)
    }

    suspend fun analyzeScreenshotWithVision(imageBase64: String, width: Int, height: Int, focusHint: String): String {
        val visionEp = buildRoutingQueue().firstOrNull { it.supportsImages }
            ?: return "(当前已配置的主/辅模型均不支持直接识图；可在主模型或辅模型中任选支持 👁 识图的模型如 glm-4.6v-flash / gemini-flash-latest)"

        val contentArr = JSONArray()
            .put(
                JSONObject().put("type", "text").put(
                    "text",
                    "手机屏幕 ${width}x${height}，叠加了橙色像素参考网格。任务目标：$focusHint。\n" +
                        "请简明回答：1) 当前处于什么页面；2) 关键按钮的归一化坐标 (0-1000 范围 x,y)；3) 下一步建议点击哪里。",
                ),
            )
            .put(
                JSONObject().put("type", "image_url").put(
                    "image_url",
                    JSONObject().put("url", "data:image/jpeg;base64,$imageBase64"),
                ),
            )
        val msgs = JSONArray()
            .put(JSONObject().put("role", "user").put("content", contentArr))
        val res = callEndpoint(visionEp, msgs, null, 600)
        return if (res.ok) res.text else "(视觉识别失败: ${res.error})"
    }

    suspend fun ocrImageWithVision(imageBase64: String, mimeType: String = "image/jpeg"): JSONObject {
        val visionEp = buildRoutingQueue().firstOrNull { it.supportsImages }
            ?: return JSONObject().put("ok", false).put(
                "error",
                "未配置支持识图的模型（如 glm-4.6v-flash / gemini-flash / qwen-vl / gpt-4o），请切换到本地离线 OCR 或在设置配置识图模型。",
            )
        val contentArr = JSONArray()
            .put(
                JSONObject().put("type", "text").put(
                    "text",
                    "请精准提取图片中的全部文字、表格、公式与关键数据，保持原有段落与列表结构直接输出，不要多余解释。",
                ),
            )
            .put(
                JSONObject().put("type", "image_url").put(
                    "image_url",
                    JSONObject().put("url", "data:$mimeType;base64,$imageBase64"),
                ),
            )
        val msgs = JSONArray().put(JSONObject().put("role", "user").put("content", contentArr))
        val res = callEndpoint(visionEp, msgs, null, 2048)
        return JSONObject()
            .put("ok", res.ok)
            .put("text", res.text)
            .put("model", res.usedEndpointName)
            .put("error", res.error)
    }

    suspend fun transcribeAudioFile(audioFile: File): JSONObject = withContext(Dispatchers.IO) {
        val queue = buildRoutingQueue()
        val ep = queue.firstOrNull {
            it.providerId in setOf("openai", "bigmodel-free")
        } ?: queue.firstOrNull()
            ?: return@withContext JSONObject().put("ok", false).put("error", "尚未配置可用模型 API Key，请先在设置中配置或使用「麦克风实时语音转文字」")

        val base = ep.baseUrl.trim().trimEnd('/')
        val asrUrl = when {
            base.endsWith("/audio/transcriptions") -> base
            base.endsWith("/v1") || base.endsWith("/v4") -> "$base/audio/transcriptions"
            else -> "$base/v1/audio/transcriptions"
        }
        val asrModel = if (ep.providerId == "bigmodel-free") "glm-asr" else "whisper-1"
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", asrModel)
            .addFormDataPart(
                "file",
                audioFile.name,
                audioFile.asRequestBody("application/octet-stream".toMediaType()),
            )
            .build()
        val req = Request.Builder()
            .url(asrUrl)
            .header("Authorization", "Bearer ${ep.apiKey}")
            .post(body)
            .build()

        runCatching {
            http.newCall(req).awaitCancellable().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@use JSONObject().put("ok", false)
                        .put("error", "音频转写接口返回 HTTP ${resp.code}：${raw.take(200)}（建议改用「实时麦克风听写」）")
                }
                val text = runCatching { JSONObject(raw).optString("text") }.getOrDefault("").ifBlank { raw }
                JSONObject().put("ok", true).put("text", text.trim()).put("model", "${ep.providerId}/$asrModel")
            }
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("error", "音频转写异常：${e.message}")
        }
    }

    suspend fun probeLiveQuota(role: String = "active"): JSONObject = withContext(Dispatchers.IO) {
        val ep = if (role == "active") cfg.getCurrentlyActiveEndpoint() else cfg.getEndpoint(role)
        if (ep.apiKey.isBlank()) {
            return@withContext JSONObject()
                .put("ok", false)
                .put("quota", cfg.getActiveQuotaTelemetryJson(ep))
                .put("message", "当前未填写 API Key，显示为本地预设 Token 额度上限")
        }

        val lowerUrl = ep.baseUrl.lowercase()
        val pid = ep.providerId.lowercase()
        val probeRes: JSONObject? = runCatching {
            when {
                pid == "deepseek-official" || lowerUrl.contains("api.deepseek.com") -> {
                    val req = Request.Builder()
                        .url("https://api.deepseek.com/user/balance")
                        .header("Authorization", "Bearer ${ep.apiKey}")
                        .get()
                        .build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val j = JSONObject(resp.body?.string().orEmpty())
                        val info = j.optJSONArray("balance_infos")?.optJSONObject(0) ?: return@use null
                        val cur = info.optString("currency", "CNY")
                        val totalBal = info.optString("total_balance", "0")
                        val granted = info.optString("granted_balance", "0").toDoubleOrNull() ?: 0.0
                        val topped = info.optString("topped_up_balance", "0").toDoubleOrNull() ?: 0.0
                        val totalNum = totalBal.toDoubleOrNull() ?: (granted + topped)
                        val baseline = if (totalNum > 10.0) totalNum else 10.0
                        val pct = ((totalNum * 100.0) / baseline).toInt().coerceIn(0, 100)
                        val sym = if (cur == "USD") "$" else "¥"
                        cfg.saveLiveQuotaSnapshot(
                            providerId = ep.providerId,
                            model = ep.model,
                            totalLabel = "${sym}${String.format("%.2f", baseline)}",
                            remainingLabel = "${sym}$totalBal",
                            remainingPct = pct,
                            source = "deepseek_api",
                        )
                        JSONObject().put("ok", true).put("message", "✅ 已刷新 DeepSeek 实时余额：$sym$totalBal $cur")
                    }
                }
                lowerUrl.contains("openrouter.ai") -> {
                    val req = Request.Builder()
                        .url("https://openrouter.ai/api/v1/key")
                        .header("Authorization", "Bearer ${ep.apiKey}")
                        .get()
                        .build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use null
                        val limit = data.optDouble("limit", -1.0)
                        val rem = data.optDouble("limit_remaining", -1.0)
                        if (limit > 0 && rem >= 0) {
                            val pct = ((rem * 100.0) / limit).toInt().coerceIn(0, 100)
                            cfg.saveLiveQuotaSnapshot(
                                providerId = ep.providerId,
                                model = ep.model,
                                totalLabel = "$${String.format("%.2f", limit)}",
                                remainingLabel = "$${String.format("%.2f", rem)}",
                                remainingPct = pct,
                                source = "openrouter_api",
                            )
                            JSONObject().put("ok", true).put("message", "✅ 已刷新 OpenRouter 余额：$${String.format("%.2f", rem)} / $${String.format("%.2f", limit)}")
                        } else null
                    }
                }
                lowerUrl.contains("siliconflow") -> {
                    val req = Request.Builder()
                        .url("https://api.siliconflow.cn/v1/user/info")
                        .header("Authorization", "Bearer ${ep.apiKey}")
                        .get()
                        .build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use null
                        val bal = data.optString("totalBalance", data.optString("balance", "")).toDoubleOrNull() ?: return@use null
                        val base = if (bal > 14.0) bal else 14.0
                        val pct = ((bal * 100.0) / base).toInt().coerceIn(0, 100)
                        cfg.saveLiveQuotaSnapshot(
                            providerId = ep.providerId,
                            model = ep.model,
                            totalLabel = "¥${String.format("%.2f", base)}",
                            remainingLabel = "¥${String.format("%.2f", bal)}",
                            remainingPct = pct,
                            source = "siliconflow_api",
                        )
                        JSONObject().put("ok", true).put("message", "✅ 已刷新 SiliconFlow 余额：¥${String.format("%.2f", bal)}")
                    }
                }
                else -> null
            }
        }.getOrNull()

        if (probeRes != null) {
            return@withContext probeRes.put("quota", cfg.getActiveQuotaTelemetryJson(ep))
        }
        JSONObject()
            .put("ok", true)
            .put("quota", cfg.getActiveQuotaTelemetryJson(ep))
            .put("message", "当前服务商（${ep.providerId}）无公开余额接口，已按响应头与实际 Token 消耗实时追踪剩余额度（可在下方自定义 Token 总上限）。")
    }
}
