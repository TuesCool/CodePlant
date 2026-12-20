package com.codeplant.portal

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import com.codeplant.portal.engine.NativeAgentRuntime
import com.codeplant.portal.notification.NativeNotifier
import com.codeplant.portal.service.PortalForegroundService
import com.codeplant.portal.shell.ShizukuBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream

/**
 * CodePlant Standalone Desktop APK Host.
 * - Loads embedded precision dark UI via official Android WebViewAssetLoader (zero file://, zero external server!).
 * - Uses native Android WindowInsets (adjustResize) so keyboard lifts bottom dock smoothly with zero hacks.
 * - Exposes a strictly typed, fixed-action NativeBridge (zero arbitrary command execution).
 * - Opens external URLs (Chongbuluo links, docs) directly in system browser.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var runtime: NativeAgentRuntime
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var speechRecognizer: SpeechRecognizer? = null
    private var pendingSttStartAfterPerm = false

    private val micPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && pendingSttStartAfterPerm) {
            pendingSttStartAfterPerm = false
            startLiveSpeechRecognition()
        } else if (!granted) {
            pendingSttStartAfterPerm = false
            pushEventToWeb(
                "toolbox_stt",
                JSONObject().put("state", "error").put("error", "未授予麦克风录音权限，可在系统设置开启或改用「导入音频文件」"),
            )
        }
    }

    private val speechIntentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        val txt = matches?.firstOrNull().orEmpty().trim()
        if (txt.isNotBlank()) {
            pushEventToWeb("toolbox_stt", JSONObject().put("state", "final").put("text", txt))
        } else {
            pushEventToWeb("toolbox_stt", JSONObject().put("state", "idle").put("text", ""))
        }
    }

    private val toolboxPickImagesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        uiScope.launch {
            val arr = JSONArray()
            uris.take(40).forEachIndexed { idx, uri ->
                copyUriToToolboxPick(uri, "img_${System.currentTimeMillis()}_$idx")?.let { f ->
                    arr.put(JSONObject().put("name", f.name).put("path", f.absolutePath).put("sizeBytes", f.length()))
                }
            }
            pushEventToWeb("toolbox_images_picked", JSONObject().put("files", arr))
        }
    }

    private val toolboxPickDocLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        uiScope.launch {
            copyUriToToolboxPick(uri, "doc_${System.currentTimeMillis()}")?.let { f ->
                pushEventToWeb(
                    "toolbox_doc_picked",
                    JSONObject()
                        .put("name", f.name)
                        .put("path", f.absolutePath)
                        .put("ext", f.extension.lowercase())
                        .put("sizeBytes", f.length()),
                )
            }
        }
    }

    private val toolboxPickAudioLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        uiScope.launch {
            copyUriToToolboxPick(uri, "audio_${System.currentTimeMillis()}")?.let { f ->
                pushEventToWeb(
                    "toolbox_audio_picked",
                    JSONObject().put("name", f.name).put("path", f.absolutePath).put("sizeBytes", f.length()),
                )
            }
        }
    }

    private val qqSafPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            runtime.cfg.qqSafTreeUri = uri.toString()
            runtime.db.appendRunLog("INFO", "📂 已授权 QQ 文件扫描目录：$uri")
            uiScope.launch {
                runtime.qq.scanLocalQqFiles(autoForwardIfEnabled = false)
                pushEventToWeb("status_changed", JSONObject().put("source", "qq_saf_granted"))
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, true)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.parseColor("#0B0C0F")
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.parseColor("#0B0C0F")

        ShizukuBridge.init(this)
        PortalForegroundService.start(this)
        runtime = NativeAgentRuntime.get(this)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/live/", WebViewAssetLoader.InternalStoragePathHandler(this, runtime.updater.getWebActiveDir()))
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0C0F"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportZoom(false)

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url.toString()
                    if (url.startsWith("https://appassets.androidplatform.net/")) return false
                    // Open external clickable links (Chongbuluo / Notion / Feishu) in system browser!
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    }
                    return true
                }
            }
            addJavascriptInterface(NativeJsBridge(), "CodePlantNative")
        }

        // Apply system bar + IME insets cleanly so bottom command bar tracks MI14 keyboard pixel-perfectly!
        ViewCompat.setOnApplyWindowInsetsListener(webView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setContentView(webView)

        runtime.setEventSink { event, data ->
            pushEventToWeb(event, data)
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    webView.evaluateJavascript("window.__onAndroidBack && window.__onAndroidBack()") { res ->
                        if (res != "true") {
                            moveTaskToBack(true)
                        }
                    }
                }
            },
        )

        webView.loadUrl(runtime.updater.getWebEntryUrl())
    }

    override fun onResume() {
        super.onResume()
        ShizukuBridge.refresh()
        pushEventToWeb("status_changed", JSONObject().put("resumed", true))
    }

    override fun onDestroy() {
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
        runtime.setEventSink(null)
        uiScope.cancel()
        webView.destroy()
        super.onDestroy()
    }

    private fun pushEventToWeb(event: String, data: JSONObject) {
        val js = "window.__onNativeEvent && window.__onNativeEvent(${JSONObject.quote(event)}, ${data});"
        runOnUiThread {
            runCatching { webView.evaluateJavascript(js, null) }
        }
    }

    private fun resolveRpc(callId: String, ok: Boolean, payload: Any) {
        val wrapped = JSONObject()
            .put("callId", callId)
            .put("ok", ok)
            .put("data", payload)
        val js = "window.__onNativeResult && window.__onNativeResult(${wrapped});"
        runOnUiThread {
            runCatching { webView.evaluateJavascript(js, null) }
        }
    }

    private inner class NativeJsBridge {
        @JavascriptInterface
        fun invoke(callId: String, action: String, payloadJson: String) {
            uiScope.launch {
                try {
                    val p = if (payloadJson.isBlank()) JSONObject() else JSONObject(payloadJson)
                    val res: Any = handleAction(action, p)
                    resolveRpc(callId, true, res)
                } catch (e: Exception) {
                    resolveRpc(callId, false, JSONObject().put("error", e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }

    private suspend fun handleAction(action: String, p: JSONObject): Any {
        return when (action) {
            "status" -> runtime.getFullStatusJson()
            "chat.send" -> {
                runtime.startUserInstruction(p.optString("message"))
                JSONObject().put("ok", true)
            }
            "chat.abort" -> {
                runtime.abortCurrentTask("界面急停")
                JSONObject().put("ok", true)
            }
            "chat.reset" -> {
                runtime.resetConversation()
                JSONObject().put("ok", true)
            }
            "agent.planMode" -> {
                runtime.cfg.planModeEnabled = p.optBoolean("enabled", true)
                JSONObject().put("ok", true).put("planModeEnabled", runtime.cfg.planModeEnabled)
            }
            "confirm.resolve" -> {
                val ok = runtime.policy.resolve(p.optString("id"), p.optBoolean("allow"))
                JSONObject().put("ok", ok)
            }
            "task.add" -> runtime.db.addTask(
                title = p.optString("title"),
                priority = p.optString("priority", "P1"),
                estimateMin = p.optInt("estimateMin", 30),
                dueAt = p.optString("dueAt"),
                notes = p.optString("notes"),
                taskType = p.optString("taskType", "normal"),
                category = p.optString("category"),
                willLevel = p.optString("willLevel", "medium"),
                linkUrl = p.optString("linkUrl"),
            )
            "task.update" -> runtime.db.updateTask(
                id = p.optLong("id"),
                title = if (p.has("title")) p.optString("title") else null,
                priority = if (p.has("priority")) p.optString("priority") else null,
                notes = if (p.has("notes")) p.optString("notes") else null,
                status = if (p.has("status")) p.optString("status") else null,
                blocker = if (p.has("blocker")) p.optString("blocker") else null,
                dueAt = if (p.has("dueAt")) p.optString("dueAt") else null,
                taskType = if (p.has("taskType")) p.optString("taskType") else null,
                category = if (p.has("category")) p.optString("category") else null,
                keywords = if (p.has("keywords")) p.optString("keywords") else null,
                remindEnabled = if (p.has("remindEnabled")) p.optBoolean("remindEnabled") else null,
                willLevel = if (p.has("willLevel")) p.optString("willLevel") else null,
                linkUrl = if (p.has("linkUrl")) p.optString("linkUrl") else null,
            ) ?: JSONObject().put("ok", false)
            "task.exportMd" -> {
                val idsArr = p.optJSONArray("ids")
                val idList = mutableListOf<Long>()
                if (idsArr != null) {
                    for (i in 0 until idsArr.length()) idList.add(idsArr.optLong(i))
                }
                val md = runtime.db.exportTasksMarkdown(idList)
                val dir = java.io.File(filesDir, "exports").apply { mkdirs() }
                val suffix = if (idList.isEmpty()) "all" else "part-${idList.size}"
                val f = java.io.File(dir, "codeplant-requirements-$suffix-${com.codeplant.portal.engine.CodePlantDb.todayDateStr()}.md")
                f.writeText(md, Charsets.UTF_8)
                runOnUiThread {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("codeplant_req_md", md))
                }
                JSONObject().put("ok", true).put("filePath", f.absolutePath).put("markdown", md).put("message", "✅ 已导出排版美观的 Markdown（${f.name}）并复制到剪贴板")
            }
            "task.delete" -> JSONObject().put("ok", runtime.db.deleteTask(p.optLong("id")))
            "task.step.add" -> runtime.db.addTaskStep(
                taskId = p.optLong("taskId"),
                title = p.optString("title"),
                problem = p.optString("problem"),
                solution = p.optString("solution"),
            )
            "task.step.update" -> JSONObject().put(
                "ok",
                runtime.db.updateTaskStep(
                    stepId = p.optLong("stepId"),
                    title = if (p.has("title")) p.optString("title") else null,
                    status = if (p.has("status")) p.optString("status") else null,
                    problem = if (p.has("problem")) p.optString("problem") else null,
                    solution = if (p.has("solution")) p.optString("solution") else null,
                ),
            )
            "task.step.delete" -> JSONObject().put("ok", runtime.db.deleteTaskStep(p.optLong("stepId")))
            "task.blockerAdvice" -> JSONObject().put("advice", runtime.solveBlocker(p.optString("problem"), p.optLong("id")))
            "plan.generate" -> {
                val plan = runtime.db.generateDailyPlan(p.optInt("startHour", 9), p.optBoolean("fromNow", true))
                NativeNotifier.showReminder(
                    this,
                    2099,
                    "📅 今日行动计划已排定",
                    "共安排 ${plan.optJSONArray("slots")?.length() ?: 0} 个含 30% 余量的时间块。",
                )
                plan
            }
            "plan.weightedGenerate" -> {
                val plan = runtime.generateAiWeightedSchedule(
                    strategy = p.optString("strategy", "balanced"),
                    energyLevel = p.optString("energyLevel", "medium"),
                    strongWill = p.optString("strongWill"),
                    weakWill = p.optString("weakWill"),
                    busyWindow = p.optString("busyWindow"),
                )
                NativeNotifier.showReminder(
                    this,
                    2099,
                    "⚡ AI 加权排期已生成",
                    plan.optJSONObject("modelMeta")?.optString("summary") ?: "今日时间块已排定",
                )
                plan
            }
            "infoSource.save" -> runtime.db.saveInfoSource(
                id = p.optLong("id", 0L),
                title = p.optString("title"),
                icon = p.optString("icon", "🌐"),
                url = p.optString("url"),
                category = p.optString("category", "自定义"),
                note = p.optString("note"),
            )
            "infoSource.delete" -> JSONObject().put("ok", runtime.db.deleteInfoSource(p.optLong("id")))

            // Rental Room Inventory & Dual-Node Expiry Reminders (v1.6.1)
            "roomItem.save" -> {
                val res = runtime.db.saveRoomItem(
                    id = p.optLong("id", 0L),
                    name = p.optString("name"),
                    category = p.optString("category", "杂项"),
                    subCategory = p.optString("subCategory"),
                    styleTags = p.optString("styleTags"),
                    status = p.optString("status", "in_use"),
                    quantity = p.optInt("quantity", 1),
                    location = p.optString("location"),
                    purchasedAt = p.optString("purchasedAt"),
                    shelfLifeDays = p.optInt("shelfLifeDays", 0),
                    expiresAt = p.optString("expiresAt"),
                    remindEnabled = p.optBoolean("remindEnabled", true),
                    notes = p.optString("notes"),
                )
                if (res.optBoolean("ok")) {
                    // Trigger immediately if newly entered item is already at halfway/prev-day threshold
                    runCatching { runtime.checkRoomExpiryRemindersNow(forceResendPreview = false) }
                }
                res
            }
            "roomItem.status" -> JSONObject().put("ok", runtime.db.updateRoomItemStatus(p.optLong("id"), p.optString("status", "in_use")))
            "roomItem.qty" -> JSONObject().put("ok", runtime.db.updateRoomItemQuantity(p.optLong("id"), p.optInt("delta", 0)))
            "roomItem.delete" -> JSONObject().put("ok", runtime.db.deleteRoomItem(p.optLong("id")))
            "roomItem.checkReminders" -> runtime.checkRoomExpiryRemindersNow(forceResendPreview = true)
            "roomItem.seedSamples" -> {
                val added = runtime.db.seedRoomItemSamples()
                if (added > 0) {
                    runCatching { runtime.checkRoomExpiryRemindersNow(forceResendPreview = false) }
                }
                JSONObject()
                    .put("ok", true)
                    .put("added", added)
                    .put("message", if (added > 0) "✅ 已填入 $added 件常用出租房示例物品（含过半与前1天提醒演示）" else "台账已有物品，未重复填充示例")
            }

            // Craft Process & Culinary Engineering (v1.6.2)
            "craftEntry.save" -> runtime.db.saveCraftEntry(
                id = p.optLong("id", 0L),
                domain = p.optString("domain", "cooking"),
                category = p.optString("category", "自定义工艺"),
                title = p.optString("title"),
                summary = p.optString("summary"),
                stepsText = p.optString("stepsText"),
                principle = p.optString("principle"),
                methodTips = p.optString("methodTips"),
                tags = p.optString("tags"),
                linkUrl = p.optString("linkUrl"),
            )
            "craftEntry.delete" -> JSONObject().put("ok", runtime.db.deleteCraftEntry(p.optLong("id")))
            "craftLink.save" -> runtime.db.saveCraftTagLink(
                targetKey = p.optString("targetKey"),
                title = p.optString("title"),
                url = p.optString("url"),
                note = p.optString("note"),
            )
            "craftLink.delete" -> JSONObject().put("ok", runtime.db.deleteCraftTagLink(p.optLong("id")))
            "browser.open" -> {
                val targetUrl = p.optString("url").ifBlank { "https://cn.bing.com" }
                runOnUiThread { openInAppBingBrowser(targetUrl) }
                JSONObject().put("ok", true)
            }
            "healthDim.save" -> runtime.db.saveHealthDimension(
                id = p.optLong("id", 0L),
                dimKey = p.optString("dimKey", "custom"),
                title = p.optString("title"),
                icon = p.optString("icon", "💚"),
                valueText = p.optString("valueText"),
                score = p.optInt("score", 7),
                note = p.optString("note"),
            )
            "healthDim.delete" -> JSONObject().put("ok", runtime.db.deleteHealthDimension(p.optLong("id")))
            "jplan.toggle" -> JSONObject().put(
                "ok",
                runtime.db.toggleJPlanStage(
                    id = p.optLong("id"),
                    completed = p.optBoolean("completed"),
                    reflection = if (p.has("reflection")) p.optString("reflection") else null,
                ),
            )
            "jplan.add" -> runtime.db.addJPlanStage(
                stageTitle = p.optString("stageTitle"),
                milestoneTitle = p.optString("milestoneTitle"),
                logicNote = p.optString("logicNote"),
                actionPlan = p.optString("actionPlan"),
                feasibilityPct = p.optInt("feasibilityPct", 85),
            )
            "jplan.evaluate" -> runtime.evaluateJPlanWithAi()
            "layout.save" -> {
                if (p.has("layoutConfig")) runtime.cfg.layoutConfigJson = p.optJSONObject("layoutConfig")?.toString() ?: "{}"
                if (p.has("presetName")) runtime.cfg.layoutPresetName = p.optString("presetName")
                JSONObject().put("ok", true)
            }
            "update.listVersions" -> runtime.updater.listReleaseVersions()
            "update.rollback" -> {
                val res = runtime.updater.rollbackToVersion(
                    versionName = p.optString("versionName"),
                    webBundleUrl = p.optString("webBundleUrl"),
                    apkUrl = p.optString("apkUrl"),
                ) { pct, read, total, stage ->
                    pushEventToWeb(
                        "update_progress",
                        JSONObject()
                            .put("percent", pct)
                            .put("downloadedBytes", read)
                            .put("totalBytes", total)
                            .put("stage", stage),
                    )
                }
                if (res.optBoolean("ok")) pushEventToWeb("update_ready", res)
                res
            }
            "plan.toggle" -> {
                runtime.db.togglePlanSlot(p.optString("slotId"), p.optBoolean("done"))
                JSONObject().put("ok", true)
            }
            "plan.updateSlot" -> JSONObject().put(
                "ok",
                runtime.db.updatePlanSlotTime(
                    slotId = p.optString("slotId"),
                    startTime = p.optString("startTime"),
                    endTime = p.optString("endTime"),
                ),
            )
            "connector.pushGithub" -> runtime.syncHub.pushToGithub(
                path = p.optString("path"),
                title = p.optString("title"),
                markdown = p.optString("markdown"),
                repoOverride = p.optString("repo"),
                branchOverride = p.optString("branch"),
            )
            "review.weekly" -> JSONObject().put("markdown", runtime.db.buildWeeklyReviewMarkdown())
            "notify.test" -> {
                NativeNotifier.showReminder(this, 2088, "🔔 CodePlant 独立提醒测试", "零服务器本地原生通知通道已连通！")
                JSONObject().put("ok", true)
            }

            // Items (Capture / Idea / Quote / Script / KB) & Ebbinghaus Practice
            "item.save" -> runtime.db.saveItem(
                id = p.optLong("id", 0),
                kind = p.optString("kind", "kb"),
                category = p.optString("category", "inbox"),
                title = p.optString("title"),
                content = p.optString("content"),
                fieldsJson = p.optString("fieldsJson", "{}"),
                url = p.optString("url"),
                tags = p.optString("tags"),
                source = p.optString("source", "local"),
            )
            "item.list" -> JSONObject().put("items", runtime.db.listItems(p.optString("kind", "all"), p.optString("query", "")))
            "item.delete" -> JSONObject().put("ok", runtime.db.deleteItem(p.optLong("id")))
            "item.captureUrl" -> runtime.syncHub.captureUrl(p.optString("url"), p.optString("tags"))
            "practice.evaluate" -> runtime.evaluatePractice(p.optLong("id"), p.optString("answer"))
            "practice.challenge.start" -> runtime.generatePracticeChallenge(
                domain = p.optString("domain", "职场推进"),
                topic = p.optString("topic", "任务推进"),
                level = p.optInt("level", 1),
            )
            "practice.challenge.submit" -> runtime.submitPracticeChallenge(
                domain = p.optString("domain", "职场推进"),
                topic = p.optString("topic", "任务推进"),
                level = p.optInt("level", 1),
                scenario = p.optString("scenario"),
                example = p.optString("example"),
                userAnswer = p.optString("answer"),
            )
            "viz.node.save" -> runtime.db.saveVizNode(
                id = p.optLong("id", 0),
                nodeType = p.optString("nodeType", "idea"),
                title = p.optString("title"),
                icon = p.optString("icon", "💡"),
                content = p.optString("content"),
                url = p.optString("url"),
                customCategory = p.optString("category"),
                customTopic = p.optString("topic"),
            )
            "viz.node.delete" -> JSONObject().put("ok", runtime.db.deleteVizNode(p.optLong("id")))
            "viz.node.compact" -> runtime.db.compactOldVizNodes()
            "viz.node.export" -> {
                val md = runtime.db.exportVizNodesMarkdown()
                val dir = java.io.File(filesDir, "exports").apply { mkdirs() }
                val f = java.io.File(dir, "codeplant-viz-${com.codeplant.portal.engine.CodePlantDb.todayDateStr()}.md")
                f.writeText(md, Charsets.UTF_8)
                runOnUiThread {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("codeplant_export", md))
                }
                JSONObject().put("ok", true).put("filePath", f.absolutePath).put("markdown", md).put("message", "已导出 Markdown 并复制到剪贴板：${f.name}")
            }

            // Search & Platform Sync
            "chongbuluo.search" -> runtime.syncHub.searchChongbuluo(p.optString("query"))
            "metaso.search" -> runtime.syncHub.searchMetaso(p.optString("query"), p.optString("scope", "webpage"))
            "connector.save" -> {
                runtime.cfg.saveConnector(p.optString("platform"), p.optJSONObject("patch") ?: JSONObject())
                JSONObject().put("ok", true)
            }
            "connector.test" -> runtime.syncHub.testOrSyncConnector(p.optString("platform"), false)
            "connector.sync" -> runtime.syncHub.testOrSyncConnector(p.optString("platform"), true)
            "connector.pushFeishu" -> runtime.syncHub.pushToFeishu(
                p.optString("title"),
                p.optString("markdown"),
                p.optJSONArray("links"),
                p.optLong("entityId", 0),
            )

            // Models, Persistent Key Vault & 原理明 Knowledge Base
            "model.switch" -> {
                val role = p.optString("role", "primary")
                val ep = runtime.cfg.switchRoleModel(
                    role = role,
                    providerId = p.optString("providerId"),
                    baseUrl = p.optString("baseUrl"),
                    model = p.optString("model"),
                    supportsImages = if (p.has("supportsImages")) p.optBoolean("supportsImages") else null,
                )
                JSONObject()
                    .put("ok", true)
                    .put("endpoint", ep.toMaskedJson())
                    .put("quota", runtime.cfg.getActiveQuotaTelemetryJson(runtime.cfg.getCurrentlyActiveEndpoint()))
            }
            "model.save" -> {
                val role = p.optString("role", "primary")
                val baseUrl = p.optString("baseUrl").trim()
                val model = p.optString("model").trim()
                val apiKey = if (p.has("apiKey")) p.optString("apiKey").trim() else ""
                val providerId = com.codeplant.portal.engine.ModelEndpoint.inferProviderId(baseUrl)
                val existing = runtime.cfg.getEndpoint(role)
                val vaultKey = runtime.cfg.getSavedKeyForProvider(providerId)
                val effectiveKey = if (apiKey.contains("...") || apiKey.contains("***")) existing.apiKey.ifBlank { vaultKey } else apiKey

                when {
                    baseUrl.isBlank() -> JSONObject()
                        .put("ok", false)
                        .put("reason", "Base URL 不能为空")
                        .put("suggestion", "请点击上方「切换」按钮选择一个模型（会自动填充 Base URL 和模型名），或手动填入 https:// 开头的接口地址。")
                    !baseUrl.startsWith("http://") && !baseUrl.startsWith("https://") -> JSONObject()
                        .put("ok", false)
                        .put("reason", "Base URL 格式不正确（缺少 https:// 前缀）")
                        .put("suggestion", "请检查地址是否完整，例如 https://open.bigmodel.cn/api/paas/v4 或 https://api.deepseek.com/v1。")
                    model.isBlank() -> JSONObject()
                        .put("ok", false)
                        .put("reason", "模型 ID 不能为空")
                        .put("suggestion", "点击上方「切换」下拉列表点选任意模型，下方模型名会自动填入。")
                    effectiveKey.isBlank() -> JSONObject()
                        .put("ok", false)
                        .put("reason", "尚未填写 API Key")
                        .put("suggestion", "请先粘贴对应服务商的 API Key，保存后该平台 Key 会持久加密留存，后续切换模型与版本升级都不会抹除。")
                    else -> {
                        runtime.cfg.saveEndpoint(
                            role = role,
                            name = p.optString("name").ifBlank { null },
                            baseUrl = baseUrl,
                            apiKey = apiKey,
                            model = model,
                            supportsImages = if (p.has("supportsImages")) p.optBoolean("supportsImages") else null,
                        )
                        JSONObject()
                            .put("ok", true)
                            .put("quota", runtime.cfg.getActiveQuotaTelemetryJson(runtime.cfg.getCurrentlyActiveEndpoint()))
                            .put("message", "配置已持久保存（$model），后续升级不会清空；建议点击「测试连通」加入智能优先队列。")
                    }
                }
            }
            "model.test" -> runtime.llm.testEndpoint(p.optString("role", "primary"))
            "model.probeQuota" -> runtime.llm.probeLiveQuota(p.optString("role", "active"))
            "model.setQuotaConfig" -> {
                val role = p.optString("role", "active")
                val ep = if (role == "active") runtime.cfg.getCurrentlyActiveEndpoint() else runtime.cfg.getEndpoint(role)
                val qt = p.optLong("quotaTotal", 0L).takeIf { it > 0L }
                runtime.cfg.setCustomModelQuota(ep.providerId, ep.model, qt, null)
                JSONObject().put("ok", true).put("quota", runtime.cfg.getActiveQuotaTelemetryJson(ep))
            }
            "model.resetQuota" -> {
                val role = p.optString("role", "active")
                val ep = if (role == "active") runtime.cfg.getCurrentlyActiveEndpoint() else runtime.cfg.getEndpoint(role)
                runtime.cfg.resetModelUsage(ep.providerId, ep.model, false)
                JSONObject().put("ok", true).put("quota", runtime.cfg.getActiveQuotaTelemetryJson(ep))
            }
            "a11y.swipe" -> runtime.executeDirectSwipe(p)

            // MISC -> toolbox (v1.7.0)
            "toolbox.sttStart" -> {
                runOnUiThread { startLiveSpeechRecognition() }
                JSONObject().put("ok", true)
            }
            "toolbox.sttStop" -> {
                runOnUiThread { stopLiveSpeechRecognition() }
                JSONObject().put("ok", true)
            }
            "toolbox.pickAudio" -> {
                runOnUiThread { runCatching { toolboxPickAudioLauncher.launch(arrayOf("audio/*")) } }
                JSONObject().put("ok", true)
            }
            "toolbox.transcribeAudio" -> {
                val path = p.optString("path").trim()
                val f = resolvePickedToolboxFile(path)
                    ?: return JSONObject().put("ok", false).put("error", "请先选择音频文件（mp3/wav/m4a/ogg）")
                runtime.llm.transcribeAudioFile(f)
            }
            "toolbox.pickImages" -> {
                runOnUiThread { runCatching { toolboxPickImagesLauncher.launch(arrayOf("image/*")) } }
                JSONObject().put("ok", true)
            }
            "toolbox.ocrFile" -> {
                val f = resolvePickedToolboxFile(p.optString("path").trim())
                    ?: return JSONObject().put("ok", false).put("error", "请先选择图片文件")
                runtime.toolbox.ocrImageFile(f, p.optString("engine", "offline"))
            }
            "toolbox.ocrUrl" -> runtime.toolbox.ocrImageUrl(
                imageUrl = p.optString("url"),
                engine = p.optString("engine", "offline"),
            )
            "toolbox.translate" -> runtime.toolbox.translateText(
                text = p.optString("text"),
                targetLang = p.optString("targetLang", "zh"),
                sourceLang = p.optString("sourceLang", "auto"),
                preferLlm = p.optBoolean("preferLlm", true),
            )
            "toolbox.pickDoc" -> {
                runOnUiThread {
                    runCatching {
                        toolboxPickDocLauncher.launch(
                            arrayOf(
                                "application/pdf",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "text/*",
                                "*/*",
                            ),
                        )
                    }
                }
                JSONObject().put("ok", true)
            }
            "toolbox.convertDoc" -> {
                val path = p.optString("path").trim()
                val f = if (path.isNotBlank()) resolvePickedToolboxFile(path) else null
                runtime.toolbox.convertDocument(
                    inputFile = f,
                    rawText = p.optString("rawText"),
                    sourceFormat = p.optString("sourceFormat", "md"),
                    targetFormat = p.optString("targetFormat", "pdf"),
                    baseName = p.optString("baseName"),
                )
            }
            "toolbox.imagesToGif" -> {
                val pathsArr = p.optJSONArray("paths") ?: JSONArray()
                val files = (0 until pathsArr.length()).mapNotNull { resolvePickedToolboxFile(pathsArr.optString(it)) }
                runtime.toolbox.imagesToGif(
                    imageFiles = files,
                    delayMs = p.optInt("delayMs", 550),
                    maxEdge = p.optInt("maxEdge", 640),
                    baseName = p.optString("baseName", "toolbox_gif"),
                )
            }
            "toolbox.imagesToPdf" -> {
                val pathsArr = p.optJSONArray("paths") ?: JSONArray()
                val files = (0 until pathsArr.length()).mapNotNull { resolvePickedToolboxFile(pathsArr.optString(it)) }
                runtime.toolbox.imagesToPdf(
                    imageFiles = files,
                    pageMode = p.optString("pageMode", "a4"),
                    baseName = p.optString("baseName", "toolbox_pdf"),
                )
            }
            "toolbox.parseArticle" -> runtime.toolbox.parseArticleUrl(
                url = p.optString("url"),
                withAiSummary = p.optBoolean("withAiSummary", false),
            )
            "toolbox.openBrowserExtract" -> {
                val targetUrl = p.optString("url").trim().ifBlank { "https://cn.bing.com" }
                val withAi = p.optBoolean("withAiSummary", false)
                runOnUiThread { openInAppBingBrowser(targetUrl, extractWithAi = withAi, showExtractHint = true) }
                JSONObject().put("ok", true)
            }
            "toolbox.saveMarkdown" -> runtime.toolbox.saveRawMarkdownFile(
                markdown = p.optString("markdown"),
                baseName = p.optString("baseName", "article"),
                exportToDownloads = p.optBoolean("exportToDownloads", true),
            )
            "toolbox.aiProcess" -> runtime.toolbox.aiProcessText(
                text = p.optString("text"),
                mode = p.optString("mode", "summary"),
                customPrompt = p.optString("customPrompt"),
            )
            "toolbox.listOutputs" -> JSONObject().put("ok", true).put("files", runtime.toolbox.listOutputFiles())
            "toolbox.deleteOutput" -> JSONObject().put("ok", runtime.toolbox.deleteOutputFile(p.optString("fileName")))
            "toolbox.exportDownload" -> runtime.toolbox.exportToDownloads(p.optString("fileName"))
            "toolbox.openFile" -> openOrShareToolboxFile(p.optString("fileName"), shareMode = false)
            "toolbox.shareFile" -> openOrShareToolboxFile(p.optString("fileName"), shareMode = true)
            "knowledge.get" -> JSONObject()
                .put("ok", true)
                .put("updates", runtime.knowledge.getUpdatesForModel(p.optString("providerId"), p.optString("modelId")))
            "knowledge.sync" -> runtime.knowledge.syncOfficialUpdate(p.optString("providerId"), p.optString("modelId"))

            // Visualization, Mi Health, WeChat Contacts & Desktop Tidy Preview
            "viz.dashboard" -> runtime.analytics.buildDashboardJson()
            "health.save" -> {
                val id = runtime.db.saveHealthLog(
                    logDate = p.optString("logDate"),
                    sleepMin = p.optInt("sleepMin", 0),
                    deepMin = p.optInt("deepMin", 0),
                    lightMin = p.optInt("lightMin", 0),
                    remMin = p.optInt("remMin", 0),
                    awakeMin = p.optInt("awakeMin", 0),
                    workoutType = p.optString("workoutType"),
                    workoutMin = p.optInt("workoutMin", 0),
                    aerobicMin = p.optInt("aerobicMin", 0),
                    anaerobicMin = p.optInt("anaerobicMin", 0),
                    avgHr = p.optInt("avgHr", 0),
                    maxHr = p.optInt("maxHr", 0),
                    planNote = p.optString("planNote"),
                    source = "manual_or_band",
                )
                JSONObject().put("ok", id > 0).put("id", id)
            }
            "health.syncMiHealth" -> runtime.syncMiHealthFromApp()

            // QQ Auto-Reply Bot, File Auto-Capture, One-Tap Jump & Dual-Channel Forwarding (v1.6.0)
            "qq.config.save" -> {
                if (p.has("botEnabled")) runtime.cfg.qqBotEnabled = p.optBoolean("botEnabled", false)
                if (p.has("botMode")) runtime.cfg.qqBotMode = p.optString("botMode", "semi")
                if (p.has("llmReplyEnabled")) runtime.cfg.qqLlmReplyEnabled = p.optBoolean("llmReplyEnabled", true)
                if (p.has("whitelist")) runtime.cfg.qqReplyWhitelist = p.optString("whitelist")
                if (p.has("onlyMentionInGroup")) runtime.cfg.qqOnlyMentionInGroup = p.optBoolean("onlyMentionInGroup", true)
                if (p.has("cooldownSec")) runtime.cfg.qqCooldownSec = p.optInt("cooldownSec", 30)
                if (p.has("a11yFallbackEnabled")) runtime.cfg.qqA11yFallbackEnabled = p.optBoolean("a11yFallbackEnabled", false)
                if (p.has("selfAliases")) runtime.cfg.qqSelfAliases = p.optString("selfAliases")
                if (p.has("pcUploadUrl")) runtime.cfg.qqPcUploadUrl = p.optString("pcUploadUrl")
                if (p.has("pcUploadToken")) runtime.cfg.qqPcUploadToken = p.optString("pcUploadToken")
                if (p.has("selfGroups")) runtime.cfg.qqSelfGroups = p.optString("selfGroups")
                if (p.has("autoForwardPc")) runtime.cfg.qqAutoForwardPc = p.optBoolean("autoForwardPc", false)
                JSONObject().put("ok", true).put("qqConfig", runtime.qq.getConfigSnapshotJson())
            }
            "qq.reply" -> runtime.qq.sendManualReply(
                chatName = p.optString("target"),
                message = p.optString("message"),
                forceShare = p.optBoolean("forceShare", false),
            )
            "qq.rule.add" -> runtime.db.addQqReplyRule(
                keyword = p.optString("keyword"),
                replyText = p.optString("replyText"),
                scope = p.optString("scope", "all"),
            )
            "qq.rule.toggle" -> JSONObject().put("ok", runtime.db.toggleQqReplyRule(p.optLong("id"), p.optBoolean("enabled", true)))
            "qq.rule.delete" -> JSONObject().put("ok", runtime.db.deleteQqReplyRule(p.optLong("id")))
            "qq.contact.save" -> runtime.db.upsertQqContact(
                chatName = p.optString("chatName"),
                qqUin = p.optString("qqUin"),
                isGroup = p.optBoolean("isGroup", false),
                isSelfGroup = p.optBoolean("isSelfGroup", false),
                whitelistReply = p.optBoolean("whitelistReply", false),
                autoForwardTarget = p.optBoolean("autoForwardTarget", false),
                notes = p.optString("notes"),
            )
            "qq.contact.delete" -> JSONObject().put("ok", runtime.db.deleteQqContact(p.optLong("id")))
            "qq.files.scan" -> runtime.qq.scanLocalQqFiles(autoForwardIfEnabled = p.optBoolean("autoForwardPc", false))
            "qq.files.pickSafDir" -> {
                runOnUiThread {
                    runCatching { qqSafPicker.launch(null) }
                }
                JSONObject().put("ok", true).put("message", "请在弹出的系统文件选择器中选中 QQ 文件目录并点击「使用此文件夹」")
            }
            "qq.files.jump" -> runtime.qq.jumpToSourceChat(
                fileId = p.optLong("id", 0L),
                chatNameParam = p.optString("chatName"),
                jumpKeyParam = p.optString("jumpKey"),
            )
            "qq.files.open" -> runtime.qq.openLocalFile(p.optLong("id"))
            "qq.files.delete" -> JSONObject().put("ok", runtime.db.deleteQqFile(p.optLong("id")))
            "qq.files.forwardPc" -> {
                val ids = mutableListOf<Long>()
                val arr = p.optJSONArray("ids")
                if (arr != null) for (i in 0 until arr.length()) ids.add(arr.optLong(i))
                if (ids.isEmpty() && p.optLong("id", 0L) > 0L) ids.add(p.optLong("id"))
                runtime.qq.forwardFilesToPc(ids, channel = p.optString("channel", "both"))
            }
            "qq.files.forwardGroups" -> {
                val ids = mutableListOf<Long>()
                val arr = p.optJSONArray("ids")
                if (arr != null) for (i in 0 until arr.length()) ids.add(arr.optLong(i))
                if (ids.isEmpty() && p.optLong("id", 0L) > 0L) ids.add(p.optLong("id"))
                val gList = com.codeplant.portal.qq.QqParser.parseListCsv(p.optString("groups"))
                runtime.qq.forwardFilesToGroups(ids, gList, mode = p.optString("mode", "share"))
            }
            "qq.files.report" -> runtime.qq.saveReportToKnowledgeBase()

            "voice.config.save" -> {
                if (p.has("preset")) runtime.cfg.voicePreset = p.optString("preset")
                if (p.has("cloneUrl")) runtime.cfg.voiceCloneUrl = p.optString("cloneUrl")
                if (p.has("cloneKey")) runtime.cfg.voiceCloneKey = p.optString("cloneKey")
                if (p.has("cloneVoiceId")) runtime.cfg.voiceCloneVoiceId = p.optString("cloneVoiceId")
                if (p.has("ownerStyle")) runtime.cfg.ownerSpeakingStyle = p.optString("ownerStyle")
                JSONObject().put("ok", true)
            }
            "desktop.preview" -> runtime.previewDesktopTidyPlan()
            "perm.usageStats" -> {
                runOnUiThread { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                JSONObject().put("ok", true)
            }

            // In-App Update (Fixed-Signature Release APK + Persistent Web Hot-Update)
            "update.check" -> runtime.updater.checkForUpdate()
            "update.download" -> {
                val res = runtime.updater.downloadUpdate { pct, read, total, stage ->
                    pushEventToWeb(
                        "update_progress",
                        JSONObject()
                            .put("percent", pct)
                            .put("downloadedBytes", read)
                            .put("totalBytes", total)
                            .put("stage", stage),
                    )
                }
                if (res.optBoolean("ok")) {
                    pushEventToWeb("update_ready", res)
                }
                res
            }
            "update.apply" -> {
                runtime.updater.applyPendingUpdate(this) { nextUrl ->
                    runOnUiThread {
                        webView.clearCache(true)
                        webView.loadUrl(nextUrl)
                    }
                }
            }
            "update.dismissNotes" -> {
                runtime.updater.clearJustUpdatedBanner()
                JSONObject().put("ok", true)
            }
            "focus.record" -> {
                val mins = p.optInt("minutes", 25)
                val stats = runtime.cfg.recordFocusSprint(mins)
                JSONObject()
                    .put("ok", true)
                    .put("focusMinutes", stats.totalMinutes)
                    .put("focusSessions", stats.totalSessions)
                    .put("todayFocusMinutes", stats.todayMinutes)
                    .put("growth", runtime.getGrowthSnapshotJson())
            }
            "perm.installPackages" -> {
                runOnUiThread {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                                data = Uri.parse("package:$packageName")
                            },
                        )
                    } else {
                        openAppDetails()
                    }
                }
                JSONObject().put("ok", true)
            }
            "config.save" -> {
                if (p.has("confirmMode")) runtime.cfg.confirmMode = p.optString("confirmMode")
                if (p.has("cacheTier")) runtime.cfg.cacheTier = p.optString("cacheTier")
                if (p.has("cacheMinPrefixTokens")) runtime.cfg.cacheMinPrefixTokens = p.optInt("cacheMinPrefixTokens")
                if (p.has("preferencesMd")) runtime.cfg.preferencesMd = p.optString("preferencesMd")
                if (p.has("desktopTidyPlan")) runtime.cfg.desktopTidyPlan = p.optString("desktopTidyPlan")
                JSONObject().put("ok", true)
            }
            "apps.list" -> JSONObject().put("apps", runtime.listInstalledApps())
            "logs.clear" -> {
                runtime.db.clearRunLogs()
                JSONObject().put("ok", true)
            }
            "clipboard.copy" -> {
                runOnUiThread {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("codeplant", p.optString("text")))
                }
                JSONObject().put("ok", true)
            }

            // Native Android Permission Intents
            "perm.notifications" -> {
                runOnUiThread {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
                    } else {
                        openAppDetails()
                    }
                }
                JSONObject().put("ok", true)
            }
            "perm.appDetails" -> {
                runOnUiThread { openAppDetails() }
                JSONObject().put("ok", true)
            }
            "perm.accessibility" -> {
                runOnUiThread { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                JSONObject().put("ok", true)
            }
            "perm.notificationListener" -> {
                runOnUiThread { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                JSONObject().put("ok", true)
            }
            "perm.battery" -> {
                runOnUiThread {
                    val pm = getSystemService(POWER_SERVICE) as PowerManager
                    if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                        startActivity(
                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:$packageName")
                            },
                        )
                    } else {
                        openAppDetails()
                    }
                }
                JSONObject().put("ok", true)
            }
            else -> throw IllegalArgumentException("未知原生指令：$action")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openInAppBingBrowser(
        initialUrl: String,
        extractWithAi: Boolean = false,
        showExtractHint: Boolean = false,
    ) {
        val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0C10"))
        }

        val dp = resources.displayMetrics.density
        val toolbar = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
            setBackgroundColor(Color.parseColor("#13161D"))
        }

        fun mkBtn(txt: String, bgHex: String = "#1B1F29", onClick: () -> Unit): android.widget.Button = android.widget.Button(this).apply {
            text = txt
            setTextColor(Color.parseColor("#F3F1EC"))
            textSize = 12.5f
            setBackgroundColor(Color.parseColor(bgHex))
            setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
            minimumWidth = 0
            minWidth = (32 * dp).toInt()
            minimumHeight = 0
            minHeight = (34 * dp).toInt()
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                (34 * dp).toInt(),
            ).apply { marginEnd = (5 * dp).toInt() }
            setOnClickListener { onClick() }
        }

        val urlInput = android.widget.EditText(this).apply {
            setText(initialUrl.ifBlank { "https://cn.bing.com" })
            setTextColor(Color.parseColor("#F3F1EC"))
            setHintTextColor(Color.parseColor("#8C95A6"))
            hint = "输入网址或必应关键词..."
            textSize = 12.5f
            isSingleLine = true
            setBackgroundColor(Color.parseColor("#0B0C10"))
            setPadding((9 * dp).toInt(), (4 * dp).toInt(), (9 * dp).toInt(), (4 * dp).toInt())
            layoutParams = android.widget.LinearLayout.LayoutParams(0, (34 * dp).toInt(), 1f).apply {
                marginEnd = (5 * dp).toInt()
            }
        }

        val browserWeb = WebView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            runCatching {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(this, true)
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!url.isNullOrBlank()) urlInput.setText(url)
                }
            }
        }

        fun navigateRaw(raw: String) {
            val q = raw.trim()
            val target = when {
                q.isBlank() -> "https://cn.bing.com"
                q.startsWith("http://") || q.startsWith("https://") -> q
                q.contains(".") && !q.contains(" ") -> "https://$q"
                else -> "https://cn.bing.com/search?q=${Uri.encode(q)}"
            }
            browserWeb.loadUrl(target)
        }

        urlInput.setOnEditorActionListener { _, _, _ ->
            navigateRaw(urlInput.text.toString())
            true
        }

        toolbar.addView(mkBtn("←") { if (browserWeb.canGoBack()) browserWeb.goBack() })
        toolbar.addView(mkBtn("↻") { browserWeb.reload() })
        toolbar.addView(urlInput)
        toolbar.addView(mkBtn("查") { navigateRaw(urlInput.text.toString()) })
        toolbar.addView(mkBtn("📥 提取", "#FF5A26") {
            val curUrl = browserWeb.url ?: urlInput.text.toString()
            android.widget.Toast.makeText(this, "⏳ 正在提取当前页面全部正文/图文/链接...", android.widget.Toast.LENGTH_SHORT).show()
            browserWeb.evaluateJavascript("(function(){return document.documentElement?document.documentElement.outerHTML:'';})()") { raw ->
                val html = runCatching { JSONTokener(raw ?: "\"\"").nextValue() as? String }.getOrNull().orEmpty()
                uiScope.launch(Dispatchers.IO) {
                    val res = runtime.toolbox.parseArticleHtml(html, curUrl, withAiSummary = extractWithAi)
                    runOnUiThread {
                        runCatching { browserWeb.destroy() }
                        dialog.dismiss()
                    }
                    pushEventToWeb("toolbox_article_extracted", res)
                    pushEventToWeb("status_changed", JSONObject().put("refresh", "toolbox"))
                }
            }
        })
        toolbar.addView(mkBtn("⭐") {
            val curUrl = browserWeb.url ?: urlInput.text.toString()
            val curTitle = browserWeb.title?.take(20)?.ifBlank { "必应收藏" } ?: "必应收藏"
            runtime.db.saveInfoSource(title = curTitle, icon = "🔖", url = curUrl, category = "必应收藏", note = "内置浏览器收藏")
            pushEventToWeb("status_changed", JSONObject().put("source", "info_source"))
            android.widget.Toast.makeText(this, "已收藏到「信息源」：$curTitle", android.widget.Toast.LENGTH_SHORT).show()
        })
        toolbar.addView(mkBtn("✕") {
            browserWeb.destroy()
            dialog.dismiss()
        })

        root.addView(toolbar)
        if (showExtractHint) {
            val tipBar = android.widget.TextView(this).apply {
                text = "💡 页面加载正文后（若遇登录/人机验证请先亲自完成），点上方橙色「📥 提取」即可梳理全文并存为 .md"
                setTextColor(Color.parseColor("#8CD4FF"))
                setBackgroundColor(Color.parseColor("#111927"))
                textSize = 11.5f
                setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            }
            root.addView(tipBar)
        }
        root.addView(browserWeb)
        dialog.setContentView(root)
        dialog.setOnCancelListener { runCatching { browserWeb.destroy() } }
        dialog.show()
        navigateRaw(initialUrl)
    }

    private fun copyUriToToolboxPick(uri: Uri, fallbackPrefix: String): File? = runCatching {
        var displayName = ""
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) displayName = c.getString(0).orEmpty()
        }
        val cleanName = displayName.replace(Regex("[^a-zA-Z0-9.\\u4e00-\\u9fa5_-]+"), "_").ifBlank { fallbackPrefix }
        val dst = File(runtime.toolbox.pickCacheDir, "${System.currentTimeMillis()}_$cleanName")
        contentResolver.openInputStream(uri)?.use { ins ->
            FileOutputStream(dst).use { out -> ins.copyTo(out) }
        } ?: return@runCatching null
        dst
    }.getOrNull()

    private fun resolvePickedToolboxFile(path: String): File? {
        if (path.isBlank()) return null
        val f = File(path)
        val pickCanon = runtime.toolbox.pickCacheDir.canonicalPath
        val outCanon = runtime.toolbox.outputDir.canonicalPath
        val fCanon = runCatching { f.canonicalPath }.getOrNull() ?: return null
        return if (f.exists() && (fCanon.startsWith(pickCanon) || fCanon.startsWith(outCanon))) f else null
    }

    private fun openOrShareToolboxFile(fileName: String, shareMode: Boolean): JSONObject {
        val f = runtime.toolbox.resolveOutputFile(fileName)
            ?: return JSONObject().put("ok", false).put("error", "未找到文件：$fileName")
        val mime = when (f.extension.lowercase()) {
            "pdf" -> "application/pdf"
            "gif" -> "image/gif"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "csv" -> "text/csv"
            else -> "text/plain"
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", f)
            runOnUiThread {
                val intent = if (shareMode) {
                    Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                } else {
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, mime)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                startActivity(if (shareMode) Intent.createChooser(intent, "分享：${f.name}") else intent)
            }
            JSONObject().put("ok", true)
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("error", "无法打开或分享文件：${e.message}")
        }
    }

    private fun startLiveSpeechRecognition() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingSttStartAfterPerm = true
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            pushEventToWeb("toolbox_stt", JSONObject().put("state", "perm").put("text", ""))
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            launchSpeechIntentFallback()
            return
        }
        runCatching {
            speechRecognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = sr
            sr.setRecognitionListener(
                object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        pushEventToWeb("toolbox_stt", JSONObject().put("state", "listening"))
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {
                        val txt = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        if (txt.isNotBlank()) {
                            pushEventToWeb("toolbox_stt", JSONObject().put("state", "partial").put("text", txt))
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        val txt = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        pushEventToWeb("toolbox_stt", JSONObject().put("state", "final").put("text", txt))
                    }
                    override fun onError(error: Int) {
                        val msg = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH -> "未听清语音，请靠近麦克风重试"
                            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "系统语音服务网络超时（小米手机可在设置开启离线语音包或导入音频转写）"
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "缺少录音权限"
                            else -> "系统语音识别错误码 $error（已尝试切换系统听写弹窗或改用音频文件转写）"
                        }
                        pushEventToWeb("toolbox_stt", JSONObject().put("state", "error").put("error", msg))
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                },
            )
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            sr.startListening(intent)
        }.onFailure {
            launchSpeechIntentFallback()
        }
    }

    private fun stopLiveSpeechRecognition() {
        runCatching { speechRecognizer?.stopListening() }
        pushEventToWeb("toolbox_stt", JSONObject().put("state", "stopped"))
    }

    private fun launchSpeechIntentFallback() {
        runCatching {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "请开始说话...")
            }
            speechIntentLauncher.launch(intent)
        }.onFailure {
            pushEventToWeb(
                "toolbox_stt",
                JSONObject().put("state", "error").put("error", "当前设备未安装系统语音识别服务，请使用「导入音频文件(大模型ASR)」转写"),
            )
        }
    }

    private fun openAppDetails() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            },
        )
    }
}
