package com.codeplant.portal.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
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
            if (res.ok) return res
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
                val inputTok = usage?.optInt("prompt_tokens", 0) ?: 0
                val outTok = usage?.optInt("completion_tokens", 0) ?: 0
                val cacheHit = usage?.optInt("prompt_cache_hit_tokens", -1)?.takeIf { it >= 0 }
                    ?: usage?.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens", 0)
                    ?: 0
                if (inputTok + outTok + cacheHit > 0) {
                    cfg.recordTokenUsage(inputTok, cacheHit, outTok)
                }
                return@withContext LlmCallResult(
                    ok = true,
                    message = msg,
                    text = msg.optString("content", "").trim(),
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
}
