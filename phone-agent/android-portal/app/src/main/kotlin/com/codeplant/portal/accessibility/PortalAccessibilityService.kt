package com.codeplant.portal.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class PrunedUiNode(
    val index: Int,
    val text: String,
    val desc: String,
    val resourceId: String,
    val className: String,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val bounds: Rect,
) {
    fun centerX(): Int = bounds.centerX()
    fun centerY(): Int = bounds.centerY()

    fun toJson(): JSONObject = JSONObject().apply {
        put("index", index)
        put("text", text)
        put("desc", desc)
        put("resourceId", resourceId)
        put("className", className)
        put("clickable", clickable)
        put("editable", editable)
        put("scrollable", scrollable)
        put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
        put("center", JSONArray(listOf(centerX(), centerY())))
    }

    fun formatLine(): String {
        val flags = buildList {
            if (clickable) add("click")
            if (editable) add("edit")
            if (scrollable) add("scroll")
        }.joinToString(",")
        val shortClass = className.substringAfterLast('.')
        val label = listOfNotNull(
            text.takeIf { it.isNotBlank() },
            desc.takeIf { it.isNotBlank() && it != text }?.let { "($it)" },
        ).joinToString(" ").ifBlank {
            resourceId.substringAfterLast('/').ifBlank { shortClass }
        }
        return "[$index] $label {$flags} @(${centerX()},${centerY()})"
    }
}

data class MacroResult(
    val ok: Boolean,
    val message: String,
    val steps: List<String>,
    val elapsedMs: Long,
)

class PortalAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.packageName?.toString()?.takeIf { it.isNotBlank() }?.let {
            if (it != "com.android.systemui") {
                lastForegroundPackage = it
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun screenDims(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    private fun collectCandidateRoots(preferPackage: String? = null): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenHashes = HashSet<Int>()

        fun addRoot(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val key = System.identityHashCode(node)
            if (seenHashes.add(key)) roots.add(node)
        }

        val winList = runCatching { windows }.getOrNull().orEmpty()
        val appWindows = winList
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { w ->
                var score = 0
                if (w.isActive) score += 10
                if (w.isFocused) score += 8
                val pkg = runCatching { w.root?.packageName?.toString() }.getOrNull().orEmpty()
                if (!preferPackage.isNullOrBlank() && pkg == preferPackage) score += 20
                if (pkg.isNotEmpty() && pkg == lastForegroundPackage) score += 6
                if (pkg == "com.tencent.mm") score += 4
                score
            }

        for (w in appWindows) {
            runCatching { addRoot(w.root) }
        }
        for (w in winList.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) {
            runCatching { addRoot(w.root) }
        }
        if (roots.isEmpty()) {
            runCatching { addRoot(rootInActiveWindow) }
        }
        return roots
    }

    private fun recycleAll(nodes: Collection<AccessibilityNodeInfo>) {
        for (n in nodes) {
            @Suppress("DEPRECATION")
            runCatching { n.recycle() }
        }
    }

    fun currentPackageName(): String {
        val winList = runCatching { windows }.getOrNull().orEmpty()
        val activeAppPkg = winList
            .firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused) }
            ?.let { runCatching { it.root?.packageName?.toString() }.getOrNull() }
            ?.takeIf { it.isNotBlank() && it != "com.android.systemui" }
        if (!activeAppPkg.isNullOrBlank()) return activeAppPkg

