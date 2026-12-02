package com.codeplant.portal.qq

import java.util.Locale

data class QqFileMention(
    val fileName: String,
    val fileExt: String,
    val fileCategory: String,
    val mimeType: String,
    val rawHint: String,
)

data class QqParsedNotification(
    val packageName: String,
    val chatName: String,
    val sender: String,
    val body: String,
    val isGroup: Boolean,
    val isSelfEcho: Boolean,
    val mentionsMe: Boolean,
    val detectedFile: QqFileMention?,
)

data class QqReplyRule(
    val id: Long,
    val keyword: String,
    val replyText: String,
    val scope: String = "all", // all | private | group
    val enabled: Boolean = true,
)

sealed class QqAutoReplyDecision {
    data class Allow(val matchedRule: QqReplyRule?, val reason: String) : QqAutoReplyDecision()
    data class Skip(val reason: String) : QqAutoReplyDecision()
}

/**
 * Pure Kotlin QQ / TIM notification parser, file format classifier, deep-link builder,
 * and anti-loop auto-reply policy evaluator (100% JVM unit-testable).
 */
object QqParser {
    const val QQ_PKG = "com.tencent.mobileqq"
    const val TIM_PKG = "com.tencent.tim"
    val QQ_PACKAGES = setOf(QQ_PKG, TIM_PKG)

    private val UNREAD_PREFIX = Regex("^\\[\\d+条(?:新消息)?]\\s*|^[（(]\\d+条(?:新消息)?[）)]\\s*")
    private val GROUP_COUNT_SUFFIX = Regex("\\s*[（(]\\d+条(?:新消息)?[）)]\\s*$")
    private val MENTION_RE = Regex("\\[有人@我]|@全体成员|@我\\b")
    private val SYSTEM_TITLE_RE = Regex("^(QQ|TIM|QQ安全中心|腾讯新闻|系统通知|QQ正在后台运行|文件传输进度)$", RegexOption.IGNORE_CASE)
    private val SELF_ECHO_RE = Regex("^(你撤回了一条消息|你拍了拍|正在下载|下载完成|已发送文件|我[:：])")

