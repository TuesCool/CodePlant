package com.codeplant.portal.toolbox

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Base64
import com.codeplant.portal.engine.NativeLlmClient
import com.codeplant.portal.engine.SecureConfigStore
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Android Orchestrator for MISC -> toolbox (v1.7.0).
 * Integrates:
 * - Offline ML Kit Chinese+English OCR + Vision LLM OCR
 * - Dual-engine Translation (LLM + zero-key MyMemory fallback)
 * - Document Mutual Conversion (PDF <-> MD <-> DOCX <-> CSV, including scanned PDF OCR fallback)
 * - Multi-Image -> Animated GIF89a & Multi-Image -> PDF
 * - Full Article Link Parser (outline, text, images, links) + AI Deep Synthesis
 */
class ToolboxEngine(
    private val appContext: Context,
    private val llm: NativeLlmClient,
    private val cfg: SecureConfigStore,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var pdfBoxInitialized = false

    private val chineseOcrClient by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    val outputDir: File
        get() = File(appContext.filesDir, "toolbox_out").apply { mkdirs() }

    val pickCacheDir: File
        get() = File(appContext.cacheDir, "toolbox_pick").apply { mkdirs() }

    private fun ensurePdfBox() {
        if (!pdfBoxInitialized) {
            synchronized(this) {
                if (!pdfBoxInitialized) {
                    PDFBoxResourceLoader.init(appContext.applicationContext)
                    pdfBoxInitialized = true
                }
            }
        }
    }

    private fun safeBaseName(raw: String, fallback: String): String {
        val cleaned = raw.trim().replace(Regex("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]+"), "_").trim('_')
        return cleaned.ifBlank { fallback }.take(48)
    }

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    // ==================== 1. OCR (Offline ML Kit Chinese + Optional Vision LLM) ====================

    suspend fun ocrImageFile(file: File, engine: String = "offline"): JSONObject = withContext(Dispatchers.IO) {
        if (!file.exists()) {
            return@withContext JSONObject().put("ok", false).put("error", "未找到待识别图片文件")
        }
        val bmp = decodeDownscaledBitmap(file, 2048)
            ?: return@withContext JSONObject().put("ok", false).put("error", "无法解码图片文件：${file.name}")

        try {
            if (engine.equals("vision", ignoreCase = true)) {
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 88, baos)
                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                return@withContext llm.ocrImageWithVision(b64, "image/jpeg")
            }
            val text = runMlKitOcr(bmp)
            JSONObject()
                .put("ok", true)
                .put("engine", "mlkit-chinese-offline")
                .put("text", text.ifBlank { "(未在图片中检测到清晰文字，可尝试切换「大模型识图 OCR」)" })
                .put("charCount", text.length)
        } finally {
            bmp.recycle()
        }
    }

    suspend fun ocrImageUrl(imageUrl: String, engine: String = "offline"): JSONObject = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(imageUrl.trim())
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Xiaomi 14) AppleWebKit/537.36 Chrome/128.0 Mobile Safari/537.36")
            .build()
        val tmpFile = File(pickCacheDir, "url_img_${System.currentTimeMillis()}.jpg")
        runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext JSONObject().put("ok", false).put("error", "下载图片失败 HTTP ${resp.code}")
                }
                val bytes = resp.body?.bytes() ?: return@withContext JSONObject().put("ok", false).put("error", "图片内容为空")
                tmpFile.writeBytes(bytes)
            }
            ocrImageFile(tmpFile, engine)
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("error", "拉取图片识别失败：${e.message}")
        }.also {
            runCatching { tmpFile.delete() }
        }
    }

    private suspend fun runMlKitOcr(bitmap: Bitmap): String = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        chineseOcrClient.process(image)
            .addOnSuccessListener { result ->
                if (cont.isActive) cont.resume(result.text.orEmpty().trim())
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume("")
            }
    }

    // ==================== 2. Translation (LLM High-Precision + Free Online Fallback) ====================

    suspend fun translateText(
        text: String,
        targetLang: String,
        sourceLang: String = "auto",
        preferLlm: Boolean = true,
    ): JSONObject = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isBlank()) {
            return@withContext JSONObject().put("ok", false).put("error", "请输入需要翻译的文字内容")
        }
        val primary = cfg.getEndpoint("primary")
        val backup = cfg.getEndpoint("backup")
        val hasLlmKey = primary.apiKey.isNotBlank() || backup.apiKey.isNotBlank()

        if (preferLlm && hasLlmKey) {
            val langLabel = when (targetLang.lowercase()) {
                "zh", "zh-cn" -> "简体中文"
                "en" -> "英文 (English)"
                "ja" -> "日语 (日本語)"
                "ko" -> "韩语 (한국어)"
                "fr" -> "法语"
                "de" -> "德语"
                "ru" -> "俄语"
                else -> targetLang
            }
            val msgs = JSONArray()
                .put(
                    JSONObject().put("role", "system").put(
                        "content",
                        "你是专业多语种翻译引擎。请将用户输入精准翻译为${langLabel}，保留原段落、Markdown 格式与专业术语，仅输出译文不要多余解释。",
                    ),
                )
                .put(JSONObject().put("role", "user").put("content", clean.take(12_000)))
            val res = llm.chatWithFailover(msgs, null, 2400)
            if (res.ok && res.text.isNotBlank()) {
                return@withContext JSONObject()
                    .put("ok", true)
                    .put("engine", "llm:${res.usedEndpointName}")
                    .put("translatedText", res.text)
            }
        }

        // Zero-key MyMemory free REST translation fallback
        val srcCode = mapLangForMyMemory(sourceLang, clean)
        val dstCode = mapLangForMyMemory(targetLang, "")
        if (srcCode == dstCode) {
            return@withContext JSONObject()
                .put("ok", true)
                .put("engine", "passthrough")
                .put("translatedText", clean)
        }
        val chunks = chunkText(clean, 440)
        val sb = StringBuilder()
        for (chunk in chunks) {
            val q = URLEncoder.encode(chunk, "UTF-8")
            val url = "https://api.mymemory.translated.net/get?q=$q&langpair=$srcCode|$dstCode"
            val req = Request.Builder().url(url).get().build()
            val part = runCatching {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val j = JSONObject(resp.body?.string().orEmpty())
                    j.optJSONObject("responseData")?.optString("translatedText")
                }
            }.getOrNull()
            if (part.isNullOrBlank()) {
                return@withContext JSONObject().put("ok", false)
                    .put("error", "免费翻译服务暂不可达；请在设置配置任意大模型 API Key 以获得离线/高精度翻译。")
            }
            if (sb.isNotEmpty()) sb.append("\n")
            sb.append(part)
        }
        JSONObject()
            .put("ok", true)
            .put("engine", "mymemory-free")
            .put("translatedText", sb.toString().trim())
    }

    private fun mapLangForMyMemory(code: String, sample: String): String {
        return when (code.lowercase().trim()) {
            "zh", "zh-cn" -> "zh-CN"
            "en" -> "en"
            "ja" -> "ja"
            "ko" -> "ko"
            "fr" -> "fr"
            "de" -> "de"
            "ru" -> "ru"
            else -> {
                val cjkCount = sample.count { it in '\u4e00'..'\u9fff' }
                if (cjkCount > sample.length / 8) "zh-CN" else "en"
            }
        }
    }

    private fun chunkText(text: String, maxLen: Int): List<String> {
        if (text.length <= maxLen) return listOf(text)
        val out = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            val end = minOf(text.length, start + maxLen)
            out.add(text.substring(start, end))
            start = end
        }
        return out
    }

    // ==================== 3. Document Mutual Conversion (PDF <-> MD <-> DOCX <-> CSV) ====================

    suspend fun convertDocument(
        inputFile: File?,
        rawText: String,
        sourceFormat: String,
        targetFormat: String,
        baseName: String = "",
    ): JSONObject = withContext(Dispatchers.IO) {
        val srcFmt = sourceFormat.lowercase().trim()
        val dstFmt = targetFormat.lowercase().trim()
        val title = safeBaseName(baseName.ifBlank { inputFile?.nameWithoutExtension.orEmpty() }, "toolbox_doc")

        val doc: StructuredDoc = when (srcFmt) {
            "pdf" -> {
                val pdfFile = inputFile ?: return@withContext JSONObject().put("ok", false).put("error", "请先选择本地 PDF 文件")
                val extracted = extractPdfText(pdfFile)
                DocumentConverterEngine.parsePlainText(extracted, title)
            }
            "docx", "word" -> {
                val docxFile = inputFile ?: return@withContext JSONObject().put("ok", false).put("error", "请先选择本地 Word(.docx) 文件")
                DocxCodec.readDocx(docxFile.readBytes(), title)
            }
            "csv" -> {
                val csvStr = if (rawText.isNotBlank()) rawText else inputFile?.readText(StandardCharsets.UTF_8).orEmpty()
                if (csvStr.isBlank()) return@withContext JSONObject().put("ok", false).put("error", "CSV 内容为空")
                DocumentConverterEngine.parseCsv(csvStr, title)
            }
            else -> {
                val mdStr = if (rawText.isNotBlank()) rawText else inputFile?.readText(StandardCharsets.UTF_8).orEmpty()
                if (mdStr.isBlank()) return@withContext JSONObject().put("ok", false).put("error", "请输入文本内容或先导入文件")
                DocumentConverterEngine.parseMarkdown(mdStr, title)
            }
        }

        val outExt = when (dstFmt) {
            "pdf" -> "pdf"
            "docx", "word" -> "docx"
            "csv" -> "csv"
            else -> "md"
        }
        val outFile = File(outputDir, "${title}_${stamp()}.$outExt")
        var previewText = ""

        when (outExt) {
            "pdf" -> {
                renderStructuredDocToPdf(doc, outFile)
                previewText = DocumentConverterEngine.toMarkdown(doc)
            }
            "docx" -> {
                outFile.writeBytes(DocxCodec.writeDocx(doc))
                previewText = DocumentConverterEngine.toMarkdown(doc)
            }
            "csv" -> {
                val csvOut = DocumentConverterEngine.toCsv(doc)
                outFile.writeBytes(csvOut.toByteArray(StandardCharsets.UTF_8))
                previewText = csvOut.removePrefix("\uFEFF")
            }
            else -> {
                val mdOut = DocumentConverterEngine.toMarkdown(doc)
                outFile.writeText(mdOut, StandardCharsets.UTF_8)
                previewText = mdOut
            }
        }

        JSONObject()
            .put("ok", true)
            .put("fileName", outFile.name)
            .put("path", outFile.absolutePath)
            .put("sizeBytes", outFile.length())
            .put("targetFormat", outExt)
            .put("previewText", previewText.take(8000))
    }

    private suspend fun extractPdfText(pdfFile: File): String {
        ensurePdfBox()
        val text = runCatching {
            PDDocument.load(pdfFile).use { doc ->
                PDFTextStripper().getText(doc).orEmpty().trim()
            }
        }.getOrDefault("")
        if (text.count { !it.isWhitespace() } >= 20) return text

        // Scanned / image-based PDF fallback: render up to 10 pages & run offline ML Kit Chinese OCR
        val sb = StringBuilder()
        runCatching {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val maxPages = minOf(renderer.pageCount, 10)
                    for (pIdx in 0 until maxPages) {
                        renderer.openPage(pIdx).use { page ->
                            val scale = minOf(2.0f, 1600f / maxOf(page.width, page.height).coerceAtLeast(1))
                            val w = (page.width * scale).toInt().coerceAtLeast(1)
                            val h = (page.height * scale).toInt().coerceAtLeast(1)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            try {
                                bmp.eraseColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                val pageTxt = runMlKitOcr(bmp)
                                if (pageTxt.isNotBlank()) {
                                    if (sb.isNotEmpty()) sb.append("\n\n")
                                    sb.append("--- Page ${pIdx + 1} ---\n").append(pageTxt)
                                }
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }
                }
            }
        }
        return sb.toString().ifBlank { text.ifBlank { "(未能从 PDF 提取文字，可能是加密文件)" } }
    }

    private fun renderStructuredDocToPdf(doc: StructuredDoc, outFile: File) {
        val pageWidth = 595
        val pageHeight = 842
        val margin = 44f
        val contentWidth = (pageWidth - margin * 2).toInt()
        val pdf = PdfDocument()
        var pageNum = 1
        var page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create())
        var canvas = page.canvas
        var y = margin

        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1B1F23")
            textSize = 11.5f
        }
        val h1Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0D1117")
            textSize = 17f
            isFakeBoldText = true
        }
        val h2Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#16324F")
            textSize = 14f
            isFakeBoldText = true
        }
        val tableBorderPaint = Paint().apply {
            color = Color.parseColor("#CBD5E1")
            style = Paint.Style.STROKE
            strokeWidth = 0.8f
        }
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#6B7280")
            textSize = 9f
        }

        fun newPage() {
            canvas.drawText("CodePlant Toolbox · Page $pageNum", margin, pageHeight - 20f, footerPaint)
            pdf.finishPage(page)
            pageNum++
            page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create())
            canvas = page.canvas
            y = margin
        }

        fun drawWrapped(text: String, paint: TextPaint, extraAfter: Float) {
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, contentWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(2f, 1.15f)
                .build()
            if (y + layout.height > pageHeight - margin - 24f) {
                newPage()
            }
            canvas.save()
            canvas.translate(margin, y)
            layout.draw(canvas)
            canvas.restore()
            y += layout.height + extraAfter
        }

        for (b in doc.blocks) {
            when (b) {
                is DocBlock.Heading -> {
                    val p = if (b.level <= 1) h1Paint else h2Paint
                    drawWrapped(b.text, p, if (b.level <= 1) 10f else 7f)
                }
                is DocBlock.ListItem -> drawWrapped("• ${b.text}", bodyPaint, 5f)
                is DocBlock.Paragraph -> drawWrapped(b.text, bodyPaint, 8f)
                is DocBlock.Table -> {
                    for (row in b.rows) {
                        val rowText = row.joinToString("  |  ")
                        val layout = StaticLayout.Builder.obtain(rowText, 0, rowText.length, bodyPaint, contentWidth - 10)
                            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                            .build()
                        val boxH = layout.height + 10f
                        if (y + boxH > pageHeight - margin - 24f) newPage()
                        canvas.drawRect(margin, y, margin + contentWidth, y + boxH, tableBorderPaint)
                        canvas.save()
                        canvas.translate(margin + 5f, y + 5f)
                        layout.draw(canvas)
                        canvas.restore()
                        y += boxH
                    }
                    y += 8f
                }
            }
        }
        canvas.drawText("CodePlant Toolbox · Page $pageNum", margin, pageHeight - 20f, footerPaint)
        pdf.finishPage(page)
        FileOutputStream(outFile).use { fos -> pdf.writeTo(fos) }
        pdf.close()
    }

    // ==================== 4. Images -> GIF & Images -> PDF ====================

    suspend fun imagesToGif(
        imageFiles: List<File>,
        delayMs: Int = 550,
        maxEdge: Int = 640,
        baseName: String = "anim",
    ): JSONObject = withContext(Dispatchers.IO) {
        if (imageFiles.isEmpty()) {
            return@withContext JSONObject().put("ok", false).put("error", "请先选择至少 1 张图片")
        }
        val targetMax = maxEdge.coerceIn(240, 960)
        val firstBmp = decodeDownscaledBitmap(imageFiles[0], targetMax)
            ?: return@withContext JSONObject().put("ok", false).put("error", "无法读取第一张图片")
        val canvasW = firstBmp.width.coerceAtLeast(1)
        val canvasH = firstBmp.height.coerceAtLeast(1)
        firstBmp.recycle()

        val frames = mutableListOf<AnimatedGifEncoder.GifFrame>()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        for (f in imageFiles.take(30)) {
            val raw = decodeDownscaledBitmap(f, targetMax) ?: continue
            val frameBmp = Bitmap.createBitmap(canvasW, canvasH, Bitmap.Config.ARGB_8888)
            try {
                val c = Canvas(frameBmp)
                c.drawColor(Color.parseColor("#0B0C0F"))
                val scale = minOf(canvasW.toFloat() / raw.width, canvasH.toFloat() / raw.height)
                val dw = raw.width * scale
                val dh = raw.height * scale
                val left = (canvasW - dw) / 2f
                val top = (canvasH - dh) / 2f
                c.drawBitmap(raw, null, RectF(left, top, left + dw, top + dh), paint)
                val pixels = IntArray(canvasW * canvasH)
                frameBmp.getPixels(pixels, 0, canvasW, 0, 0, canvasW, canvasH)
                frames.add(AnimatedGifEncoder.GifFrame(canvasW, canvasH, pixels, delayMs.coerceIn(80, 5000)))
            } finally {
                raw.recycle()
                frameBmp.recycle()
            }
        }
        if (frames.isEmpty()) {
            return@withContext JSONObject().put("ok", false).put("error", "未解码出任何有效图片帧")
        }

        val gifBytes = AnimatedGifEncoder.encode(frames, loopCount = 0)
        val outFile = File(outputDir, "${safeBaseName(baseName, "gif")}_${stamp()}.gif")
        outFile.writeBytes(gifBytes)
        val previewDataUrl = if (gifBytes.size <= 1_500_000) {
            "data:image/gif;base64," + Base64.encodeToString(gifBytes, Base64.NO_WRAP)
        } else {
            ""
        }
        JSONObject()
            .put("ok", true)
            .put("fileName", outFile.name)
            .put("path", outFile.absolutePath)
            .put("sizeBytes", outFile.length())
            .put("frameCount", frames.size)
            .put("width", canvasW)
            .put("height", canvasH)
            .put("previewDataUrl", previewDataUrl)
    }

    suspend fun imagesToPdf(
        imageFiles: List<File>,
        pageMode: String = "a4",
        baseName: String = "images",
    ): JSONObject = withContext(Dispatchers.IO) {
        if (imageFiles.isEmpty()) {
            return@withContext JSONObject().put("ok", false).put("error", "请先选择至少 1 张图片")
        }
        val pdf = PdfDocument()
        var addedPages = 0
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        for ((idx, f) in imageFiles.take(50).withIndex()) {
            val bmp = decodeDownscaledBitmap(f, 1600) ?: continue
            try {
                val (pw, ph) = if (pageMode.equals("original", ignoreCase = true)) {
                    bmp.width.coerceAtLeast(1) to bmp.height.coerceAtLeast(1)
                } else {
                    if (bmp.width > bmp.height) 842 to 595 else 595 to 842
                }
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(pw, ph, idx + 1).create())
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                val pad = if (pageMode.equals("original", ignoreCase = true)) 0f else 24f
                val availW = pw - pad * 2
                val availH = ph - pad * 2
                val scale = minOf(availW / bmp.width, availH / bmp.height)
                val dw = bmp.width * scale
                val dh = bmp.height * scale
                val left = (pw - dw) / 2f
                val top = (ph - dh) / 2f
                canvas.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), paint)
                pdf.finishPage(page)
                addedPages++
            } finally {
                bmp.recycle()
            }
        }
        if (addedPages == 0) {
            pdf.close()
            return@withContext JSONObject().put("ok", false).put("error", "未能解析任何选中的图片")
        }
        val outFile = File(outputDir, "${safeBaseName(baseName, "img_pack")}_${stamp()}.pdf")
        FileOutputStream(outFile).use { fos -> pdf.writeTo(fos) }
        pdf.close()

        JSONObject()
            .put("ok", true)
            .put("fileName", outFile.name)
            .put("path", outFile.absolutePath)
            .put("sizeBytes", outFile.length())
            .put("pageCount", addedPages)
    }

    private fun decodeDownscaledBitmap(file: File, maxEdge: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while ((opts.outWidth / sample) > maxEdge * 2 || (opts.outHeight / sample) > maxEdge * 2) {
            sample *= 2
        }
        val decOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeFile(file.absolutePath, decOpts) ?: return null
        val curMax = maxOf(raw.width, raw.height)
        if (curMax <= maxEdge) return raw
        val ratio = maxEdge.toFloat() / curMax.toFloat()
        val sw = (raw.width * ratio).toInt().coerceAtLeast(1)
        val sh = (raw.height * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(raw, sw, sh, true)
        if (scaled !== raw) raw.recycle()
        return scaled
    }

    // ==================== 5. Full Article Link Parser + LLM Synthesis ====================

    suspend fun parseArticleUrl(url: String, withAiSummary: Boolean = false): JSONObject {
        val extracted = ArticleExtractorEngine.fetchAndExtract(url)
        return enrichArticleWithAiSummary(extracted, withAiSummary)
    }

    suspend fun parseArticleHtml(html: String, url: String, withAiSummary: Boolean = false): JSONObject =
        withContext(Dispatchers.IO) {
            if (html.isBlank()) {
                return@withContext JSONObject().put("ok", false).put("error", "页面 HTML 内容为空")
            }
            val extracted = ArticleExtractorEngine.parseHtmlToArticleJson(html, url)
            enrichArticleWithAiSummary(extracted, withAiSummary)
        }

    private suspend fun enrichArticleWithAiSummary(extracted: JSONObject, withAiSummary: Boolean): JSONObject {
        if (!extracted.optBoolean("ok") || !withAiSummary) return extracted
        val title = extracted.optString("title")
        val outline = extracted.optJSONArray("outline")?.let { arr ->
            (0 until arr.length()).joinToString("\n") { arr.optString(it) }
        }.orEmpty()
        val body = extracted.optString("plainText").take(7500)
        val imgCount = extracted.optJSONArray("images")?.length() ?: 0
        val linkCount = extracted.optJSONArray("links")?.length() ?: 0
        val msgs = JSONArray()
            .put(
                JSONObject().put("role", "system").put(
                    "content",
                    "你是深度信息结构化专家。请把抓取到的网页全文梳理成结构清晰、无遗漏的中文摘要（含：1.核心主旨；2.脉络结构拆解；3.关键论据与数据；4.文中配图(${imgCount}张)与参考链接(${linkCount}个)价值要点；5.可执行行动项）。",
                ),
            )
            .put(
                JSONObject().put("role", "user").put(
                    "content",
                    "标题：$title\n大纲：\n$outline\n\n正文：\n$body",
                ),
            )
        val llmRes = llm.chatWithFailover(msgs, null, 1800)
        if (llmRes.ok) {
            extracted.put("aiSummary", llmRes.text)
            extracted.put("aiModel", llmRes.usedEndpointName)
        } else {
            extracted.put("aiSummaryError", llmRes.error)
        }
        return extracted
    }

    fun saveRawMarkdownFile(markdown: String, baseName: String = "article", exportToDownloads: Boolean = false): JSONObject {
        val clean = markdown.trim()
        if (clean.isBlank()) {
            return JSONObject().put("ok", false).put("error", "Markdown 内容为空，无法保存")
        }
        val title = safeBaseName(baseName, "article")
        val outFile = File(outputDir, "${title}_${stamp()}.md")
        outFile.writeText(clean + "\n", StandardCharsets.UTF_8)
        val dlRes = if (exportToDownloads) exportToDownloads(outFile.name) else null
        return JSONObject().apply {
            put("ok", true)
            put("fileName", outFile.name)
            put("path", outFile.absolutePath)
            put("sizeBytes", outFile.length())
            put("charCount", clean.length)
            put("exportedToDownloads", dlRes?.optBoolean("ok") == true)
            if (dlRes != null) {
                put("downloadMessage", dlRes.optString("message").ifBlank { dlRes.optString("error") })
            }
        }
    }

    // ==================== 6. AI Direct Operation on Toolbox Text ====================

    suspend fun aiProcessText(text: String, mode: String, customPrompt: String = ""): JSONObject {
        val clean = text.trim()
        if (clean.isBlank()) return JSONObject().put("ok", false).put("error", "暂无可处理的文本内容")
        val sys = when (mode) {
            "polish" -> "请润色并纠错以下语音/OCR文本，去除口水词与断行碎片，整理为通顺自然的书面中文。"
            "summary" -> "请用结构化要点提炼以下内容的核心结论、关键数据与行动建议。"
            "markdown" -> "请将以下内容重新排版为层次清晰的 Markdown 文档（含标题、要点列表、表格）。"
            "custom" -> customPrompt.ifBlank { "请根据以下内容整理出清晰实用的结果：" }
            else -> "请梳理并结构化整理以下内容："
        }
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", sys))
            .put(JSONObject().put("role", "user").put("content", clean.take(12_000)))
        val res = llm.chatWithFailover(msgs, null, 2048)
        return JSONObject()
            .put("ok", res.ok)
            .put("text", res.text)
            .put("model", res.usedEndpointName)
            .put("error", res.error)
    }

    // ==================== 7. Output Vault & Public Download Export ====================

    fun listOutputFiles(): JSONArray {
        val arr = JSONArray()
        val files = outputDir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        for (f in files.take(50)) {
            arr.put(
                JSONObject()
                    .put("fileName", f.name)
                    .put("sizeBytes", f.length())
                    .put("ext", f.extension.lowercase())
                    .put("updatedAt", SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(f.lastModified()))),
            )
        }
        return arr
    }

    fun resolveOutputFile(fileName: String): File? {
        val safeName = File(fileName).name
        val f = File(outputDir, safeName)
        return if (f.exists() && f.parentFile?.canonicalPath == outputDir.canonicalPath) f else null
    }

    fun deleteOutputFile(fileName: String): Boolean = resolveOutputFile(fileName)?.delete() ?: false

    fun exportToDownloads(fileName: String): JSONObject {
        val src = resolveOutputFile(fileName)
            ?: return JSONObject().put("ok", false).put("error", "未找到输出文件：$fileName")
        val mime = when (src.extension.lowercase()) {
            "pdf" -> "application/pdf"
            "gif" -> "image/gif"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "csv" -> "text/csv"
            else -> "text/markdown"
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, src.name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/CodePlant")
                }
                val uri = appContext.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: return@runCatching JSONObject().put("ok", false).put("error", "无法创建 Download 目标文件")
                appContext.contentResolver.openOutputStream(uri)?.use { os ->
                    src.inputStream().use { ins -> ins.copyTo(os) }
                }
                JSONObject().put("ok", true).put("message", "✅ 已导出至系统 Download/CodePlant/${src.name}")
            } else {
                val dl = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CodePlant")
                dl.mkdirs()
                val dst = File(dl, src.name)
                src.copyTo(dst, overwrite = true)
                JSONObject().put("ok", true).put("message", "✅ 已导出至 ${dst.absolutePath}")
            }
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("error", "导出失败：${e.message}")
        }
    }
}