        val rootPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        return rootPkg?.takeIf { it.isNotBlank() && it != "com.android.systemui" } ?: lastForegroundPackage
    }

    @Volatile
    var lastNodes: List<PrunedUiNode> = emptyList()
        private set

    fun capturePrunedTree(screenWidth: Int, screenHeight: Int): Pair<List<PrunedUiNode>, String> {
        val roots = collectCandidateRoots()
        if (roots.isEmpty()) {
            return emptyList<PrunedUiNode>() to "(无法读取当前窗口节点，请附带 screenshot 视觉识屏)"
        }

        val out = mutableListOf<PrunedUiNode>()
        val visited = IntArray(1) { 0 }
        val deadlineMs = System.currentTimeMillis() + 1_200L
        val dedup = HashSet<String>()

        try {
            for (root in roots) {
                if (out.size >= 140 || visited[0] >= 1_200 || System.currentTimeMillis() > deadlineMs) break
                collectNodes(root, screenWidth, screenHeight, out, 0, visited, deadlineMs, dedup)
            }
        } finally {
            recycleAll(roots)
        }

        lastNodes = out.toList()
        val formatted = if (out.isEmpty()) {
            "(当前界面无障碍树为空，疑似自绘页面，已建议启用视觉识屏)"
        } else {
            out.joinToString("\n") { it.formatLine() }
        }
        return out to formatted
    }

    fun findCachedNode(index: Int): PrunedUiNode? = lastNodes.firstOrNull { it.index == index }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        w: Int,
        h: Int,
        out: MutableList<PrunedUiNode>,
        depth: Int,
        visited: IntArray,
        deadlineMs: Long,
        dedup: HashSet<String>,
    ) {
        if (node == null || depth > 24 || out.size >= 140) return
        if (visited[0]++ >= 1_200 || System.currentTimeMillis() > deadlineMs) return

        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }

        // Prune completely offscreen subtrees (CRITICAL for WeChat ViewPager holding 4 tabs simultaneously!)
        if (depth >= 2 && rect.width() > 0 && rect.height() > 0 &&
            (rect.right <= 0 || rect.left >= w || rect.bottom <= 0 || rect.top >= h)
        ) {
            return
        }

        val inBounds = rect.width() > 2 && rect.height() > 2 &&
            rect.right > 0 && rect.bottom > 0 && rect.left < w && rect.top < h

        val text = node.text?.toString()?.trim().orEmpty().take(80)
        val desc = node.contentDescription?.toString()?.trim().orEmpty().take(80)
        val resId = node.viewIdResourceName.orEmpty()
        val cls = node.className?.toString().orEmpty()
        val isEdit = node.isEditable || cls.endsWith("EditText")
        val meaningful = node.isClickable || isEdit || node.isScrollable || text.isNotEmpty() || desc.isNotEmpty()

        if (inBounds && meaningful && (node.isVisibleToUser || text.isNotEmpty() || desc.isNotEmpty() || isEdit)) {
            val sig = "$text|$desc|${rect.centerX() / 8},${rect.centerY() / 8}|${node.isClickable}|$isEdit"
            if (dedup.add(sig)) {
                out.add(
                    PrunedUiNode(
                        index = out.size + 1,
                        text = text,
                        desc = desc,
                        resourceId = resId,
                        className = cls,
                        clickable = node.isClickable,
                        editable = isEdit,
                        scrollable = node.isScrollable,
                        bounds = rect,
                    ),
                )
            }
        }

        val count = node.childCount.coerceAtMost(60)
        for (i in 0 until count) {
            if (out.size >= 140 || visited[0] >= 1_200 || System.currentTimeMillis() > deadlineMs) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectNodes(child, w, h, out, depth + 1, visited, deadlineMs, dedup)
            @Suppress("DEPRECATION")
            runCatching { child.recycle() }
        }
    }

    // ==================== Native Human-Speed Search & Click Primitives ====================

    private fun isOnScreen(rect: Rect, w: Int, h: Int): Boolean {
        return rect.width() > 4 && rect.height() > 4 &&
            rect.centerX() in 1 until w && rect.centerY() in 1 until h
    }

    private fun findMatchingNode(
        query: String,
        exact: Boolean = false,
        exclude: String = "",
        minY: Int = 0,
        maxY: Int = Int.MAX_VALUE,
        maxX: Int = Int.MAX_VALUE,
        skipEditText: Boolean = false,
        preferPackage: String? = null,
    ): Pair<AccessibilityNodeInfo, Rect>? {
        val (w, h) = screenDims()
        val qLower = query.trim().lowercase()
        val exLower = exclude.trim().lowercase()
        if (qLower.isEmpty()) return null

        val roots = collectCandidateRoots(preferPackage)
        try {
            // Pass 1: Android native C++ Binder search (fast ~5ms, bypasses BFS limits!)
            for (root in roots) {
                val hits = runCatching { root.findAccessibilityNodeInfosByText(query) }.getOrNull().orEmpty()
                for (n in hits) {
                    val rect = Rect()
                    runCatching { n.getBoundsInScreen(rect) }
                    if (!isOnScreen(rect, w, h)) continue
                    if (rect.centerY() < minY || rect.centerY() > maxY || rect.centerX() > maxX) continue
                    val cls = n.className?.toString().orEmpty()
                    if (skipEditText && (n.isEditable || cls.endsWith("EditText"))) continue
                    val t = n.text?.toString()?.trim().orEmpty()
                    val d = n.contentDescription?.toString()?.trim().orEmpty()
                    val combined = "$t $d".lowercase()
                    if (exLower.isNotEmpty() && combined.contains(exLower)) continue
                    val matched = if (exact) {
                        t.equals(query, true) || d.equals(query, true)
                    } else {
                        t.lowercase().contains(qLower) || d.lowercase().contains(qLower)
                    }
                    if (matched) return n to rect
                }
            }

            // Pass 2: On-screen pruned DFS fallback (catches contentDescription-only icons like WeChat "搜索")
            val deadline = System.currentTimeMillis() + 500L
            val visited = IntArray(1) { 0 }
            fun dfs(node: AccessibilityNodeInfo?, depth: Int): Pair<AccessibilityNodeInfo, Rect>? {
                if (node == null || depth > 24 || visited[0]++ > 1_200 || System.currentTimeMillis() > deadline) return null
                val rect = Rect()
                runCatching { node.getBoundsInScreen(rect) }
                if (depth >= 2 && rect.width() > 0 && rect.height() > 0 &&
                    (rect.right <= 0 || rect.left >= w || rect.bottom <= 0 || rect.top >= h)
                ) {
                    return null
                }
                if (isOnScreen(rect, w, h) && rect.centerY() in minY..maxY && rect.centerX() <= maxX) {
                    val cls = node.className?.toString().orEmpty()
                    val isEdit = node.isEditable || cls.endsWith("EditText")
                    if (!skipEditText || !isEdit) {
                        val t = node.text?.toString()?.trim().orEmpty()
                        val d = node.contentDescription?.toString()?.trim().orEmpty()
                        val combined = "$t $d".lowercase()
                        if (exLower.isEmpty() || !combined.contains(exLower)) {
                            val matched = if (exact) {
                                t.equals(query, true) || d.equals(query, true)
                            } else {
                                t.lowercase().contains(qLower) || d.lowercase().contains(qLower)
                            }
                            if (matched) return node to rect
                        }
                    }
                }
                for (i in 0 until node.childCount.coerceAtMost(50)) {
                    val c = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    val found = dfs(c, depth + 1)
                    if (found != null) return found
                }
                return null
            }

            for (root in roots) {
                val found = dfs(root, 0)
                if (found != null) return found
            }
            return null
        } finally {
            // Do not recycle matched node's root prematurely; let GC reclaim short-lived handles safely
        }
    }

    private fun findVisibleEditText(minY: Int = 0, preferPackage: String? = null): Pair<AccessibilityNodeInfo, Rect>? {
        val (w, h) = screenDims()
        val roots = collectCandidateRoots(preferPackage)
        val deadline = System.currentTimeMillis() + 500L
        val visited = IntArray(1) { 0 }

        fun dfs(node: AccessibilityNodeInfo?, depth: Int): Pair<AccessibilityNodeInfo, Rect>? {
            if (node == null || depth > 24 || visited[0]++ > 1_000 || System.currentTimeMillis() > deadline) return null
            val rect = Rect()
            runCatching { node.getBoundsInScreen(rect) }
            if (depth >= 2 && rect.width() > 0 && rect.height() > 0 &&
                (rect.right <= 0 || rect.left >= w || rect.bottom <= 0 || rect.top >= h)
            ) {
                return null
            }
            val cls = node.className?.toString().orEmpty()
            if ((node.isEditable || cls.endsWith("EditText")) && isOnScreen(rect, w, h) && rect.centerY() >= minY) {
                return node to rect
            }
            for (i in 0 until node.childCount.coerceAtMost(50)) {
                val c = runCatching { node.getChild(i) }.getOrNull() ?: continue
                val found = dfs(c, depth + 1)
                if (found != null) return found
            }
            return null
        }

        for (root in roots) {
            val found = dfs(root, 0)
            if (found != null) return found
        }
        return null
    }

    private suspend fun clickNodeSurgically(node: AccessibilityNodeInfo, rect: Rect): Boolean {
        // Walk up to 4 ancestors to trigger native ACTION_CLICK on clickable container (zero misclick!)
        var cur: AccessibilityNodeInfo? = node
        for (step in 0..4) {
            if (cur == null) break
            if (cur.isClickable) {
                if (runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    return true
                }
                break
            }
            cur = runCatching { cur.parent }.getOrNull()
        }
        // Fallback: tap exact center of this node's bounding box
        return tap(rect.centerX().toFloat(), rect.centerY().toFloat(), 55L)
    }

    private suspend fun writeToEditNode(node: AccessibilityNodeInfo, rect: Rect, text: String): Boolean {
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)) {
            return true
        }
        tap(rect.centerX().toFloat(), rect.centerY().toFloat(), 50L)
        delay(180L)
        if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)) {
            return true
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("codeplant", text))
        return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
    }

    suspend fun findAndTapByText(
        query: String,
        exclude: String = "",
        timeoutMs: Long = 2_500L,
        exact: Boolean = false,
    ): MacroResult {
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs.coerceIn(300L, 6_000L)
        while (System.currentTimeMillis() <= deadline) {
            val hit = findMatchingNode(query = query, exact = exact, exclude = exclude)
            if (hit != null) {
                val ok = clickNodeSurgically(hit.first, hit.second)
                val elapsed = System.currentTimeMillis() - started
                return MacroResult(
                    ok = ok,
                    message = if (ok) "已精准点击「$query」@(${hit.second.centerX()},${hit.second.centerY()}) (${elapsed}ms)" else "点击「$query」失败",
                    steps = listOf("match($query) -> click @(${hit.second.centerX()},${hit.second.centerY()})"),
                    elapsedMs = elapsed,
                )
            }
            delay(120L)
        }
        val elapsed = System.currentTimeMillis() - started
        return MacroResult(
            ok = false,
            message = "在 ${elapsed}ms 内未找到包含「$query」的可见控件",
            steps = listOf("timeout waiting for $query"),
            elapsedMs = elapsed,
        )
    }

    /**
     * Human-speed native WeChat message sender (~1.5s - 3.0s end-to-end, zero VLM guessing!).
     */
    suspend fun wechatSendMacro(
        contact: String,
        message: String,
        autoSend: Boolean,
        launchWeChat: () -> Boolean,
    ): MacroResult {
        val started = System.currentTimeMillis()
        val trace = mutableListOf<String>()
        val (w, h) = screenDims()
        val wechatPkg = "com.tencent.mm"

        // Step 1: Ensure WeChat is in foreground
        if (currentPackageName() != wechatPkg) {
            if (!launchWeChat()) {
                return MacroResult(false, "拉起微信失败，请检查「后台弹出界面：始终允许」权限", trace, System.currentTimeMillis() - started)
            }
            trace.add("拉起微信")
            val launchDeadline = System.currentTimeMillis() + 3_500L
            while (currentPackageName() != wechatPkg && System.currentTimeMillis() < launchDeadline) {
                delay(120L)
            }
            delay(280L)
        }

        // Step 2: Check if ALREADY inside chat with target contact
        suspend fun isInsideTargetChat(): Boolean {
            val headerHit = findMatchingNode(contact, minY = 0, maxY = 340, skipEditText = true, preferPackage = wechatPkg)
            if (headerHit == null) return false
            val hasInput = findVisibleEditText(minY = (h * 0.45f).toInt(), preferPackage = wechatPkg) != null ||
                findMatchingNode("按住 说话", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg) != null ||
                findMatchingNode("切换到键盘", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg) != null
            return hasInput
        }

        if (!isInsideTargetChat()) {
            // Step 3A: Fast-path — is target contact already visible in the chat list?
            var enteredChat = false
            val directRow = findMatchingNode(
                query = contact,
                minY = 230,
                maxY = h - 200,
                skipEditText = true,
                preferPackage = wechatPkg,
            )
            if (directRow != null) {
                clickNodeSurgically(directRow.first, directRow.second)
                trace.add("首页列表直点「$contact」@(${directRow.second.centerX()},${directRow.second.centerY()})")
                val waitChat = System.currentTimeMillis() + 1_800L
                while (System.currentTimeMillis() < waitChat) {
                    if (isInsideTargetChat()) {
                        enteredChat = true
                        break
                    }
                    delay(120L)
                }
            }

            // Step 3B: Otherwise use WeChat Search (strictly excluding "+" / "更多" button!)
            if (!enteredChat) {
                var searchBtn: Pair<AccessibilityNodeInfo, Rect>? = null
                for (attempt in 0..2) {
                    // Search icon sits left of "+" button (maxX = w - 125 avoids the far-right "+" button!)
                    searchBtn = findMatchingNode(
                        query = "搜索",
                        exclude = "更多",
                        minY = 40,
                        maxY = 340,
                        maxX = w - 125,
                        skipEditText = true,
                        preferPackage = wechatPkg,
                    )
                    if (searchBtn != null) break
                    pressSystemKey("back")
                    trace.add("返回上一页以定位搜索入口")
                    delay(320L)
                }

                if (searchBtn == null) {
                    return MacroResult(
                        false,
                        "未能定位微信顶部「搜索」图标（可能处于登录页、锁定页或弹窗遮挡）",
                        trace,
                        System.currentTimeMillis() - started,
                    )
                }

                clickNodeSurgically(searchBtn.first, searchBtn.second)
                trace.add("点击微信搜索 @(${searchBtn.second.centerX()},${searchBtn.second.centerY()})")

                // Wait for search EditText
                var searchEdit: Pair<AccessibilityNodeInfo, Rect>? = null
                val editDeadline = System.currentTimeMillis() + 2_000L
                while (System.currentTimeMillis() < editDeadline) {
                    searchEdit = findVisibleEditText(minY = 0, preferPackage = wechatPkg)
                    if (searchEdit != null) break
                    delay(100L)
                }
                if (searchEdit == null) {
                    return MacroResult(false, "打开微信搜索页后未检测到搜索输入框", trace, System.currentTimeMillis() - started)
                }

                writeToEditNode(searchEdit.first, searchEdit.second, contact)
                trace.add("搜索联系人「$contact」")

                // Wait for search result row
                var resultRow: Pair<AccessibilityNodeInfo, Rect>? = null
                val resDeadline = System.currentTimeMillis() + 2_400L
                while (System.currentTimeMillis() < resDeadline) {
                    resultRow = findMatchingNode(
                        query = contact,
                        exclude = "搜一搜",
                        minY = searchEdit.second.bottom + 30,
                        maxY = h - 180,
                        skipEditText = true,
                        preferPackage = wechatPkg,
                    )
                    if (resultRow != null) break
                    delay(140L)
                }
                if (resultRow == null) {
                    return MacroResult(false, "微信搜索结果中未找到联系人「$contact」", trace, System.currentTimeMillis() - started)
                }
                clickNodeSurgically(resultRow.first, resultRow.second)
                trace.add("点击搜索结果「$contact」@(${resultRow.second.centerX()},${resultRow.second.centerY()})")
                delay(320L)
            }
        } else {
            trace.add("已在「$contact」聊天窗口")
        }

        // Step 4: Locate bottom EditText (switch from voice mode if needed!)
        var chatInput: Pair<AccessibilityNodeInfo, Rect>? = null
        val inputDeadline = System.currentTimeMillis() + 2_200L
        while (System.currentTimeMillis() < inputDeadline) {
            chatInput = findVisibleEditText(minY = (h * 0.42f).toInt(), preferPackage = wechatPkg)
            if (chatInput != null) break
            val kbSwitch = findMatchingNode("切换到键盘", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg)
                ?: findMatchingNode("键盘", minY = (h * 0.6f).toInt(), maxX = 240, preferPackage = wechatPkg)
            if (kbSwitch != null) {
                clickNodeSurgically(kbSwitch.first, kbSwitch.second)
                trace.add("从语音模式切换到键盘输入")
                delay(240L)
            } else {
                delay(120L)
            }
        }

        if (chatInput == null) {
            return MacroResult(false, "进入「$contact」后未找到底部聊天输入框", trace, System.currentTimeMillis() - started)
        }

        val wrote = writeToEditNode(chatInput.first, chatInput.second, message)
        if (!wrote) {
            return MacroResult(false, "向微信聊天输入框写入文本失败", trace, System.currentTimeMillis() - started)
        }
        trace.add("已填入消息 (${message.take(24)})")

        if (!autoSend) {
            val elapsed = System.currentTimeMillis() - started
            return MacroResult(true, "已为「$contact」填好草稿（未自动发送，耗时 ${elapsed}ms）", trace, elapsed)
        }

        // Step 5: Poll & click "发送"
        var sendBtn: Pair<AccessibilityNodeInfo, Rect>? = null
        val sendDeadline = System.currentTimeMillis() + 1_600L
        while (System.currentTimeMillis() < sendDeadline) {
            sendBtn = findMatchingNode(
                query = "发送",
                exact = true,
                minY = (h * 0.35f).toInt(),
                skipEditText = true,
                preferPackage = wechatPkg,
            )
            if (sendBtn != null) break
            delay(100L)
        }
        if (sendBtn == null) {
            return MacroResult(false, "消息已填入，但未检测到微信「发送」按钮", trace, System.currentTimeMillis() - started)
        }

        val clicked = clickNodeSurgically(sendBtn.first, sendBtn.second)
        val elapsed = System.currentTimeMillis() - started
        trace.add("点击「发送」(${elapsed}ms)")
        return MacroResult(
            ok = clicked,
            message = if (clicked) "已向微信「$contact」发送：${message.take(40)}（耗时 ${elapsed}ms）" else "点击「发送」按钮失败",
            steps = trace,
            elapsedMs = elapsed,
        )
    }

    /**
     * Executes a batch of UI steps natively at human speed in one single HTTP round-trip.
     */
    suspend fun runBatchSteps(stepsJson: JSONArray): MacroResult {
        val started = System.currentTimeMillis()
        val trace = mutableListOf<String>()
        for (i in 0 until stepsJson.length()) {
            val st = stepsJson.optJSONObject(i) ?: continue
            val op = st.optString("op")
            when (op) {
                "sleep" -> {
                    val ms = st.optLong("ms", 300L).coerceIn(50L, 4_000L)
                    delay(ms)
                    trace.add("sleep(${ms}ms)")
                }
                "tap_text" -> {
                    val text = st.optString("text")
                    val exclude = st.optString("exclude", "")
                    val timeout = st.optLong("timeoutMs", 2_500L)
                    val r = findAndTapByText(text, exclude, timeout)
                    trace.add(r.message)
                    if (!r.ok && !st.optBoolean("optional", false)) {
                        return MacroResult(false, "步骤 #${i + 1} 失败: ${r.message}", trace, System.currentTimeMillis() - started)
                    }
                }
                "input" -> {
                    val text = st.optString("text")
                    val edit = findVisibleEditText()
                    val ok = if (edit != null) {
                        writeToEditNode(edit.first, edit.second, text)
                    } else {
                        inputText(text)
                    }
                    trace.add("input(${text.take(18)}): $ok")
                    if (!ok) {
                        return MacroResult(false, "步骤 #${i + 1} 输入文本失败", trace, System.currentTimeMillis() - started)
                    }
                }
                "tap" -> {
                    val x = st.optDouble("x").toFloat()
                    val y = st.optDouble("y").toFloat()
                    val ok = tap(x, y, 55L)
                    trace.add("tap($x,$y): $ok")
                }
                "key" -> {
                    val k = st.optString("key")
                    pressSystemKey(k)
                    trace.add("key($k)")
                }
            }
            delay(150L)
        }
        val elapsed = System.currentTimeMillis() - started
        return MacroResult(true, "批量宏执行完成（${stepsJson.length()} 步，耗时 ${elapsed}ms）", trace, elapsed)
    }

    // ==================== Core Gesture & Input Helpers ====================

    suspend fun tap(x: Float, y: Float, durationMs: Long = 60L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(20L, 2_000L))
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(50L, 3_000L))
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatch(gesture: GestureDescription): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val ok = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    deferred.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    deferred.complete(false)
                }
            },
            null,
        )
        if (!ok) return false
        return withTimeoutOrNull(4_000L) { deferred.await() } ?: false
    }

    suspend fun inputText(text: String, targetX: Float? = null, targetY: Float? = null): Boolean {
        if (targetX != null && targetY != null) {
            tap(targetX, targetY, 55L)
            delay(220L)
        }
        val roots = collectCandidateRoots()
        try {
            var focused: AccessibilityNodeInfo? = null
            for (r in roots) {
                focused = runCatching { r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                if (focused != null) break
            }
            if (focused == null && targetX != null && targetY != null) {
                for (r in roots) {
                    focused = findNodeAt(r, targetX.toInt(), targetY.toInt(), 0)
                    if (focused != null) break
                }
                focused?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                focused?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                delay(140L)
            }
            if (focused == null) {
                for (r in roots) {
                    focused = findFirstEditable(r, 0)
                    if (focused != null) break
                }
                focused?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            }
            if (focused != null) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    return true
                }
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("codeplant", text))
                if (focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    return true
                }
            }
            return false
        } finally {
            recycleAll(roots)
        }
    }

    private fun findNodeAt(node: AccessibilityNodeInfo, x: Int, y: Int, depth: Int): AccessibilityNodeInfo? {
        if (depth > 20) return null
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        if (!rect.contains(x, y)) return null
        for (i in 0 until node.childCount.coerceAtMost(40)) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val hit = findNodeAt(child, x, y, depth + 1)
            if (hit != null) return hit
        }
        val cls = node.className?.toString().orEmpty()
        return if (node.isEditable || cls.endsWith("EditText") || node.isFocusable) node else null
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 20) return null
        val cls = node.className?.toString().orEmpty()
        if ((node.isEditable || cls.endsWith("EditText")) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount.coerceAtMost(40)) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val hit = findFirstEditable(child, depth + 1)
            if (hit != null) return hit
        }
        return null
    }

    fun pressSystemKey(key: String): Boolean {
        val action = when (key.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return false
        }
        return performGlobalAction(action)
    }

    suspend fun takeScreenshotBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val deferred = CompletableDeferred<Bitmap?>()
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val bmp = runCatching {
                        val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                        val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle()
                        soft
                    }.getOrNull()
                    runCatching { screenshot.hardwareBuffer.close() }
                    deferred.complete(bmp)
                }

                override fun onFailure(errorCode: Int) {
                    deferred.complete(null)
                }
            },
        )
        return withTimeoutOrNull(4_000L) { deferred.await() }
    }

    companion object {
        @Volatile
        var instance: PortalAccessibilityService? = null
            private set

        @Volatile
        var lastForegroundPackage: String = ""
            private set

        fun isConnected(): Boolean = instance != null
    }
}
