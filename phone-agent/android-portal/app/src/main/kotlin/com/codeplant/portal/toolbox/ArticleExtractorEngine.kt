package com.codeplant.portal.toolbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * Pure-Kotlin article link extractor:
 * Fetches any webpage URL and structures the entire article into:
 * - title, author, sourceUrl
 * - heading outline (H1..H4)
 * - full clean Markdown text (preserving headings, lists, links, and image anchors)
 * - deduplicated images list (supports src, data-src, data-original, data-actualsrc resolved to absolute URLs)
 * - deduplicated external/internal links list
 */
object ArticleExtractorEngine {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    data class ArticleImage(
        val url: String,
        val alt: String,
    )

    data class ArticleLink(
        val url: String,
        val label: String,
    )

    data class ExtractedArticle(
        val url: String,
        val title: String,
        val author: String,
        val outline: List<String>,
        val markdownText: String,
        val plainText: String,
        val images: List<ArticleImage>,
        val links: List<ArticleLink>,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ok", true)
            put("url", url)
            put("title", title)
            put("author", author)
            put("outline", JSONArray(outline))
            put("markdownText", markdownText)
            put("plainText", plainText)
            put("images", JSONArray().apply {
                images.forEach { put(JSONObject().put("url", it.url).put("alt", it.alt)) }
            })
            put("links", JSONArray().apply {
                links.forEach { put(JSONObject().put("url", it.url).put("label", it.label)) }
            })
        }
    }

    suspend fun fetchAndExtract(rawUrl: String): JSONObject = withContext(Dispatchers.IO) {
        val cleanUrl = rawUrl.trim().let {
            if (it.startsWith("http://", true) || it.startsWith("https://", true)) it else "https://$it"
        }
        val req = Request.Builder()
            .url(cleanUrl)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Xiaomi 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36")
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .header("Upgrade-Insecure-Requests", "1")
            .header("Cache-Control", "no-cache")
            .build()

        runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errMsg = if (resp.code in setOf(401, 403, 429)) {
                        "网页请求失败 HTTP ${resp.code}（目标站点开启了访问限制；可点下方「🌐 浏览器打开提取」载入页面后一键提取，或直接将链接发给底部计划模式 AI 自动接管采集）"
                    } else {
                        "网页请求失败 HTTP ${resp.code}"
                    }
                    return@use JSONObject()
                        .put("ok", false)
                        .put("httpCode", resp.code)
                        .put("url", cleanUrl)
                        .put("error", errMsg)
                }
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                val contentType = resp.header("Content-Type").orEmpty()
                val charset = detectCharset(contentType, bytes)
                val html = String(bytes, charset)
                val finalUrl = resp.request.url.toString()
                parseHtmlToArticle(html, finalUrl).toJson()
            }
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("url", cleanUrl).put("error", "链接抓取失败：${e.message}")
        }
    }

    fun parseHtmlToArticleJson(html: String, baseUrl: String): JSONObject =
        parseHtmlToArticle(html, baseUrl).toJson()

    fun parseHtmlToArticle(html: String, baseUrl: String): ExtractedArticle {
        val ogTitle = findMetaContent(html, "og:title")
        val h1Title = Regex("<h1[^>]*>([\\s\\S]*?)</h1>", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.let { stripTags(it) }.orEmpty()
        val tagTitle = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.let { stripTags(it) }.orEmpty()
        val title = ogTitle.ifBlank { h1Title }.ifBlank { tagTitle }.ifBlank { baseUrl }.take(140)

        val author = findMetaContent(html, "author")
            .ifBlank { findMetaContent(html, "og:site_name") }
            .ifBlank { Regex("id=\"js_name\"[^>]*>([\\s\\S]*?)<", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.let { stripTags(it) }.orEmpty() }
            .take(80)

        // Isolate primary article container when identifiable (WeChat MP, Zhihu, semantic <article>/<main>)
        val container = extractMainContainer(html)
        val cleaned = container
            .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<noscript[\\s\\S]*?</noscript>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<!--([\\s\\S]*?)-->"), "")
            .replace(Regex("<(nav|footer|aside)[^>]*>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE), "")

        // Extract deduplicated images
        val images = mutableListOf<ArticleImage>()
        val seenImgs = HashSet<String>()
        val imgRegex = Regex("<img\\b([^>]+)>", RegexOption.IGNORE_CASE)
        for (m in imgRegex.findAll(cleaned)) {
            val attrs = m.groupValues[1]
            val srcRaw = attrVal(attrs, "data-src")
                .ifBlank { attrVal(attrs, "data-original") }
                .ifBlank { attrVal(attrs, "data-actualsrc") }
                .ifBlank { attrVal(attrs, "src") }
                .trim()
            if (srcRaw.isBlank() || srcRaw.startsWith("data:image/svg", true) || srcRaw.contains("1x1")) continue
            val abs = resolveUrl(baseUrl, srcRaw) ?: continue
            if (seenImgs.add(abs)) {
                val alt = attrVal(attrs, "alt").ifBlank { attrVal(attrs, "title") }.ifBlank { "图片 ${images.size + 1}" }
                images.add(ArticleImage(abs, alt.take(80)))
            }
            if (images.size >= 60) break
        }

        // Extract deduplicated links
        val links = mutableListOf<ArticleLink>()
        val seenLinks = HashSet<String>()
        val aRegex = Regex("<a\\b([^>]*)>([\\s\\S]*?)</a>", RegexOption.IGNORE_CASE)
        for (m in aRegex.findAll(cleaned)) {
            val hrefRaw = attrVal(m.groupValues[1], "href").trim()
            if (hrefRaw.isBlank() || hrefRaw.startsWith("#") || hrefRaw.startsWith("javascript:", true) || hrefRaw.startsWith("mailto:", true)) continue
            val abs = resolveUrl(baseUrl, hrefRaw) ?: continue
            val label = stripTags(m.groupValues[2]).replace(Regex("\\s+"), " ").trim()
            if (seenLinks.add(abs)) {
                links.add(ArticleLink(abs, label.ifBlank { abs }.take(80)))
            }
            if (links.size >= 80) break
        }

        // Extract heading outline + inline Markdown body
        val outline = mutableListOf<String>()
        var mdWork = cleaned
        for (lvl in 1..4) {
            val hRe = Regex("<h$lvl\\b[^>]*>([\\s\\S]*?)</h$lvl>", RegexOption.IGNORE_CASE)
            mdWork = hRe.replace(mdWork) { hm ->
                val txt = stripTags(hm.groupValues[1]).replace(Regex("\\s+"), " ").trim()
                if (txt.isNotBlank()) {
                    outline.add("${"  ".repeat(lvl - 1)}• $txt")
                    "\n\n${"#".repeat(lvl)} $txt\n\n"
                } else {
                    ""
                }
            }
        }

        // Replace <img> and <a> inline before stripping remaining tags
        mdWork = imgRegex.replace(mdWork) { im ->
            val attrs = im.groupValues[1]
            val srcRaw = attrVal(attrs, "data-src").ifBlank { attrVal(attrs, "data-original") }.ifBlank { attrVal(attrs, "src") }
            val abs = resolveUrl(baseUrl, srcRaw)
            if (abs != null && !abs.startsWith("data:image/svg", true)) {
                val alt = attrVal(attrs, "alt").ifBlank { "配图" }.replace("[", "(").replace("]", ")")
                "\n![${alt}]($abs)\n"
            } else {
                ""
            }
        }
        mdWork = aRegex.replace(mdWork) { am ->
            val hrefRaw = attrVal(am.groupValues[1], "href")
            val abs = resolveUrl(baseUrl, hrefRaw)
            val txt = stripTags(am.groupValues[2]).replace(Regex("\\s+"), " ").trim()
            if (abs != null && txt.isNotBlank()) "[$txt]($abs)" else txt
        }
        mdWork = mdWork
            .replace(Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE), "\n- ")
            .replace(Regex("<(br|hr)\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</(p|div|section|blockquote|tr|li)>", RegexOption.IGNORE_CASE), "\n\n")
            .replace(Regex("<(td|th)\\b[^>]*>", RegexOption.IGNORE_CASE), " | ")

        val mdClean = unescapeHtml(mdWork.replace(Regex("<[^>]+>"), ""))
            .split("\n")
            .map { it.trimEnd() }
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()

        val markdownFull = buildString {
            appendLine("# $title")
            if (author.isNotBlank()) appendLine("> 作者/来源：$author")
            appendLine("> 原文链接：$baseUrl")
            appendLine()
            if (outline.isNotEmpty()) {
                appendLine("## 文章结构大纲")
                outline.forEach { appendLine(it) }
                appendLine()
            }
            appendLine("## 正文梳理")
            appendLine(mdClean.take(40_000))
            if (images.isNotEmpty()) {
                appendLine()
                appendLine("## 文中图形清单（${images.size}）")
                images.forEachIndexed { idx, img ->
                    appendLine("${idx + 1}. ![${img.alt}](${img.url})")
                }
            }
            if (links.isNotEmpty()) {
                appendLine()
                appendLine("## 文中引用链接（${links.size}）")
                links.forEachIndexed { idx, lk ->
                    appendLine("${idx + 1}. [${lk.label}](${lk.url})")
                }
            }
        }.trim()

        val plainText = mdClean.replace(Regex("!\\[[^\\]]*\\]\\([^)]+\\)"), "").replace(Regex("\n{3,}"), "\n\n").trim()

        return ExtractedArticle(
            url = baseUrl,
            title = title,
            author = author,
            outline = outline.distinct().take(40),
            markdownText = markdownFull,
            plainText = plainText.take(32_000),
            images = images,
            links = links,
        )
    }

    private fun extractMainContainer(html: String): String {
        val zhihuKeys = listOf("RichContent-inner", "Post-RichTextContainer", "RichText")
        for (cls in zhihuKeys) {
            val hit = extractDivByClass(html, cls)
            if (!hit.isNullOrBlank() && hit.length > 140) return hit
        }
        val candidates = listOf(
            Regex("<div[^>]+id=[\"']js_content[\"'][^>]*>([\\s\\S]*?)</div>\\s*<script", RegexOption.IGNORE_CASE),
            Regex("<article\\b[^>]*>([\\s\\S]*?)</article>", RegexOption.IGNORE_CASE),
            Regex("<main\\b[^>]*>([\\s\\S]*?)</main>", RegexOption.IGNORE_CASE),
            Regex("<body\\b[^>]*>([\\s\\S]*?)</body>", RegexOption.IGNORE_CASE),
        )
        for (re in candidates) {
            val hit = re.find(html)?.groupValues?.get(1)
            if (!hit.isNullOrBlank() && hit.length > 180) return hit
        }
        return html
    }

    /** Balanced <div> extractor for Zhihu / SPA rendered containers that nest inner <div> blocks. */
    private fun extractDivByClass(html: String, classKeyword: String): String? {
        val startRe = Regex("<div\\b[^>]*class=[\"'][^\"']*${Regex.escape(classKeyword)}[^\"']*[\"'][^>]*>", RegexOption.IGNORE_CASE)
        val startMatch = startRe.find(html) ?: return null
        val contentStart = startMatch.range.last + 1
        val divTagRe = Regex("<(/?)div\\b[^>]*>", RegexOption.IGNORE_CASE)
        var depth = 1
        for (tag in divTagRe.findAll(html, contentStart)) {
            if (tag.groupValues[1].isEmpty()) depth++ else depth--
            if (depth == 0) {
                return html.substring(contentStart, tag.range.first)
            }
        }
        return null
    }

    private fun findMetaContent(html: String, key: String): String {
        val re1 = Regex("<meta[^>]+(?:name|property)=[\"']${Regex.escape(key)}[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
        val re2 = Regex("<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+(?:name|property)=[\"']${Regex.escape(key)}[\"']", RegexOption.IGNORE_CASE)
        val raw = re1.find(html)?.groupValues?.get(1) ?: re2.find(html)?.groupValues?.get(1) ?: ""
        return unescapeHtml(raw).trim()
    }

    private fun attrVal(attrs: String, name: String): String {
        val re = Regex("\\b${Regex.escape(name)}\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", RegexOption.IGNORE_CASE)
        val m = re.find(attrs) ?: return ""
        return unescapeHtml(m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }).trim()
    }

    private fun resolveUrl(baseUrl: String, ref: String): String? {
        val clean = ref.trim()
        if (clean.isBlank()) return null
        if (clean.startsWith("data:image/", true)) return clean
        return runCatching {
            val base = URI(baseUrl)
            val resolved = if (clean.startsWith("//")) URI("${base.scheme ?: "https"}:$clean") else base.resolve(clean)
            val s = resolved.toString()
            if (s.startsWith("http://", true) || s.startsWith("https://", true)) s else null
        }.getOrNull()
    }

    private fun stripTags(s: String): String = unescapeHtml(s.replace(Regex("<[^>]+>"), " ")).replace(Regex("[ \\t]+"), " ").trim()

    private fun unescapeHtml(s: String): String = s
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")

    private fun detectCharset(contentType: String, bytes: ByteArray): Charset {
        val ctMatch = Regex("charset=([a-zA-Z0-9_-]+)", RegexOption.IGNORE_CASE).find(contentType)
        val headSnippet = String(bytes.copyOf(minOf(bytes.size, 2048)), Charsets.ISO_8859_1)
        val metaMatch = Regex("charset=[\"']?([a-zA-Z0-9_-]+)", RegexOption.IGNORE_CASE).find(headSnippet)
        val csName = (ctMatch?.groupValues?.get(1) ?: metaMatch?.groupValues?.get(1) ?: "UTF-8").trim()
        return runCatching { Charset.forName(csName) }.getOrDefault(Charsets.UTF_8)
    }
}
