package com.codeplant.portal.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 「原理明」Official Model Documentation & Incremental Update Sync Engine.
 * - Fetches official release notes / API docs for the selected model provider.
 * - Extracts key structured highlights and APPENDS them to local SQLite `model_knowledge_updates`
 *   on top of the built-in encyclopedia tree (never overwrites existing knowledge!).
 */
class ModelKnowledgeEngine(private val db: CodePlantDb) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun officialUrlsFor(providerId: String): List<Pair<String, String>> = when (providerId) {
        "bigmodel-free" -> listOf(
            "智谱 BigModel 开放平台更新" to "https://docs.bigmodel.cn/cn/guide/start/model-overview",
            "Z.AI 官方模型文档" to "https://docs.z.ai/guides/overview/concept",
        )
        "deepseek-official" -> listOf(
            "DeepSeek API 官方新闻与变更日志" to "https://api-docs.deepseek.com/updates",
            "DeepSeek 参数与缓存文档" to "https://api-docs.deepseek.com/quick_start/parameter_settings",
        )
        "dashscope", "modelscope-free" -> listOf(
            "通义千问 Qwen 官方博客与发布说明" to "https://qwenlm.github.io/blog/",
            "阿里云百炼模型文档" to "https://help.aliyun.com/zh/model-studio/models",
        )
        "google-gemini" -> listOf(
            "Google Gemini API Release Notes" to "https://ai.google.dev/gemini-api/docs/changelog",
            "Gemini Models 概览" to "https://ai.google.dev/gemini-api/docs/models",
        )
        "anthropic" -> listOf(
            "Anthropic Claude Release Notes" to "https://docs.anthropic.com/en/release-notes/api",
            "Claude Prompting Best Practices" to "https://docs.anthropic.com/en/docs/build-with-claude/prompt-engineering/overview",
        )
        "openai" -> listOf(
            "OpenAI API Changelog" to "https://platform.openai.com/docs/changelog",
            "OpenAI Models 文档" to "https://platform.openai.com/docs/models",
        )
        else -> emptyList()
    }

    suspend fun syncOfficialUpdate(providerId: String, modelId: String): JSONObject = withContext(Dispatchers.IO) {
        val sources = officialUrlsFor(providerId)
        if (sources.isEmpty()) {
            return@withContext JSONObject()
                .put("ok", false)
                .put("error", "暂未映射该厂商的官方文档地址")
        }

        val modelKey = "$providerId/$modelId"
        var fetchedTitle = ""
        var fetchedUrl = ""
        val extractedPoints = mutableListOf<String>()

        for ((label, url) in sources) {
            val html = fetchHtml(url) ?: continue
            val cleanTitle = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(html)?.groupValues?.get(1)?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            fetchedTitle = if (cleanTitle.isNotBlank()) "$label · ${cleanTitle.take(42)}" else label
            fetchedUrl = url

            val text = html
                .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("<(h1|h2|h3|li|p|tr)[^>]*>", RegexOption.IGNORE_CASE), "\n")
                .replace(Regex("<[^>]+>"), " ")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace(Regex("[ \\t]+"), " ")

            val lines = text.split("\n")
                .map { it.trim() }
                .filter { it.length in 18..220 }
                .filterNot { it.startsWith("cookie", true) || it.startsWith("sign in", true) || it.contains("javascript", true) }

            // Prioritize lines mentioning the model, version dates, temperature/top_p/cache/context/thinking
            val kwRegex = Regex("(202[5-7]|${Regex.escape(modelId.substringBefore('-'))}|temperature|top_p|cache|context|thinking|reason|vision|tool|update|release|模型|推理|缓存|参数|上下文|发布)", RegexOption.IGNORE_CASE)
            val topLines = lines.filter { kwRegex.containsMatchIn(it) }.distinct().take(6)
                .ifEmpty { lines.distinct().take(5) }
            extractedPoints.addAll(topLines)
            if (extractedPoints.size >= 4) break
        }

        if (extractedPoints.isEmpty()) {
            return@withContext JSONObject()
                .put("ok", false)
                .put("error", "当前网络暂无法直连 $providerId 官网文档页（部分海外文档需代理），原有内置「原理明」知识树保持完整可用。")
        }

        val formattedSummary = buildString {
            appendLine("📌 同步时间：${CodePlantDb.isoNow().replace('T', ' ')}")
            appendLine("📎 关联模型：$modelId")
            appendLine()
            extractedPoints.distinct().take(6).forEachIndexed { idx, line ->
                appendLine("${idx + 1}. $line")
            }
        }.trim()

        val saved = db.appendModelKnowledgeUpdate(
            modelKey = modelKey,
            title = fetchedTitle.ifBlank { "$providerId 官网重点更新" },
            summary = formattedSummary,
            sourceUrl = fetchedUrl,
        )

        JSONObject()
            .put("ok", true)
            .put("modelKey", modelKey)
            .put("update", saved)
            .put("allUpdates", db.listModelKnowledgeUpdates(modelKey))
    }

    fun getUpdatesForModel(providerId: String, modelId: String): JSONArray {
        return db.listModelKnowledgeUpdates("$providerId/$modelId")
    }

    private fun fetchHtml(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Xiaomi 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()?.take(180_000)
        }
    }.getOrNull()
}