    private val KNOWN_EXTS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "csv", "ppt", "pptx", "wps", "et", "dps",
        "txt", "md", "json", "xml", "yaml", "yml", "log", "ini", "conf",
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2",
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "heic",
        "mp4", "mov", "mkv", "avi", "flv", "mp3", "wav", "m4a", "flac", "aac", "amr",
        "apk", "exe", "msi", "dmg", "deb", "iso",
        "py", "kt", "java", "js", "ts", "c", "cpp", "h", "hpp", "go", "rs", "sh", "ps1", "html", "css", "sql",
        "dwg", "dxf", "step", "stp", "iges", "igs", "stl", "pcbdoc", "schdoc", "epro", "kicad_pcb", "kicad_sch",
    )

    private val FILE_TOKEN_RE = Regex(
        """(?:^|[\s\[【(（:：'"「《])([^\s/\\:*?"<>|\[\]【】()（）'"「」《》]{1,96}\.([A-Za-z0-9_]{1,10}))(?=$|[\s\]】)）'"」》,，。!！?？])"""
    )

    private val FILE_TAG_RE = Regex(
        """(?:\[文件]|\[群文件]|发来(?:了)?(?:一个)?文件[:：\s]*|分享(?:了)?文件[:：\s]*)\s*(.*)"""
    )

    fun isQqPackage(pkg: String?): Boolean = !pkg.isNullOrBlank() && pkg.trim() in QQ_PACKAGES

    fun parseNotification(
        packageName: String,
        rawTitle: String,
        rawText: String,
        selfAliases: Set<String> = emptySet(),
    ): QqParsedNotification? {
        if (!isQqPackage(packageName)) return null
        val t0 = rawTitle.trim()
        val x0 = rawText.trim()
        if (t0.isEmpty() && x0.isEmpty()) return null
        if (SYSTEM_TITLE_RE.matches(t0)) return null

        val cleanChat = t0
            .replace(UNREAD_PREFIX, "")
            .replace(GROUP_COUNT_SUFFIX, "")
            .trim()
            .ifBlank { t0 }

        var strippedText = x0.replace(UNREAD_PREFIX, "").trim()
        val mentionsMe = MENTION_RE.containsMatchIn(strippedText) ||
            selfAliases.any { alias -> alias.isNotBlank() && strippedText.contains("@$alias", ignoreCase = true) }

        strippedText = strippedText.replace(Regex("^\\[有人@我]\\s*"), "").trim()

        // Detect group message format "群成员: 正文" where sender != chatName
        val colonIdx = strippedText.indexOfFirst { it == ':' || it == '：' }
        val maybeSender = if (colonIdx in 1..28) strippedText.substring(0, colonIdx).trim() else ""
        val looksLikeFileTagPrefix = maybeSender.startsWith("[文件]") || maybeSender.startsWith("发来")
        val isGroup = colonIdx in 1..28 &&
            !looksLikeFileTagPrefix &&
            !maybeSender.contains("http", ignoreCase = true) &&
            !cleanChat.equals(maybeSender, ignoreCase = true)

        val sender = if (isGroup) maybeSender else cleanChat
        val body = if (isGroup) strippedText.substring(colonIdx + 1).trim() else strippedText

        val isSelfEcho = SELF_ECHO_RE.containsMatchIn(body) ||
            SELF_ECHO_RE.containsMatchIn(strippedText) ||
            selfAliases.any { alias -> alias.isNotBlank() && sender.equals(alias, ignoreCase = true) }

        val fileMention = detectFileInText(body) ?: detectFileInText(strippedText)

        return QqParsedNotification(
            packageName = packageName,
            chatName = cleanChat,
            sender = sender,
            body = body,
            isGroup = isGroup,
            isSelfEcho = isSelfEcho,
            mentionsMe = mentionsMe,
            detectedFile = fileMention,
        )
    }

    fun detectFileInText(text: String): QqFileMention? {
        val clean = text.trim()
        if (clean.isEmpty()) return null

        // 1. Explicit [文件] / [群文件] / 发来文件 prefix
        val tagMatch = FILE_TAG_RE.find(clean)
        if (tagMatch != null) {
            val rest = tagMatch.groupValues[1].trim()
            val token = extractKnownFileToken(rest)
            if (token != null) {
                return parseFileMetadata(token, rawHint = clean)
            }
            // QQ sometimes emits "[文件] 未命名报告" without extension or just "[文件]"
            val fallbackName = rest.take(80).ifBlank { "未命名QQ文件" }
            return parseFileMetadata(fallbackName, rawHint = clean)
        }

        // 2. Direct filename with known extension anywhere in message (exclude URLs)
        if (!clean.contains("http://", ignoreCase = true) && !clean.contains("https://", ignoreCase = true)) {
            val token = extractKnownFileToken(clean)
            if (token != null) {
                return parseFileMetadata(token, rawHint = clean)
            }
        }
        return null
    }

    private fun extractKnownFileToken(text: String): String? {
        for (m in FILE_TOKEN_RE.findAll(text)) {
            val candidate = m.groupValues[1].trim()
            val ext = m.groupValues[2].lowercase(Locale.US)
            if (ext in KNOWN_EXTS) return candidate
        }
        return null
    }

    fun parseFileMetadata(fileName: String, rawHint: String = ""): QqFileMention {
        val cleanName = fileName.trim().ifBlank { "未命名QQ文件" }
        val dot = cleanName.lastIndexOf('.')
        val rawExt = if (dot in 1 until cleanName.length - 1) {
            cleanName.substring(dot + 1).lowercase(Locale.US)
        } else {
            ""
        }
        val extUpper = if (rawExt.isNotBlank() && rawExt.length <= 10) rawExt.uppercase(Locale.US) else "未知格式"
        val (category, mime) = classifyExtension(rawExt)
        return QqFileMention(
            fileName = cleanName,
            fileExt = extUpper,
            fileCategory = category,
            mimeType = mime,
            rawHint = rawHint.take(200),
        )
    }

    fun classifyExtension(extLower: String): Pair<String, String> = when (extLower.lowercase(Locale.US)) {
        "pdf" -> "PDF文档" to "application/pdf"
        "doc", "docx", "wps" -> "Word文档" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xls", "xlsx", "csv", "et" -> "表格文档" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "ppt", "pptx", "dps" -> "演示文稿" to "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "txt", "md", "log" -> "文本文档" to "text/plain"
        "json", "xml", "yaml", "yml", "py", "kt", "java", "js", "ts", "c", "cpp", "h", "go", "rs", "sh", "ps1", "html", "css", "sql" ->
            "代码/配置" to "text/plain"
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2" -> "压缩包" to "application/zip"
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "heic" -> "图片" to "image/*"
        "mp4", "mov", "mkv", "avi", "flv" -> "视频" to "video/*"
        "mp3", "wav", "m4a", "flac", "aac", "amr" -> "音频" to "audio/*"
        "apk" -> "安卓安装包" to "application/vnd.android.package-archive"
        "exe", "msi", "dmg", "deb", "iso" -> "软件/镜像" to "application/octet-stream"
        "dwg", "dxf", "step", "stp", "iges", "igs", "stl", "pcbdoc", "schdoc", "epro", "kicad_pcb", "kicad_sch" ->
            "工程/硬件图纸" to "application/octet-stream"
        else -> "其他文件" to "*/*"
    }

    fun evaluateAutoReply(
        parsed: QqParsedNotification,
        botEnabled: Boolean,
        whitelistCsv: String,
        onlyMentionInGroup: Boolean,
        cooldownSec: Int,
        lastRepliedAtMs: Long,
        nowMs: Long,
        rules: List<QqReplyRule>,
    ): QqAutoReplyDecision {
        if (!botEnabled) return QqAutoReplyDecision.Skip("QQ 自动回复机器人未开启")
        if (parsed.isSelfEcho) return QqAutoReplyDecision.Skip("忽略自身回显或系统提示")
        if (parsed.body.isBlank()) return QqAutoReplyDecision.Skip("消息正文为空")

        val whitelist = parseListCsv(whitelistCsv)
        val inWhitelist = whitelist.any { w ->
            parsed.chatName.equals(w, ignoreCase = true) ||
                parsed.chatName.contains(w, ignoreCase = true) ||
                parsed.sender.equals(w, ignoreCase = true)
        }

        if (parsed.isGroup) {
            if (!inWhitelist && !(onlyMentionInGroup && parsed.mentionsMe)) {
                return QqAutoReplyDecision.Skip("群聊「${parsed.chatName}」不在白名单且未 @我")
            }
            if (onlyMentionInGroup && !parsed.mentionsMe && !inWhitelist) {
                return QqAutoReplyDecision.Skip("群聊仅在被 @我 时触发")
            }
        } else {
            if (whitelist.isNotEmpty() && !inWhitelist) {
                return QqAutoReplyDecision.Skip("联系人「${parsed.chatName}」不在回复白名单")
            }
        }

        val cooldownMs = cooldownSec.coerceAtLeast(5) * 1000L
        if (lastRepliedAtMs > 0L && (nowMs - lastRepliedAtMs) < cooldownMs) {
            val left = ((cooldownMs - (nowMs - lastRepliedAtMs)) / 1000L).coerceAtLeast(1L)
            return QqAutoReplyDecision.Skip("防死循环冷却中（剩余 ${left}s）")
        }

        val matchedRule = matchKeywordRule(parsed.body, parsed.isGroup, rules)
        return QqAutoReplyDecision.Allow(
            matchedRule = matchedRule,
            reason = if (matchedRule != null) "命中关键词规则「${matchedRule.keyword}」" else "白名单/@我 条件通过",
        )
    }

    fun matchKeywordRule(body: String, isGroup: Boolean, rules: List<QqReplyRule>): QqReplyRule? {
        val clean = body.trim()
        if (clean.isEmpty()) return null
        return rules.firstOrNull { r ->
            r.enabled &&
                r.keyword.isNotBlank() &&
                (r.scope == "all" || (r.scope == "group" && isGroup) || (r.scope == "private" && !isGroup)) &&
                clean.contains(r.keyword.trim(), ignoreCase = true)
        }
    }

    fun parseListCsv(csv: String): List<String> =
        csv.split(",", "，", "\n", ";", "；")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    fun matchLocalFileToNotification(localFileName: String, notifFileName: String): Boolean {
        val a = localFileName.trim().lowercase(Locale.US)
        val b = notifFileName.trim().lowercase(Locale.US)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        // Handle QQ duplicate suffix like "report(1).pdf" vs "report.pdf"
        val stripDup = { s: String -> s.replace(Regex("\\s*[（(]\\d+[）)](?=\\.[^.]+$)"), "") }
        if (stripDup(a) == stripDup(b)) return true
        val stemA = a.substringBeforeLast('.')
        val stemB = b.substringBeforeLast('.')
        return stemA.length >= 4 && stemB.length >= 4 && (stemA.contains(stemB) || stemB.contains(stemA))
    }

    fun buildQqDeepLink(uin: String, isGroup: Boolean): String? {
        val digits = uin.trim().filter { it.isDigit() }
        if (digits.length < 5) return null
        return if (isGroup) {
            "mqqapi://card/show_pslcard?src_type=internal&version=1&card_type=group&uin=$digits"
        } else {
            "mqqwpa://im/chat?chat_type=wpa&uin=$digits"
        }
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "待扫描大小"
        return when {
            bytes < 1024L -> "${bytes} B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }
}
