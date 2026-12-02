package com.codeplant.portal.qq

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import com.codeplant.portal.accessibility.PortalAccessibilityService
import com.codeplant.portal.engine.CodePlantDb
import com.codeplant.portal.engine.NativeLlmClient
import com.codeplant.portal.engine.NativePolicyEngine
import com.codeplant.portal.engine.SecureConfigStore
import com.codeplant.portal.notification.NativeNotifier
import com.codeplant.portal.notification.PortalNotificationListener
import com.codeplant.portal.shell.ShizukuBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * CodePlant QQ Automation Engine (v1.6.0):
 * 1. QQ Auto-Reply Bot (Notification RemoteInput + Keyword Rules + LLM + Whitelist + Anti-Loop Cooldown)
 * 2. QQ File Auto-Capture & Ledger (Notification parsing + Public Dir / SAF / Shizuku scanning + Format classification)
 * 3. One-Tap Direct Jump (Notification PendingIntent -> mqqapi:// deep link -> local FileProvider open)
 * 4. Dual-Channel Unified Forwarding:
 *    - To PC: LAN HTTP direct push (pc-file-receiver.py) AND/OR QQ "我的电脑/文件传输助手" system share
 *    - To Self-Created QQ Groups: Semi-auto QQ system share AND/OR optional Accessibility auto-forward to whitelisted groups
 */
class QqEngine(
    private val appContext: Context,
    private val db: CodePlantDb,
    private val cfg: SecureConfigStore,
    private val llm: NativeLlmClient,
    private val policy: NativePolicyEngine,
    private val onEmitEvent: (String, JSONObject) -> Unit,
    private val onLog: (String, String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastReplyTsMap = ConcurrentHashMap<String, Long>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val qqVaultDir: File
        get() = File(appContext.filesDir, "qq_vault").apply { mkdirs() }

    /**
     * Entrypoint invoked by PortalNotificationListener whenever a QQ / TIM notification arrives.
     */
    fun onNotificationCaptured(
        sbnKey: String,
        parsed: QqParsedNotification,
        hasDirectReply: Boolean,
        replySource: String,
        hasJumpIntent: Boolean,
    ) {
        scope.launch {
            runCatching {
                val detected = parsed.detectedFile
                val msgId = db.recordQqMessage(
                    packageName = parsed.packageName,
                    chatName = parsed.chatName,
                    sender = parsed.sender,
                    content = parsed.body,
                    isGroup = parsed.isGroup,
                    hasFile = detected != null,
                    fileName = detected?.fileName.orEmpty(),
                    fileExt = detected?.fileExt.orEmpty(),
                    replyStatus = if (hasDirectReply) "ready_reply($replySource)" else "captured",
                )

                // 1. File detection, ledger recording & instant report notification
                if (detected != null) {
                    val fileId = db.recordQqFile(
                        fileName = detected.fileName,
                        fileExt = detected.fileExt,
                        fileCategory = detected.fileCategory,
                        fileSize = 0L,
                        sourceChat = parsed.chatName,
                        sourceSender = parsed.sender,
                        isGroup = parsed.isGroup,
                        sourceKind = "notify",
                        jumpKey = sbnKey,
                    )
                    val fromLabel = if (parsed.isGroup) {
                        "群「${parsed.chatName}」(${parsed.sender})"
                    } else {
                        "联系人「${parsed.chatName}」"
                    }
                    onLog("info", "📄 捕获QQ文件：${detected.fileName} [${detected.fileExt}/${detected.fileCategory}] ← $fromLabel")
                    NativeNotifier.showReminder(
                        appContext,
                        (7000 + (fileId % 900)).toInt(),
                        "📄 捕获 QQ 文件 [${detected.fileExt}]",
                        "${detected.fileName}（${detected.fileCategory}）\n来源：$fromLabel · 点开 CodePlant 可一键直达或转发电脑/群聊",
                    )

                    // Trigger lightweight local scan shortly after to pair local file if auto-downloaded
                    scope.launch {
                        delay(2_500L)
                        val scanRes = scanLocalQqFiles(autoForwardIfEnabled = true)
                        if (scanRes.optInt("linkedCount", 0) > 0 || scanRes.optInt("newCount", 0) > 0) {
                            onEmitEvent("status_changed", JSONObject().put("source", "qq_file_scan"))
                        }
                    }
                }

                onEmitEvent("status_changed", JSONObject().put("source", "qq_notify"))

                // 2. Auto-Reply Bot evaluation (anti-loop + whitelist + rules/LLM)
                val rules = loadRules()
                val effectiveWhitelist = buildEffectiveWhitelist()
                val chatKey = parsed.chatName.lowercase()
                val decision = QqParser.evaluateAutoReply(
                    parsed = parsed,
                    botEnabled = cfg.qqBotEnabled,
                    whitelistCsv = effectiveWhitelist,
                    onlyMentionInGroup = cfg.qqOnlyMentionInGroup,
                    cooldownSec = cfg.qqCooldownSec,
                    lastRepliedAtMs = lastReplyTsMap[chatKey] ?: 0L,
                    nowMs = System.currentTimeMillis(),
                    rules = rules,
                )

                if (decision is QqAutoReplyDecision.Allow) {
                    handleBotReply(
                        msgId = msgId,
                        sbnKey = sbnKey,
                        parsed = parsed,
                        matchedRule = decision.matchedRule,
                        hasDirectReply = hasDirectReply,
                    )
                }
            }.onFailure { e ->
                onLog("warn", "QQ 通知处理异常：${e.message}")
            }
        }
    }

    private suspend fun handleBotReply(
        msgId: Long,
        sbnKey: String,
        parsed: QqParsedNotification,
        matchedRule: QqReplyRule?,
        hasDirectReply: Boolean,
    ) {
        val replyText = when {
            matchedRule != null -> matchedRule.replyText
            cfg.qqLlmReplyEnabled -> generateLlmReply(parsed)
            else -> ""
        }.trim()

        if (replyText.isEmpty()) return

        // Semi-auto mode: draft and wait for user approval instead of silent send
        if (cfg.qqBotMode != "auto") {
            db.updateQqMessageReply(msgId, "draft_pending", replyText)
            onLog("info", "🤖 QQ 拟定草稿（待确认）→「${parsed.chatName}」：$replyText")
            onEmitEvent("status_changed", JSONObject().put("source", "qq_bot_draft"))
            val allow = policy.requestConfirmation(
                title = "🤖 QQ 机器人回复确认 → ${parsed.chatName}",
                detail = "收到：${parsed.sender}：${parsed.body.take(80)}\n拟回复：$replyText",
                timeoutMs = 90_000L,
            )
            if (!allow) {
                db.updateQqMessageReply(msgId, "draft_skipped", replyText)
                onEmitEvent("status_changed", JSONObject().put("source", "qq_bot_skip"))
                return
            }
        }

        // Send via RemoteInput first
        if (hasDirectReply) {
            val (ok, msg) = PortalNotificationListener.sendQqDirectReply(
                context = appContext,
                chatName = parsed.chatName,
                message = replyText,
                sbnKey = sbnKey,
            )
            if (ok) {
                lastReplyTsMap[parsed.chatName.lowercase()] = System.currentTimeMillis()
                db.updateQqMessageReply(msgId, "auto_replied", replyText)
                onLog("info", "✅ $msg：$replyText")
                onEmitEvent("status_changed", JSONObject().put("source", "qq_bot_replied"))
                return
            }
        }

        // Optional Accessibility fallback if explicitly enabled by user
        if (cfg.qqA11yFallbackEnabled && PortalAccessibilityService.isConnected()) {
            val (ok, detail) = tryAccessibilityReply(sbnKey, parsed.chatName, replyText)
            if (ok) {
                lastReplyTsMap[parsed.chatName.lowercase()] = System.currentTimeMillis()
                db.updateQqMessageReply(msgId, "a11y_replied", replyText)
                onLog("info", "✅ QQ 无障碍自动回复「${parsed.chatName}」：$replyText")
                onEmitEvent("status_changed", JSONObject().put("source", "qq_bot_replied"))
                return
            } else {
                onLog("warn", "QQ 无障碍回复降级：$detail")
            }
        }

        // Graceful fallback: save draft and notify user
        db.updateQqMessageReply(msgId, "draft_no_channel", replyText)
        NativeNotifier.showReminder(
            appContext,
            (7500 + (msgId % 400)).toInt(),
            "🤖 QQ 待发送回复 → ${parsed.chatName}",
            "当前通知无直回入口，已生成草稿：$replyText",
        )
        onEmitEvent("status_changed", JSONObject().put("source", "qq_bot_draft"))
    }

    private suspend fun generateLlmReply(parsed: QqParsedNotification): String {
        val style = cfg.ownerSpeakingStyle.ifBlank { "简洁礼貌、自然直给、像本人回复" }
        val systemPrompt = buildString {
            append("你是机主本人的 QQ 智能回复助手。严格要求：")
            append("1) 只输出可直接发送的中文回复正文，控制在 1~2 句、60 字以内，不要加引号或解释；")
            append("2) 说话风格：$style；")
            append("3) 若对方发来文件，礼貌确认已收到文件名称并将及时查看；")
            append("4) 绝不承诺转账/付款/验证码等敏感操作。")
        }
        val userPrompt = buildString {
            append(if (parsed.isGroup) "QQ群「${parsed.chatName}」成员「${parsed.sender}」发来：" else "QQ好友「${parsed.chatName}」发来：")
            append(parsed.body)
            parsed.detectedFile?.let { f ->
                append("\n（检测到文件：${f.fileName}，格式：${f.fileExt} / ${f.fileCategory}）")
            }
        }
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userPrompt))
        return runCatching {
            val res = llm.chatWithFailover(msgs, tools = null, maxTokens = 256)
            if (res.ok) res.text.trim().removeSurrounding("「", "」").removeSurrounding("\"") else ""
        }.getOrDefault("")
    }

    /**
     * Manual reply from QQ Console UI or Agent command.
     */
    suspend fun sendManualReply(chatName: String, message: String, forceShare: Boolean = false): JSONObject =
        withContext(Dispatchers.IO) {
            val cleanChat = chatName.trim()
            val cleanMsg = message.trim()
            if (cleanMsg.isEmpty()) return@withContext JSONObject().put("ok", false).put("error", "请填写回复内容")

            if (!forceShare && cleanChat.isNotBlank()) {
                val (ok, msg) = PortalNotificationListener.sendQqDirectReply(appContext, cleanChat, cleanMsg)
                if (ok) {
                    lastReplyTsMap[cleanChat.lowercase()] = System.currentTimeMillis()
                    db.recordQqMessage(QqParser.QQ_PKG, cleanChat, "我", cleanMsg, false, replyStatus = "manual_replied", replyText = cleanMsg)
                    onLog("info", "✅ $msg")
                    onEmitEvent("status_changed", JSONObject().put("source", "qq_manual_reply"))
                    return@withContext JSONObject().put("ok", true).put("mode", "direct_reply").put("message", msg)
                }
            }

            // Fallback: Android ACTION_SEND text directly to QQ picker
            copyToClipboard(cleanMsg)
            val launched = launchQqShareText(cleanMsg)
            if (launched) {
                db.recordQqMessage(QqParser.QQ_PKG, cleanChat.ifBlank { "QQ分享选人" }, "我", cleanMsg, false, replyStatus = "shared_to_qq", replyText = cleanMsg)
                onEmitEvent("status_changed", JSONObject().put("source", "qq_manual_reply"))
                JSONObject().put("ok", true).put("mode", "qq_share")
                    .put("message", "已拉起 QQ 分享选人界面（正文已同步复制，选定「${cleanChat.ifBlank { "目标会话" }}」发送即可）")
            } else {
                JSONObject().put("ok", false).put("error", "本机未检测到 QQ / TIM 客户端，无法拉起分享")
            }
        }

    // ==================== QQ Local File Scanner (Public Dir + SAF + Shizuku) ====================

    suspend fun scanLocalQqFiles(autoForwardIfEnabled: Boolean = false): JSONObject = withContext(Dispatchers.IO) {
        val discovered = mutableListOf<ScannedFileCandidate>()
        val sourcesUsed = mutableListOf<String>()

        // 1. Public storage directories readable without root
        val extRoot = Environment.getExternalStorageDirectory()
        val publicDirs = listOf(
            File(extRoot, "Download/QQ"),
            File(extRoot, "Download/TIM"),
            File(extRoot, "Download/Tencent/QQfile_recv"),
            File(extRoot, "Tencent/QQfile_recv"),
            File(extRoot, "Documents/QQ"),
            File(extRoot, "Download"),
        )
        val recentCutoffMs = System.currentTimeMillis() - 14L * 24L * 3600L * 1000L
        for (dir in publicDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val isGenericDownload = dir.name.equals("Download", ignoreCase = true)
            val files = runCatching { dir.listFiles()?.toList().orEmpty() }.getOrDefault(emptyList())
                .filter { it.isFile && it.length() > 0 && !it.name.startsWith(".") && !it.name.endsWith(".tmp") && !it.name.endsWith(".part") }
                .filter { !isGenericDownload || it.lastModified() >= recentCutoffMs }
                .sortedByDescending { it.lastModified() }
                .take(if (isGenericDownload) 15 else 40)
            if (files.isNotEmpty()) {
                sourcesUsed.add(dir.name)
                files.forEach { f ->
                    discovered.add(
                        ScannedFileCandidate(
                            fileName = f.name,
                            fileSize = f.length(),
                            localPath = f.absolutePath,
                            contentUri = "",
                            sourceLabel = if (isGenericDownload) "下载目录" else "QQ下载目录(${dir.name})",
                            sourceKind = "public_dir",
                            lastModifiedMs = f.lastModified(),
                        ),
                    )
                }
            }
        }

        // 2. User-authorized SAF folder (e.g., user picked QQ folder via Android Document Tree)
        val safUriStr = cfg.qqSafTreeUri
        if (safUriStr.isNotBlank()) {
            val safList = scanSafTree(Uri.parse(safUriStr))
            if (safList.isNotEmpty()) {
                sourcesUsed.add("SAF授权目录")
                discovered.addAll(safList)
            }
        }

        // 3. Shizuku-assisted scan of /sdcard/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv
        if (ShizukuBridge.hasPermission()) {
            val shizukuFiles = scanQqViaShizuku()
            if (shizukuFiles.isNotEmpty()) {
                sourcesUsed.add("Shizuku直读QQ私有目录")
                discovered.addAll(shizukuFiles)
            }
        }

        // Correlate with existing notify-captured QQ file records
        val existingArr = db.listQqFiles(limit = 60)
        val notifyPending = mutableListOf<JSONObject>()
        for (i in 0 until existingArr.length()) {
            val item = existingArr.optJSONObject(i) ?: continue
            if (!item.optBoolean("hasLocalFile")) notifyPending.add(item)
        }

        var linkedCount = 0
        var newCount = 0
        val readyIdsForAutoPc = mutableListOf<Long>()

        for (cand in discovered.distinctBy { "${it.fileName}|${it.fileSize}" }.take(60)) {
            val meta = QqParser.parseFileMetadata(cand.fileName)
            val matchedNotif = notifyPending.firstOrNull { n ->
                QqParser.matchLocalFileToNotification(cand.fileName, n.optString("fileName"))
            }
            if (matchedNotif != null) {
                val id = matchedNotif.optLong("id")
                db.updateQqFileLocal(id, cand.localPath, cand.contentUri, cand.fileSize)
                notifyPending.remove(matchedNotif)
                linkedCount++
                if (!matchedNotif.optBoolean("forwardedPc")) readyIdsForAutoPc.add(id)
            } else {
                val beforeCount = db.listQqFiles(limit = 1, query = cand.fileName).length()
                val id = db.recordQqFile(
                    fileName = meta.fileName,
                    fileExt = meta.fileExt,
                    fileCategory = meta.fileCategory,
                    fileSize = cand.fileSize,
                    sourceChat = cand.sourceLabel,
                    sourceSender = "",
                    isGroup = false,
                    localPath = cand.localPath,
                    contentUri = cand.contentUri,
                    sourceKind = cand.sourceKind,
                )
                if (beforeCount == 0 && id > 0) {
                    newCount++
                    readyIdsForAutoPc.add(id)
                }
            }
        }

        // Optional auto-push to PC LAN receiver when enabled
        var autoPcPushed = 0
        if (autoForwardIfEnabled && cfg.qqAutoForwardPc && cfg.qqPcUploadUrl.isNotBlank() && readyIdsForAutoPc.isNotEmpty()) {
            val pushRes = forwardFilesToPc(readyIdsForAutoPc.take(5), channel = "lan")
            autoPcPushed = pushRes.optInt("lanSuccess", 0)
        }

        onLog(
            "info",
            "📂 QQ 文件扫描完成：发现 ${discovered.size} 个，关联通知来源 $linkedCount 个，新增入库 $newCount 个（通道：${sourcesUsed.ifEmpty { listOf("无可读目录，可授权SAF或Shizuku") }.joinToString("+")}）",
        )
        onEmitEvent("status_changed", JSONObject().put("source", "qq_file_scan"))

        JSONObject().apply {
            put("ok", true)
            put("scannedCount", discovered.size)
            put("linkedCount", linkedCount)
            put("newCount", newCount)
            put("autoPcPushed", autoPcPushed)
            put("sources", JSONArray(sourcesUsed))
            put(
                "message",
                "扫描完成：发现 ${discovered.size} 个本地文件（关联通知来源 $linkedCount 个，新增 $newCount 个）" +
                    if (autoPcPushed > 0) "，已自动直传电脑 $autoPcPushed 个" else "",
            )
        }
    }

    private fun scanSafTree(treeUri: Uri): List<ScannedFileCandidate> {
        val out = mutableListOf<ScannedFileCandidate>()
        runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            appContext.contentResolver.query(childrenUri, cols, null, null, null)?.use { c ->
                while (c.moveToNext() && out.size < 40) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val size = c.getLong(2)
                    val mime = c.getString(3).orEmpty()
                    val mtime = c.getLong(4)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    if (name.startsWith(".") || name.endsWith(".tmp")) continue
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                    out.add(
                        ScannedFileCandidate(
                            fileName = name,
                            fileSize = size,
                            localPath = "",
                            contentUri = docUri.toString(),
                            sourceLabel = "SAF授权QQ目录",
                            sourceKind = "saf",
                            lastModifiedMs = mtime,
                        ),
                    )
                }
            }
        }
        return out.sortedByDescending { it.lastModifiedMs }
    }

    private suspend fun scanQqViaShizuku(): List<ScannedFileCandidate> {
        val out = mutableListOf<ScannedFileCandidate>()
        val remoteDirs = listOf(
            "/sdcard/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv",
            "/sdcard/Android/data/com.tencent.tim/Tencent/QQfile_recv",
        )
        for (dir in remoteDirs) {
            val lsOut = ShizukuBridge.exec("ls -1t \"$dir\" 2>/dev/null | head -n 20", 5_000) ?: continue
            val names = lsOut.lines().map { it.trim() }.filter {
                it.isNotEmpty() && !it.startsWith(".") && !it.endsWith(".tmp") && !it.endsWith(".part") && it.contains(".")
            }
            for (name in names.take(15)) {
                val safeLocalName = name.replace(Regex("[/\\\\:*?\"<>|]"), "_")
                val vaultFile = File(qqVaultDir, safeLocalName)
                if (!vaultFile.exists() || vaultFile.length() == 0L) {
                    val escapedSrc = "$dir/$name".replace("\"", "\\\"")
                    val escapedDst = vaultFile.absolutePath.replace("\"", "\\\"")
                    // Only copy files <= 50MB to local vault so forwarding/open works cleanly
                    ShizukuBridge.exec(
                        "if [ -f \"$escapedSrc\" ] && [ \$(wc -c < \"$escapedSrc\") -le 52428800 ]; then cp -f \"$escapedSrc\" \"$escapedDst\" && chmod 644 \"$escapedDst\"; fi",
                        8_000,
                    )
                }
                if (vaultFile.exists() && vaultFile.length() > 0L) {
                    out.add(
                        ScannedFileCandidate(
                            fileName = name,
                            fileSize = vaultFile.length(),
                            localPath = vaultFile.absolutePath,
                            contentUri = "",
                            sourceLabel = "QQ私有接收目录(Shizuku)",
                            sourceKind = "shizuku",
                            lastModifiedMs = vaultFile.lastModified(),
                        ),
                    )
                }
            }
        }
        return out
    }

    // ==================== One-Tap Jump (Source Chat / Local File) ====================

    fun jumpToSourceChat(fileId: Long = 0L, chatNameParam: String = "", jumpKeyParam: String = ""): JSONObject {
        val rec = if (fileId > 0L) db.getQqFile(fileId) else null
        val chatName = chatNameParam.ifBlank { rec?.optString("sourceChat").orEmpty() }.trim()
        val jumpKey = jumpKeyParam.ifBlank { rec?.optString("jumpKey").orEmpty() }.trim()
        val isGroup = rec?.optBoolean("isGroup") ?: false

        // 1. Best path: original notification PendingIntent jumps straight into the exact QQ chat/group!
        if (PortalNotificationListener.launchJumpIntent(jumpKey, chatName)) {
            return JSONObject().put("ok", true).put("mode", "pending_intent")
                .put("message", "✅ 已一键直达 QQ 会话「$chatName」")
        }

        // 2. Permanent deep-link path: if user configured QQ号 / 群号 in qq_contacts
        val contact = db.findQqContact(chatName)
        val uin = contact?.optString("qqUin").orEmpty()
        val deepLink = QqParser.buildQqDeepLink(uin, contact?.optBoolean("isGroup") ?: isGroup)
        if (deepLink != null) {
            val ok = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLink)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(intent)
                true
            }.getOrDefault(false)
            if (ok) {
                return JSONObject().put("ok", true).put("mode", "mqqapi_deeplink")
                    .put("message", "✅ 已通过永久 QQ 协议直达「$chatName」($uin)")
            }
        }

        // 3. Fallback: copy chat name & launch QQ/TIM
        if (chatName.isNotBlank()) copyToClipboard(chatName)
        val pkg = resolveInstalledQqPackage()
            ?: return JSONObject().put("ok", false).put("error", "本机未安装 QQ / TIM")
        val launch = appContext.packageManager.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return JSONObject().put("ok", false).put("error", "无法启动 QQ")
        appContext.startActivity(launch)
        return JSONObject().put("ok", true).put("mode", "launch_qq_copied")
            .put("message", "已打开 QQ 并复制「$chatName」（补充录入该群号/QQ号后可实现离线永久直达）")
    }

    fun openLocalFile(fileId: Long): JSONObject {
        val rec = db.getQqFile(fileId) ?: return JSONObject().put("ok", false).put("error", "未找到该文件记录")
        val uri = resolveShareableUri(rec)
            ?: return JSONObject().put("ok", false).put("error", "该文件目前仅有通知记录，尚未落盘本地。请先点「一键直达原会话」在 QQ 中下载后再点「扫描抓取」")
        val meta = QqParser.parseFileMetadata(rec.optString("fileName"))
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, meta.mimeType)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            appContext.startActivity(Intent.createChooser(intent, "打开 ${meta.fileName}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            JSONObject().put("ok", true).put("message", "✅ 已打开 ${meta.fileName}")
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("error", "打开文件失败：${e.message}")
        }
    }

    // ==================== Unified Distribution: PC (LAN + QQ) & Self-Created Groups (Share + A11y) ====================

    /**
     * Unified send to PC:
     * - channel = "lan": HTTP POST binary + metadata directly to user's PC receiver (pc-file-receiver.py)
     * - channel = "qq_pc": System share directly to QQ (select "我的电脑 / 文件传输助手")
     * - channel = "both": Executes LAN direct upload AND launches QQ share
     */
    suspend fun forwardFilesToPc(fileIds: List<Long>, channel: String = "both"): JSONObject =
        withContext(Dispatchers.IO) {
            val targets = resolveTargetFileRecords(fileIds)
            if (targets.isEmpty()) {
                return@withContext JSONObject().put("ok", false).put("error", "暂无可发送的 QQ 文件记录，请先捕获或点击「扫描本地 QQ 文件」")
            }

            val reportLines = mutableListOf<String>()
            var lanSuccess = 0
            var lanFail = 0
            var qqShared = false

            // Channel A: LAN HTTP Direct Push to PC
            if (channel == "lan" || channel == "both") {
                val pcUrl = cfg.qqPcUploadUrl
                if (pcUrl.isBlank()) {
                    reportLines.add("⚠️ 电脑局域网地址未配置（在电脑运行 pc-file-receiver.py 后填入 http://电脑IP:18899 即可秒传）")
                } else {
                    for (rec in targets) {
                        val id = rec.optLong("id")
                        val file = materializeReadableFile(rec)
                        val (ok, detail) = if (file != null && file.exists()) {
                            uploadFileToPcLan(pcUrl, cfg.qqPcUploadToken, file, rec)
                        } else {
                            uploadMetadataReportToPcLan(pcUrl, cfg.qqPcUploadToken, rec)
                        }
                        if (ok) {
                            lanSuccess++
                            db.markQqFileForwarded(id, pcDone = true)
                            reportLines.add("✅ 局域网直传电脑：${rec.optString("fileName")}（$detail）")
                        } else {
                            lanFail++
                            reportLines.add("❌ 直传失败 ${rec.optString("fileName")}：$detail")
                        }
                    }
                }
            }

            // Channel B: QQ "我的电脑 / 文件传输助手" System Share
            if (channel == "qq_pc" || channel == "both") {
                val uris = targets.mapNotNull { resolveShareableUri(it) }
                if (uris.isNotEmpty()) {
                    val ok = launchQqShareUris(uris, "发给 QQ「我的电脑」")
                    if (ok) {
                        qqShared = true
                        targets.forEach { db.markQqFileForwarded(it.optLong("id"), pcDone = true) }
                        reportLines.add("✅ 已拉起 QQ 分享 ${uris.size} 个文件 → 请点选「我的电脑 / 文件传输助手」发送")
                    } else {
                        reportLines.add("⚠️ 未检测到 QQ 客户端，无法拉起 QQ 文件传输助手")
                    }
                } else {
                    val summaryText = buildFileReportMarkdown(targets)
                    copyToClipboard(summaryText)
                    if (launchQqShareText(summaryText)) {
                        qqShared = true
                        reportLines.add("📋 所选记录尚无本地实体，已将文件清单汇报拉起 QQ 分享给「我的电脑」")
                    }
                }
            }

            onLog("info", "🖥️ 电脑分发结果：${reportLines.joinToString(" | ")}")
            onEmitEvent("status_changed", JSONObject().put("source", "qq_forward_pc"))
            JSONObject().apply {
                put("ok", lanSuccess > 0 || qqShared)
                put("lanSuccess", lanSuccess)
                put("lanFail", lanFail)
                put("qqShared", qqShared)
                put("message", reportLines.joinToString("\n"))
            }
        }

    /**
     * Unified forward to user's self-created QQ groups:
     * - mode = "share": Safe semi-auto Android ACTION_SEND / ACTION_SEND_MULTIPLE to QQ + clipboard group hints
     * - mode = "a11y": Accessibility auto-forward to whitelisted self-created QQ groups (confirmation gated + emergency stop)
     */
    suspend fun forwardFilesToGroups(
        fileIds: List<Long>,
        groupNamesParam: List<String> = emptyList(),
        mode: String = "share",
    ): JSONObject = withContext(Dispatchers.IO) {
        val targets = resolveTargetFileRecords(fileIds)
        if (targets.isEmpty()) {
            return@withContext JSONObject().put("ok", false).put("error", "暂无可转发的 QQ 文件记录")
        }
        val groups = groupNamesParam.ifEmpty { getConfiguredSelfGroups() }
        if (groups.isEmpty()) {
            return@withContext JSONObject().put("ok", false).put("error", "请先在下方设置「我的自建接收群」（逗号分隔，如：资料归档群, 硬件文件群）")
        }
        val uris = targets.mapNotNull { resolveShareableUri(it) }
        val namesPreview = targets.joinToString("、") { "${it.optString("fileName")}[${it.optString("fileExt")}]" }

        if (mode == "a11y") {
            if (!PortalAccessibilityService.isConnected()) {
                return@withContext JSONObject().put("ok", false).put("error", "无障碍服务未开启，已安全中止自动转发；可改用「半自动QQ分享转发」")
            }
            val allow = policy.requestConfirmation(
                title = "👥 确认无障碍转发到自建 QQ 群",
                detail = "文件（${targets.size}个）：${namesPreview.take(120)}\n目标自建群：${groups.joinToString("、")}\n（随时可点悬浮 ■ 急停中断）",
                timeoutMs = 60_000L,
            )
            if (!allow) {
                return@withContext JSONObject().put("ok", false).put("error", "已取消自动转发")
            }
            val a11y = PortalAccessibilityService.instance
                ?: return@withContext JSONObject().put("ok", false).put("error", "无障碍服务未就绪")
            val succeededGroups = mutableListOf<String>()
            val failedGroups = mutableListOf<String>()

            for (g in groups) {
                val launched = if (uris.isNotEmpty()) {
                    launchQqShareUris(uris, "转发至 $g")
                } else {
                    launchQqShareText(buildFileReportMarkdown(targets))
                }
                if (!launched) {
                    failedGroups.add("$g(未拉起QQ)")
                    continue
                }
                delay(1_400L)
                // Search target self-created group inside QQ share picker
                a11y.findAndTapByText("搜索", timeoutMs = 1_500L)
                delay(400L)
                val typed = a11y.inputText(g)
                delay(900L)
                val tappedGroup = a11y.findAndTapByText(g, timeoutMs = 2_000L)
                delay(700L)
                val tappedSend = if (tappedGroup.ok) a11y.findAndTapByText("发送", timeoutMs = 2_000L) else null
                if (typed && tappedGroup.ok && tappedSend?.ok == true) {
                    succeededGroups.add(g)
                    delay(800L)
                } else {
                    failedGroups.add("$g(需手动点选)")
                }
            }
            if (succeededGroups.isNotEmpty()) {
                targets.forEach { db.markQqFileForwarded(it.optLong("id"), groupsAdded = succeededGroups) }
            }
            onEmitEvent("status_changed", JSONObject().put("source", "qq_forward_groups"))
            return@withContext JSONObject().apply {
                put("ok", succeededGroups.isNotEmpty())
                put(
                    "message",
                    buildString {
                        if (succeededGroups.isNotEmpty()) append("✅ 已自动转发到自建群：${succeededGroups.joinToString("、")}")
                        if (failedGroups.isNotEmpty()) {
                            if (isNotEmpty()) append("\n")
                            append("⚠️ 以下群需手动确认：${failedGroups.joinToString("、")}")
                        }
                    },
                )
            }
        }

        // Default safe mode: Semi-auto QQ system share
        copyToClipboard(groups.joinToString(" / "))
        val launched = if (uris.isNotEmpty()) {
            launchQqShareUris(uris, "转发到自建群：${groups.joinToString("、")}")
        } else {
            launchQqShareText(buildFileReportMarkdown(targets))
        }
        if (launched) {
            targets.forEach { db.markQqFileForwarded(it.optLong("id"), groupsAdded = groups) }
            onEmitEvent("status_changed", JSONObject().put("source", "qq_forward_groups"))
            JSONObject().put("ok", true).put("mode", "share")
                .put("message", "✅ 已拉起 QQ 分享（${if (uris.isNotEmpty()) "${uris.size} 个实体文件" else "文件清单汇总"}），请在 QQ 中勾选自建群：${groups.joinToString("、")}")
        } else {
            JSONObject().put("ok", false).put("error", "本机未检测到 QQ / TIM 客户端")
        }
    }

    fun buildFileReportMarkdown(records: List<JSONObject>? = null): String {
        val list = records ?: run {
            val arr = db.listQqFiles(limit = 50)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        }
        if (list.isEmpty()) return "# QQ 抓取文件汇报\n\n当前暂无已捕获的 QQ 文件记录。"
        val byExt = list.groupingBy { it.optString("fileExt", "未知格式") }.eachCount()
        return buildString {
            appendLine("# 📂 QQ 文件自动抓取汇报（共 ${list.size} 份）")
            appendLine("- **生成时间**：${CodePlantDb.isoNow().replace("T", " ")}")
            appendLine("- **格式分布**：${byExt.entries.sortedByDescending { it.value }.joinToString(" · ") { "${it.key}(${it.value})" }}")
            appendLine()
            appendLine("| 序号 | 文件名称 | 格式 | 分类 | 来源联系人/群 | 大小 | 状态 |")
            appendLine("| :---: | :--- | :---: | :---: | :--- | :---: | :---: |")
            list.forEachIndexed { idx, r ->
                val src = if (r.optBoolean("isGroup")) {
                    "👥 ${r.optString("sourceChat")}" + r.optString("sourceSender").takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                } else {
                    "👤 ${r.optString("sourceChat")}"
                }
                val st = buildString {
                    append(if (r.optBoolean("hasLocalFile")) "本地已抓" else "仅通知记录")
                    if (r.optBoolean("forwardedPc")) append("·已传电脑")
                    val fg = r.optString("forwardedGroups")
                    if (fg.isNotBlank()) append("·已转群")
                }
                appendLine(
                    "| ${idx + 1} | ${r.optString("fileName").replace("|", "/")} | `${r.optString("fileExt")}` | ${r.optString("fileCategory")} | $src | ${QqParser.formatFileSize(r.optLong("fileSize"))} | $st |",
                )
            }
        }
    }

    fun saveReportToKnowledgeBase(): JSONObject {
        val md = buildFileReportMarkdown()
        val saved = db.saveItem(
            kind = "kb",
            category = "QQ文件台账",
            title = "QQ 抓取文件汇报 · ${CodePlantDb.todayDateStr()}",
            content = md,
            tags = "QQ文件,自动抓取,归档",
            source = "qq_file_report",
        )
        val id = saved.optLong("id", 0L)
        onEmitEvent("status_changed", JSONObject().put("source", "qq_report_kb"))
        return JSONObject().put("ok", id > 0).put("itemId", id).put("markdown", md)
            .put("message", "✅ 已生成并保存 QQ 文件汇总汇报到「检索库 → 本地统一知识库」")
    }

    // ==================== Helpers ====================

    private fun uploadFileToPcLan(baseUrl: String, token: String, file: File, rec: JSONObject): Pair<Boolean, String> =
        runCatching {
            val encodedName = URLEncoder.encode(rec.optString("fileName").ifBlank { file.name }, "UTF-8")
            val encodedChat = URLEncoder.encode(rec.optString("sourceChat"), "UTF-8")
            val encodedSender = URLEncoder.encode(rec.optString("sourceSender"), "UTF-8")
            val req = Request.Builder()
                .url("$baseUrl/upload")
                .header("X-File-Name", encodedName)
                .header("X-File-Ext", rec.optString("fileExt"))
                .header("X-Source-Chat", encodedChat)
                .header("X-Source-Sender", encodedSender)
                .header("X-Is-Group", rec.optBoolean("isGroup").toString())
                .apply { if (token.isNotBlank()) header("X-Auth-Token", token) }
                .post(file.asRequestBody("application/octet-stream".toMediaTypeOrNull()))
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    true to "HTTP ${resp.code}"
                } else {
                    false to "HTTP ${resp.code} ${resp.body?.string()?.take(80).orEmpty()}"
                }
            }
        }.getOrElse { e -> false to (e.message ?: "连接电脑失败") }

    private fun uploadMetadataReportToPcLan(baseUrl: String, token: String, rec: JSONObject): Pair<Boolean, String> =
        runCatching {
            val req = Request.Builder()
                .url("$baseUrl/report")
                .apply { if (token.isNotBlank()) header("X-Auth-Token", token) }
                .post(rec.toString().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) true to "仅元数据已同步电脑" else false to "HTTP ${resp.code}"
            }
        }.getOrElse { e -> false to (e.message ?: "连接电脑失败") }

    private fun materializeReadableFile(rec: JSONObject): File? {
        val localPath = rec.optString("localPath")
        if (localPath.isNotBlank()) {
            val f = File(localPath)
            if (f.exists() && f.canRead()) return f
        }
        val uriStr = rec.optString("contentUri")
        if (uriStr.isNotBlank()) {
            return runCatching {
                val safeName = rec.optString("fileName").replace(Regex("[/\\\\:*?\"<>|]"), "_").ifBlank { "qq_file_${rec.optLong("id")}" }
                val dst = File(qqVaultDir, safeName)
                appContext.contentResolver.openInputStream(Uri.parse(uriStr))?.use { ins ->
                    FileOutputStream(dst).use { out -> ins.copyTo(out) }
                }
                if (dst.exists() && dst.length() > 0L) dst else null
            }.getOrNull()
        }
        return null
    }

    private fun resolveShareableUri(rec: JSONObject): Uri? {
        val uriStr = rec.optString("contentUri")
        if (uriStr.isNotBlank()) return runCatching { Uri.parse(uriStr) }.getOrNull()
        val f = materializeReadableFile(rec) ?: return null
        return runCatching {
            FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", f)
        }.getOrNull()
    }

    private fun resolveTargetFileRecords(fileIds: List<Long>): List<JSONObject> {
        if (fileIds.isNotEmpty()) return fileIds.mapNotNull { db.getQqFile(it) }
        val arr = db.listQqFiles(limit = 10)
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    private suspend fun tryAccessibilityReply(sbnKey: String, chatName: String, replyText: String): Pair<Boolean, String> {
        val a11y = PortalAccessibilityService.instance ?: return false to "无障碍未连接"
        val jumped = PortalNotificationListener.launchJumpIntent(sbnKey, chatName)
        if (!jumped) return false to "无通知直达入口"
        delay(900L)
        val typed = a11y.inputText(replyText)
        if (!typed) return false to "未定位到QQ输入框"
        delay(450L)
        val send = a11y.findAndTapByText("发送", timeoutMs = 2_000L)
        return if (send.ok) true to "已发送" else false to "未找到发送按钮"
    }

    private fun resolveInstalledQqPackage(): String? {
        for (pkg in listOf(QqParser.QQ_PKG, QqParser.TIM_PKG)) {
            if (runCatching { appContext.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull() != null) {
                return pkg
            }
        }
        return null
    }

    private fun launchQqShareText(text: String): Boolean {
        val pkg = resolveInstalledQqPackage() ?: return false
        return runCatching {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun launchQqShareUris(uris: List<Uri>, title: String): Boolean {
        val pkg = resolveInstalledQqPackage() ?: return false
        return runCatching {
            val intent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = "*/*"
                    putExtra(Intent.EXTRA_STREAM, uris.first())
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "*/*"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                }
            }.apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            appContext.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    private fun copyToClipboard(text: String) {
        mainHandler.post {
            runCatching {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("codeplant_qq", text))
            }
        }
    }

    private fun loadRules(): List<QqReplyRule> {
        val arr = db.listQqReplyRules()
        val out = mutableListOf<QqReplyRule>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                QqReplyRule(
                    id = o.optLong("id"),
                    keyword = o.optString("keyword"),
                    replyText = o.optString("replyText"),
                    scope = o.optString("scope", "all"),
                    enabled = o.optBoolean("enabled", true),
                ),
            )
        }
        return out
    }

    private fun buildEffectiveWhitelist(): String {
        val fromCfg = QqParser.parseListCsv(cfg.qqReplyWhitelist).toMutableSet()
        val contacts = db.listQqContacts()
        for (i in 0 until contacts.length()) {
            val c = contacts.optJSONObject(i) ?: continue
            if (c.optBoolean("whitelistReply")) fromCfg.add(c.optString("chatName"))
        }
        return fromCfg.joinToString(",")
    }

    fun getConfiguredSelfGroups(): List<String> {
        val set = QqParser.parseListCsv(cfg.qqSelfGroups).toMutableSet()
        val contacts = db.listQqContacts()
        for (i in 0 until contacts.length()) {
            val c = contacts.optJSONObject(i) ?: continue
            if (c.optBoolean("isSelfGroup") || c.optBoolean("autoForwardTarget")) {
                set.add(c.optString("chatName"))
            }
        }
        return set.filter { it.isNotBlank() }
    }

    fun getConfigSnapshotJson(): JSONObject = JSONObject().apply {
        put("botEnabled", cfg.qqBotEnabled)
        put("botMode", cfg.qqBotMode)
        put("llmReplyEnabled", cfg.qqLlmReplyEnabled)
        put("whitelist", cfg.qqReplyWhitelist)
        put("onlyMentionInGroup", cfg.qqOnlyMentionInGroup)
        put("cooldownSec", cfg.qqCooldownSec)
        put("a11yFallbackEnabled", cfg.qqA11yFallbackEnabled)
        put("selfAliases", cfg.qqSelfAliases)
        put("pcUploadUrl", cfg.qqPcUploadUrl)
        put("pcTokenSet", cfg.qqPcUploadToken.isNotBlank())
        put("selfGroups", cfg.qqSelfGroups)
        put("effectiveSelfGroups", JSONArray(getConfiguredSelfGroups()))
        put("autoForwardPc", cfg.qqAutoForwardPc)
        put("safTreeConfigured", cfg.qqSafTreeUri.isNotBlank())
        put("shizukuReady", ShizukuBridge.hasPermission())
        put("qqInstalled", resolveInstalledQqPackage() != null)
        put("activeReplyChats", JSONArray(PortalNotificationListener.listActiveQqReplyChats()))
    }

    private data class ScannedFileCandidate(
        val fileName: String,
        val fileSize: Long,
        val localPath: String,
        val contentUri: String,
        val sourceLabel: String,
        val sourceKind: String,
        val lastModifiedMs: Long,
    )
}
