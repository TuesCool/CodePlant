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
 * Pure Kotlin direct-to-LLM HTTP client with:
 * - Safe max_tokens=4096 across DeepSeek / GLM / Qwen / ModelScope
 * - Automatic failover from primary -> backup model on 402/429/5xx/network failure
 * - Immediate OkHttp Call.cancel() when user taps Floating Stop Pill (<100ms abort!)
 * - Real Prompt Cache telemetry capture (prompt_cache_hit_tokens / cached_tokens)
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
            else -> "$clean/v1/chat/completions"
        }
    }

    suspend fun chatWithFailover(
        messages: JSONArray,
        tools: JSONArray? = null,
        maxTokens: Int = 2048,
    ): LlmCallResult {
        val primary = cfg.getEndpoint("primary")
        if (primary.apiKey.isBlank()) {
            return LlmCallResult(
                ok = false,
                error = "尚未配置主模型 API Key。请前往「设置」一键启用 DeepSeek 或智谱免费 GLM 模型。",
            )
        }
        val first = callEndpoint(primary, messages, tools, maxTokens)
        if (first.ok) return first

        // Failover to backup endpoint if configured!
        val backup = cfg.getEndpoint("backup")
        if (backup.apiKey.isNotBlank() && backup.baseUrl.isNotBlank()) {
            val second = callEndpoint(backup, messages, tools, maxTokens)
            if (second.ok) return second
            return LlmCallResult(
                ok = false,
                error = "主模型 (${primary.model}) 失败：${first.error}；备用模型 (${backup.model}) 也失败：${second.error}",
            )
        }
        return first
    }

    suspend fun callEndpoint(
        ep: ModelEndpoint,
        messages: JSONArray,
        tools: JSONArray? = null,
        maxTokens: Int = 2048,
    ): LlmCallResult = withContext(Dispatchers.IO) {
        val url = resolveChatUrl(ep.baseUrl)
        val payload = JSONObject().apply {
            put("model", ep.model)
            put("messages", messages)
            put("max_tokens", maxTokens.coerceIn(64, 4096))
            put("temperature", 0.2)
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
                        usedEndpointName = "${ep.name}/${ep.model}",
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
                    usedEndpointName = "${ep.name}/${ep.model}",
                    inputTokens = inputTok,
                    cacheReadTokens = cacheHit,
                    outputTokens = outTok,
                )
            }
        } catch (e: Exception) {
            return@withContext LlmCallResult(
                ok = false,
                usedEndpointName = "${ep.name}/${ep.model}",
                error = e.message ?: e.javaClass.simpleName,
            )
        }
    }

    suspend fun testEndpoint(role: String): JSONObject {
        val started = System.currentTimeMillis()
        val ep = cfg.getEndpoint(role)
        if (ep.apiKey.isBlank()) {
            return JSONObject().put("ok", false).put("error", "请先填写 API Key")
        }
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "Reply with OK only."))
            .put(JSONObject().put("role", "user").put("content", "请回复 OK"))
        val res = callEndpoint(ep, msgs, null, 64)
        val latency = System.currentTimeMillis() - started
        return JSONObject()
            .put("ok", res.ok)
            .put("model", ep.model)
            .put("latencyMs", latency)
            .put("reply", res.text)
            .put("cacheHitTokens", res.cacheReadTokens)
            .put("error", res.error)
    }

    suspend fun analyzeScreenshotWithVision(imageBase64: String, width: Int, height: Int, focusHint: String): String {
        val vision = cfg.getEndpoint("vision").takeIf { it.apiKey.isNotBlank() }
            ?: cfg.getEndpoint("primary").takeIf { it.apiKey.isNotBlank() && it.supportsImages }
            ?: return "(未配置识图模型；可在「设置」激活智谱免费 glm-4.6v-flash 或 DeepSeek deepseek-flash)"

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
        val res = callEndpoint(vision, msgs, null, 600)
        return if (res.ok) res.text else "(视觉识别失败: ${res.error})"
    }
}
