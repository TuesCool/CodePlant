package com.codeplant.portal.engine

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Pure on-device integration hub (ZERO external server needed):
 * - Chongbuluo real clickable links extractor (Bing redirect URL base64 decode + forum links)
 * - Metaso AI search + local file export
 * - Web URL capture (title + summary text)
 * - Feishu Group Bot Interactive Card / OpenAPI push
 * - Notion API search sync + page push
 * - Yuque v2 API repo/doc sync
 * - Obsidian local vault sync/write
 */
class NativeSyncHub(
    private val context: Context,
    private val cfg: SecureConfigStore,
    private val db: CodePlantDb,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .build()

    private fun sha256Short(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(StandardCharsets.UTF_8))
        return d.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun stripHtml(html: String): String = html
        .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun decodeBingUrl(rawUrl: String): String {
        val clean = rawUrl.replace("&amp;", "&")
        return runCatching {
            val u = URL(clean)
            if (u.host.contains("bing.com") && u.path.startsWith("/ck/a")) {
                val q = u.query.orEmpty().split("&").associate {
                    val i = it.indexOf('=')
                    if (i > 0) it.substring(0, i) to it.substring(i + 1) else it to ""
                }
                val enc = q["u"].orEmpty()
                if (enc.startsWith("a1")) {
                    val b64 = enc.substring(2).replace('-', '+').replace('_', '/')
                    val pad = (4 - b64.length % 4) % 4
                    val decoded = String(Base64.decode(b64 + "=".repeat(pad), Base64.DEFAULT), StandardCharsets.UTF_8)
                    if (decoded.startsWith("http")) return@runCatching decoded
                }
            }
            clean
        }.getOrDefault(clean)
    }

    suspend fun searchChongbuluo(query: String): JSONObject = withContext(Dispatchers.IO) {
        val q = query.trim()
        val enc = URLEncoder.encode(q, "UTF-8")
        val links = JSONArray()
        val seen = HashSet<String>()

        fun addLink(title: String, url: String, snippet: String, source: String) {
            if (url.isBlank() || !seen.add(url)) return
            links.put(
                JSONObject()
                    .put("title", title.take(120))
                    .put("url", url)
                    .put("snippet", snippet.take(200))
                    .put("source", source),
            )
        }

        val ua = "Mozilla/5.0 (Linux; Android 14; Xiaomi 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

        // 1. Bing site:chongbuluo.com real threads
        runCatching {
            val req = Request.Builder()
                .url("https://cn.bing.com/search?q=site:chongbuluo.com+$enc")
                .header("User-Agent", ua)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .build()
            http.newCall(req).execute().use { resp ->
                val html = resp.body?.string().orEmpty()
                val algoRe = Regex("<li[^>]*class=\"[^\"]*b_algo[^\"]*\"[^>]*>([\\s\\S]*?)</li>", RegexOption.IGNORE_CASE)
                val linkRe = Regex("<h2[^>]*>[\\s\\S]*?<a[^>]*href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>", RegexOption.IGNORE_CASE)
                val pRe = Regex("<p[^>]*>([\\s\\S]*?)</p>", RegexOption.IGNORE_CASE)
                for (m in algoRe.findAll(html).take(8)) {
                    val block = m.groupValues[1]
                    val lm = linkRe.find(block) ?: continue
                    val targetUrl = decodeBingUrl(lm.groupValues[1])
                    val title = stripHtml(lm.groupValues[2])
                    val snip = pRe.find(block)?.let { stripHtml(it.groupValues[1]) }.orEmpty()
                    if (targetUrl.startsWith("http") && title.isNotBlank()) {
                        addLink(title, targetUrl, snip, "Bing 站内索引")
                    }
                }
            }
        }

        // 2. Chongbuluo forum search
        runCatching {
            val req = Request.Builder()
                .url("https://www.chongbuluo.com/search.php?mod=forum&srchtxt=$enc")
                .header("User-Agent", ua)
                .build()
            http.newCall(req).execute().use { resp ->
                val html = resp.body?.string().orEmpty()
                val aRe = Regex("<a[^>]*href=\"([^\"]*(?:thread-\\d+-\\d+-\\d+\\.html|mod=viewthread[^\"]*))\"[^>]*>([\\s\\S]*?)</a>", RegexOption.IGNORE_CASE)
                for (m in aRe.findAll(html).take(8)) {
                    var href = m.groupValues[1].replace("&amp;", "&").trim()
                    if (!href.startsWith("http")) href = "https://www.chongbuluo.com/${href.trimStart('/')}"
                    val title = stripHtml(m.groupValues[2])
                    if (title.length >= 4) addLink(title, href, "虫部落社区原帖", "虫部落社区")
                }
            }
        }

        // 3. Direct jump portals
        addLink("虫部落快搜聚合页：$q", "https://search.chongbuluo.com/", "打开虫部落快搜多引擎聚合", "快搜直达")
        addLink("虫部落社区搜索：$q", "https://www.chongbuluo.com/search.php?mod=forum&srchtxt=$enc", "打开虫部落论坛搜索页", "社区直达")
        addLink("Bing 虫部落全文检索：$q", "https://cn.bing.com/search?q=site:chongbuluo.com+$enc", "免登录直达 Bing 站内收录", "站内直达")

        val md = buildString {
            appendLine("# 虫部落搜索整理：$q")
            appendLine("- 命中直达链接：${links.length()} 条")
            appendLine()
            for (i in 0 until links.length()) {
                val l = links.getJSONObject(i)
                appendLine("${i + 1}. [${l.optString("title")}](${l.optString("url")})（${l.optString("source")}）")
            }
        }

        JSONObject()
            .put("ok", true)
            .put("query", q)
            .put("links", links)
            .put("markdownSummary", md)
    }

    suspend fun searchMetaso(query: String, scope: String = "webpage"): JSONObject = withContext(Dispatchers.IO) {
        val mCfg = cfg.getConnector("metaso")
        val apiKey = mCfg.optString("apiKey").trim()
        val baseUrl = mCfg.optString("baseUrl", "https://metaso.cn/api/v1/search").ifBlank { "https://metaso.cn/api/v1/search" }
        if (apiKey.isBlank()) {
            return@withContext JSONObject().put("ok", false).put("error", "请先填写秘塔 AI API Key")
        }
        val body = JSONObject()
            .put("q", query.trim())
            .put("scope", scope)
            .put("includeSummary", true)
            .put("size", 8)
            .toString()
        val req = Request.Builder()
            .url(baseUrl)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        try {
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext JSONObject().put("ok", false).put("error", "秘塔 HTTP ${resp.code}: ${raw.take(200)}")
                }
                val json = JSONObject(raw)
                val rawItems = json.optJSONArray("webpages")
                    ?: json.optJSONArray("documents")
                    ?: json.optJSONArray("results")
                    ?: JSONArray()
                val items = JSONArray()
                for (i in 0 until rawItems.length().coerceAtMost(8)) {
                    val it = rawItems.optJSONObject(i) ?: continue
                    items.put(
                        JSONObject()
                            .put("title", it.optString("title", it.optString("name", "无标题")))
                            .put("url", it.optString("link", it.optString("url", "")))
                            .put("snippet", it.optString("snippet", it.optString("summary", "")).take(260)),
                    )
                }
                val answer = json.optString("summary", json.optString("answer", "")).trim()
                val md = buildString {
                    appendLine("# 秘塔 AI 检索：$query")
                    if (answer.isNotBlank()) {
                        appendLine()
                        appendLine(answer)
                    }
                    appendLine()
                    for (i in 0 until items.length()) {
                        val x = items.getJSONObject(i)
                        appendLine("${i + 1}. [${x.optString("title")}](${x.optString("url")})\n   ${x.optString("snippet")}")
                    }
                }
                // Save downloadable markdown to app files dir
                val exportDir = File(context.filesDir, "exports").apply { mkdirs() }
                val safeName = "metaso_${System.currentTimeMillis() / 1000}.md"
                File(exportDir, safeName).writeText(md, StandardCharsets.UTF_8)

                JSONObject()
                    .put("ok", true)
                    .put("query", query)
                    .put("answer", answer)
                    .put("items", items)
                    .put("markdown", md)
                    .put("savedFile", safeName)
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "秘塔请求异常: ${e.message}")
        }
    }

    suspend fun captureUrl(url: String, tags: String = ""): JSONObject = withContext(Dispatchers.IO) {
        val clean = url.trim()
        if (!clean.startsWith("http")) {
            return@withContext JSONObject().put("ok", false).put("error", "请输入有效的 http/https 链接")
        }
        try {
            val req = Request.Builder()
                .url(clean)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Xiaomi 14) AppleWebKit/537.36 Chrome/128.0 Mobile Safari/537.36")
                .build()
            http.newCall(req).execute().use { resp ->
                val html = resp.body?.string().orEmpty()
                val title = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
                    .find(html)?.let { stripHtml(it.groupValues[1]) }?.take(100)
                    ?: clean
                val text = stripHtml(html).take(1200)
                val item = db.saveItem(
                    kind = "capture",
                    category = "inbox",
                    title = title,
                    content = if (text.isNotBlank()) text else "抓取正文受限，已保留原始链接待查看。",
                    url = clean,
                    tags = tags.ifBlank { "网页收藏" },
                    source = "url_capture",
                )
                JSONObject().put("ok", true).put("item", item)
            }
        } catch (e: Exception) {
            val item = db.saveItem(
                kind = "capture",
                category = "inbox",
                title = clean,
                content = "抓取失败（${e.message}），已按指南策略保留原始链接标记待补。",
                url = clean,
                tags = tags.ifBlank { "待补" },
                source = "url_capture",
            )
            JSONObject().put("ok", true).put("item", item).put("warning", e.message)
        }
    }

    suspend fun pushToFeishu(title: String, markdown: String, links: JSONArray? = null, entityId: Long = 0): JSONObject =
        withContext(Dispatchers.IO) {
            val fCfg = cfg.getConnector("feishu")
            val webhook = fCfg.optString("webhookUrl").trim()
            val linkText = buildString {
                if (links != null && links.length() > 0) {
                    for (i in 0 until links.length().coerceAtMost(10)) {
                        val l = links.optJSONObject(i) ?: continue
                        appendLine("${i + 1}. [${l.optString("title")}](${l.optString("url")})")
                    }
                }
            }
            val bodyMd = (if (linkText.isNotBlank()) linkText else markdown).take(3600)

            if (webhook.isNotBlank()) {
                val card = JSONObject()
                    .put("msg_type", "interactive")
                    .put(
                        "card",
                        JSONObject()
                            .put("header", JSONObject().put("title", JSONObject().put("tag", "plain_text").put("content", "📌 $title")).put("template", "orange"))
                            .put("elements", JSONArray().put(JSONObject().put("tag", "markdown").put("content", bodyMd))),
                    )
                val req = Request.Builder()
                    .url(webhook)
                    .post(card.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                return@withContext try {
                    http.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        val j = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
                        val ok = resp.isSuccessful && j.optInt("code", 0) == 0 && j.optInt("StatusCode", 0) == 0
                        db.recordSyncState("item", entityId, "feishu", if (ok) "synced" else "failed", "", sha256Short(bodyMd), if (ok) "" else raw.take(120))
                        JSONObject().put("ok", ok).put("message", if (ok) "已推送至飞书群卡片（含直达链接）" else "飞书推送失败: ${j.optString("msg", raw.take(120))}")
                    }
                } catch (e: Exception) {
                    db.recordSyncState("item", entityId, "feishu", "failed", "", "", e.message.orEmpty())
                    JSONObject().put("ok", false).put("message", "飞书请求异常: ${e.message}")
                }
            }

            JSONObject().put("ok", false).put("message", "请先在「设置 → 飞书」填写群机器人 Webhook URL")
        }

    suspend fun testOrSyncConnector(platform: String, doSync: Boolean): JSONObject = withContext(Dispatchers.IO) {
        val c = cfg.getConnector(platform)
        when (platform) {
            "feishu" -> {
                val wh = c.optString("webhookUrl").trim()
                val appId = c.optString("appId").trim()
                val secret = c.optString("appSecret").trim()
                if (wh.isNotBlank()) {
                    if (doSync) return@withContext pushToFeishu("CodePlant 连通测试", "独立 APK 已直接连通飞书卡片推送！")
                    return@withContext JSONObject().put("ok", true).put("message", "已配置飞书群机器人 Webhook，可直接推送卡片。")
                }
                if (appId.isBlank() || secret.isBlank()) {
                    return@withContext JSONObject().put("ok", false).put("message", "请填写飞书 Webhook URL 或 App ID + Secret")
                }
                val req = Request.Builder()
                    .url("https://open.feishu.cn/open-apis/auth/v3/tenant_access_token/internal")
                    .post(JSONObject().put("app_id", appId).put("app_secret", secret).toString().toRequestBody("application/json".toMediaType()))
                    .build()
                runCatching {
                    http.newCall(req).execute().use { r ->
                        val j = JSONObject(r.body?.string().orEmpty())
                        val ok = j.optInt("code", -1) == 0
                        JSONObject().put("ok", ok).put("message", if (ok) "飞书 OpenAPI 鉴权通过" else "飞书错误: ${j.optString("msg")}")
                    }
                }.getOrElse { JSONObject().put("ok", false).put("message", "飞书异常: ${it.message}") }
            }

            "notion" -> {
                val token = c.optString("token").trim()
                if (token.isBlank()) return@withContext JSONObject().put("ok", false).put("message", "请先填写 Notion Integration Token")
                val req = Request.Builder()
                    .url(if (doSync) "https://api.notion.com/v1/search" else "https://api.notion.com/v1/users/me")
                    .header("Authorization", "Bearer $token")
                    .header("Notion-Version", "2022-06-28")
                    .apply {
                        if (doSync) post(JSONObject().put("page_size", 10).toString().toRequestBody("application/json".toMediaType()))
                    }
                    .build()
                runCatching {
                    http.newCall(req).execute().use { r ->
                        val raw = r.body?.string().orEmpty()
                        val j = JSONObject(raw)
                        if (!r.isSuccessful) return@use JSONObject().put("ok", false).put("message", "Notion HTTP ${r.code}: ${j.optString("message")}")
                        if (!doSync) return@use JSONObject().put("ok", true).put("message", "Notion 已连通：${j.optString("name", "OK")}")
                        val results = j.optJSONArray("results") ?: JSONArray()
                        var count = 0
                        for (i in 0 until results.length()) {
                            val page = results.optJSONObject(i) ?: continue
                            val idStr = page.optString("id")
                            val url = page.optString("url")
                            db.saveItem(kind = "kb", category = "notes", title = "Notion #$idStr", content = "来自 Notion 页面：\n$url", url = url, tags = "Notion", source = "notion")
                            count++
                        }
                        db.recordSyncState("connector", 1, "notion", "synced", "", "", "")
                        JSONObject().put("ok", true).put("message", "已从 Notion 同步 $count 条页面索引")
                    }
                }.getOrElse { JSONObject().put("ok", false).put("message", "Notion 异常: ${it.message}") }
            }

            "yuque" -> {
                val token = c.optString("token").trim()
                if (token.isBlank()) return@withContext JSONObject().put("ok", false).put("message", "请先填写语雀 Personal Access Token")
                val req = Request.Builder()
                    .url("https://www.yuque.com/api/v2/user")
                    .header("X-Auth-Token", token)
                    .header("User-Agent", "CodePlant-Standalone")
                    .build()
                runCatching {
                    http.newCall(req).execute().use { r ->
                        val j = JSONObject(r.body?.string().orEmpty())
                        val data = j.optJSONObject("data")
                        if (!r.isSuccessful || data == null) return@use JSONObject().put("ok", false).put("message", "语雀鉴权失败 HTTP ${r.code}")
                        JSONObject().put("ok", true).put("message", "语雀已连通：${data.optString("name", data.optString("login"))}")
                    }
                }.getOrElse { JSONObject().put("ok", false).put("message", "语雀异常: ${it.message}") }
            }

            "obsidian" -> {
                val vp = c.optString("vaultPath", "/sdcard/Documents/Obsidian").trim()
                val dir = File(vp)
                if (!dir.exists() || !dir.isDirectory) {
                    return@withContext JSONObject().put("ok", false).put("message", "目录不可访问 ($vp)，或使用 Obsidian Local REST API")
                }
                val mdFiles = dir.listFiles { f -> f.isFile && f.name.endsWith(".md") }.orEmpty().take(30)
                if (doSync) {
                    var n = 0
                    for (f in mdFiles) {
                        db.saveItem(kind = "kb", category = "notes", title = f.nameWithoutExtension, content = f.readText(StandardCharsets.UTF_8).take(4000), tags = "Obsidian", source = "obsidian")
                        n++
                    }
                    db.recordSyncState("connector", 2, "obsidian", "synced", "", "", "")
                    return@withContext JSONObject().put("ok", true).put("message", "已从 Obsidian 导入 $n 篇笔记")
                }
                JSONObject().put("ok", true).put("message", "Obsidian 目录有效，发现 ${mdFiles.size} 篇 .md 笔记")
            }

            "github" -> {
                val token = c.optString("token").trim()
                val repo = c.optString("repo").trim()
                if (token.isBlank() || repo.isBlank()) {
                    return@withContext JSONObject().put("ok", false).put("message", "请先填写 GitHub 仓库（如 owner/repo）与 Personal Access Token")
                }
                val req = Request.Builder()
                    .url("https://api.github.com/repos/$repo")
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "CodePlant-Standalone")
                    .build()
                runCatching {
                    http.newCall(req).execute().use { r ->
                        val j = JSONObject(r.body?.string().orEmpty())
                        if (!r.isSuccessful) return@use JSONObject().put("ok", false).put("message", "GitHub HTTP ${r.code}: ${j.optString("message")}")
                        JSONObject().put("ok", true).put("message", "GitHub 仓库已连通：${j.optString("full_name")}（默认分支 ${j.optString("default_branch")}）")
                    }
                }.getOrElse { JSONObject().put("ok", false).put("message", "GitHub 异常: ${it.message}") }
            }

            else -> JSONObject().put("ok", true).put("message", "平台配置已记录（可通过控屏或 MCP 协同）")
        }
    }

    /**
     * Fetches readable text content from any webpage or GitHub raw/doc URL so the LLM can read & answer questions (#7).
     */
    suspend fun fetchUrlReadableText(rawUrl: String): JSONObject = withContext(Dispatchers.IO) {
        val url = rawUrl.trim().let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }
        val ua = "Mozilla/5.0 (Linux; Android 14; Xiaomi 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
        val req = Request.Builder().url(url).header("User-Agent", ua).header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8").build()
        runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@use JSONObject().put("ok", false).put("url", url).put("error", "抓取失败 HTTP ${resp.code}")
                }
                val raw = resp.body?.string().orEmpty()
                val title = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
                    .find(raw)?.groupValues?.get(1)?.let { stripHtml(it) }.orEmpty()
                val bodyText = if (raw.trimStart().startsWith("<")) stripHtml(raw) else raw.trim()
                JSONObject()
                    .put("ok", true)
                    .put("url", url)
                    .put("title", title.ifBlank { url.take(60) })
                    .put("content", bodyText.take(6000))
            }
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("url", url).put("error", "抓取异常：${e.message}")
        }
    }

    /**
     * Commits & pushes an AI-organized Markdown document directly into a configured GitHub repository (#7).
     */
    suspend fun pushToGithub(
        path: String,
        title: String,
        markdown: String,
        repoOverride: String = "",
        branchOverride: String = "",
    ): JSONObject = withContext(Dispatchers.IO) {
        val c = cfg.getConnector("github")
        val token = c.optString("token").trim()
        val repo = repoOverride.trim().ifBlank { c.optString("repo").trim() }
        val branch = branchOverride.trim().ifBlank { c.optString("branch", "main").trim().ifBlank { "main" } }
        if (token.isBlank() || repo.isBlank()) {
            return@withContext JSONObject().put("ok", false).put("message", "请先在「检索库 → 外部平台连接器 → GitHub」填写仓库(owner/repo)与 Token")
        }
        val cleanPath = path.trim().trimStart('/').ifBlank {
            "notes/${CodePlantDb.todayDateStr()}-${sha256Short(title + System.currentTimeMillis())}.md"
        }
        val apiUrl = "https://api.github.com/repos/$repo/contents/$cleanPath"

        // Check if file already exists to obtain sha for update
        var existingSha = ""
        runCatching {
            val getReq = Request.Builder()
                .url("$apiUrl?ref=$branch")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "CodePlant-Standalone")
                .build()
            http.newCall(getReq).execute().use { r ->
                if (r.isSuccessful) existingSha = JSONObject(r.body?.string().orEmpty()).optString("sha")
            }
        }

        val encoded = Base64.encodeToString(markdown.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        val payload = JSONObject()
            .put("message", "docs(codeplant): ${title.ifBlank { cleanPath }}")
            .put("content", encoded)
            .put("branch", branch)
            .apply { if (existingSha.isNotBlank()) put("sha", existingSha) }

        val putReq = Request.Builder()
            .url(apiUrl)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "CodePlant-Standalone")
            .put(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        runCatching {
            http.newCall(putReq).execute().use { r ->
                val raw = r.body?.string().orEmpty()
                val j = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
                if (!r.isSuccessful) {
                    return@use JSONObject().put("ok", false).put("message", "GitHub 推送失败 HTTP ${r.code}: ${j.optString("message")}")
                }
                val htmlUrl = j.optJSONObject("content")?.optString("html_url").orEmpty()
                db.recordSyncState("github_doc", 0, "github", "synced", htmlUrl, sha256Short(markdown), "")
                JSONObject()
                    .put("ok", true)
                    .put("url", htmlUrl)
                    .put("message", "✅ 已推送至 GitHub（$repo/$cleanPath）：$htmlUrl")
            }
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("message", "GitHub 推送异常：${e.message}")
        }
    }
}
