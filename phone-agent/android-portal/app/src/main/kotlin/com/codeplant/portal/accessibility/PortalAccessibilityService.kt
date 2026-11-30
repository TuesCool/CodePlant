package com.codeplant.portal.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.codeplant.portal.ui.OverlayController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

data class PrunedUiNode(
    val index: Int,
    val text: String,
    val desc: String,
    val resourceId: String,
    val className: String,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val isPassword: Boolean,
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
        put("isPassword", isPassword)
        put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
        put("center", JSONArray(listOf(centerX(), centerY())))
    }

    fun formatLine(): String {
        val flags = buildList {
            if (clickable) add("click")
            if (editable) add("edit")
            if (scrollable) add("scroll")
            if (isPassword) add("password")
        }.joinToString(",")
        val shortClass = className.substringAfterLast('.')
        val label = if (isPassword) {
            "[密码框]"
        } else {
            listOfNotNull(
                text.takeIf { it.isNotBlank() },
                desc.takeIf { it.isNotBlank() && it != text }?.let { "($it)" },
            ).joinToString(" ").ifBlank {
                resourceId.substringAfterLast('/').ifBlank { shortClass }
            }
        }
        return "[$index] $label {$flags} @(${centerX()},${centerY()})"
    }
}

data class ScreenSnapshot(
    val snapshotId: Int,
    val foregroundPackage: String,
    val width: Int,
    val height: Int,
    val nodes: List<PrunedUiNode>,
    val formattedTree: String,
    val screenHash: String,
)

data class MacroResult(
    val ok: Boolean,
    val message: String,
    val steps: List<String>,
    val elapsedMs: Long,
)

class PortalAccessibilityService : AccessibilityService() {

    private val snapshotCounter = AtomicInteger(0)

    @Volatile
    private var lastEventAtMs: Long = 0L

    @Volatile
    var lastSnapshotId: Int = 0
        private set

    @Volatile
    var lastNodes: List<PrunedUiNode> = emptyList()
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString().orEmpty()
        if (pkg.isNotBlank() && pkg != packageName && pkg != "com.android.systemui") {
            lastForegroundPackage = pkg
            lastEventAtMs = SystemClock.uptimeMillis()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        OverlayController.hide()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun screenDims(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    /**
     * Event-driven settle wait (replaces fixed blind delays; reacts immediately once UI stops mutating).
     */
    suspend fun awaitSettled(quietMs: Long = 300L, timeoutMs: Long = 2_400L) {
        val start = SystemClock.uptimeMillis()
        delay(120L)
        while (SystemClock.uptimeMillis() - start < timeoutMs) {
            if (SystemClock.uptimeMillis() - lastEventAtMs >= quietMs) return
            delay(50L)
        }
    }

    private fun collectCandidateRoots(preferPackage: String? = null): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenHashes = HashSet<Int>()

        fun addRoot(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val pkg = runCatching { node.packageName?.toString() }.getOrNull().orEmpty()
            // Never read/click our own app window or floating overlay!
            if (pkg == packageName) return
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
            ?.takeIf { it.isNotBlank() && it != "com.android.systemui" && it != packageName }
        if (!activeAppPkg.isNullOrBlank()) return activeAppPkg

        val rootPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        return rootPkg?.takeIf { it.isNotBlank() && it != "com.android.systemui" && it != packageName }
            ?: lastForegroundPackage
    }

    fun captureSnapshot(): ScreenSnapshot {
        val (w, h) = screenDims()
        val (nodes, formatted) = capturePrunedTree(w, h)
        val snapId = snapshotCounter.incrementAndGet()
        lastSnapshotId = snapId
        val pkg = currentPackageName()
        val hash = "$pkg|${nodes.size}|${nodes.take(15).joinToString("|") { "${it.text}:${it.desc}:${it.centerX() / 20}" }}"
        return ScreenSnapshot(snapId, pkg, w, h, nodes, formatted, hash)
    }

    fun capturePrunedTree(screenWidth: Int, screenHeight: Int): Pair<List<PrunedUiNode>, String> {
        val roots = collectCandidateRoots()
        if (roots.isEmpty()) {
            return emptyList<PrunedUiNode>() to "(无法读取当前窗口节点，请附带视觉识屏)"
        }

        val out = mutableListOf<PrunedUiNode>()
        val visited = IntArray(1) { 0 }
        val deadlineMs = System.currentTimeMillis() + 1_200L
        val dedup = HashSet<String>()

        try {
            for (root in roots) {
                if (out.size >= 120 || visited[0] >= 1_200 || System.currentTimeMillis() > deadlineMs) break
                collectNodes(root, screenWidth, screenHeight, out, 0, visited, deadlineMs, dedup)
            }
        } finally {
            recycleAll(roots)
        }

        lastNodes = out.toList()
        val formatted = if (out.isEmpty()) {
            "(当前界面无障碍树为空，疑似自绘页面)"
        } else {
            val truncatedNote = if (out.size >= 120) "\n[列表已截断，最多展示 120 个控件]" else ""
            out.joinToString("\n") { it.formatLine() } + truncatedNote
        }
        return out to formatted
    }

    fun findCachedNode(index: Int, expectedSnapshotId: Int = 0): PrunedUiNode? {
        if (expectedSnapshotId > 0 && expectedSnapshotId != lastSnapshotId) return null
        return lastNodes.firstOrNull { it.index == index }
    }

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
        if (node == null || depth > 24 || out.size >= 120) return
        if (visited[0]++ >= 1_200 || System.currentTimeMillis() > deadlineMs) return

        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        if (depth >= 2 && rect.width() > 0 && rect.height() > 0 &&
            (rect.right <= 0 || rect.left >= w || rect.bottom <= 0 || rect.top >= h)
        ) {
            return
        }

        val inBounds = rect.width() > 2 && rect.height() > 2 &&
            rect.right > 0 && rect.bottom > 0 && rect.left < w && rect.top < h

        val isPwd = node.isPassword
        val text = if (isPwd) "[密码框]" else node.text?.toString()?.trim().orEmpty().take(80)
        val desc = if (isPwd) "" else node.contentDescription?.toString()?.trim().orEmpty().take(80)
        val resId = node.viewIdResourceName.orEmpty()
        val cls = node.className?.toString().orEmpty()
        val isEdit = node.isEditable || cls.endsWith("EditText")
        val meaningful = node.isClickable || isEdit || node.isScrollable || isPwd || text.isNotEmpty() || desc.isNotEmpty()

        if (inBounds && meaningful && (node.isVisibleToUser || text.isNotEmpty() || desc.isNotEmpty() || isEdit || isPwd)) {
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
                        isPassword = isPwd,
                        bounds = rect,
                    ),
                )
            }
        }

        val count = node.childCount.coerceAtMost(60)
        for (i in 0 until count) {
            if (out.size >= 120 || visited[0] >= 1_200 || System.currentTimeMillis() > deadlineMs) break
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
        return tap(rect.centerX().toFloat(), rect.centerY().toFloat(), 55L)
    }

    private suspend fun setClipboardSafely(text: String) {
        withContext(Dispatchers.Main) {
            runCatching {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("codeplant", text))
            }
        }
    }

    private suspend fun writeToEditNode(node: AccessibilityNodeInfo, rect: Rect, text: String): Boolean {
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        delay(120L)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)) {
            return true
        }
        tap(rect.centerX().toFloat(), rect.centerY().toFloat(), 65L)
        delay(320L)
        if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)) {
            return true
        }
        setClipboardSafely(text)
        delay(120L)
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
                    steps = listOf("match($query) -> click"),
                    elapsedMs = elapsed,
                )
            }
            delay(100L)
        }
        val elapsed = System.currentTimeMillis() - started
        return MacroResult(false, "在 ${elapsed}ms 内未找到「$query」", listOf("timeout:$query"), elapsed)
    }

    suspend fun scrollFindAndTap(query: String, maxScrolls: Int = 4): MacroResult {
        val started = System.currentTimeMillis()
        val (w, h) = screenDims()
        var prevHash = ""
        for (attempt in 0..maxScrolls.coerceIn(1, 8)) {
            val hit = findMatchingNode(query)
            if (hit != null) {
                val ok = clickNodeSurgically(hit.first, hit.second)
                val elapsed = System.currentTimeMillis() - started
                return MacroResult(ok, "滚动第 $attempt 次找到并点击「$query」(${elapsed}ms)", listOf("scroll=$attempt"), elapsed)
            }
            val snap = captureSnapshot()
            if (snap.screenHash == prevHash && attempt > 0) break
            prevHash = snap.screenHash
            swipe(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.28f, 300L)
            awaitSettled(260L, 1_500L)
        }
        val elapsed = System.currentTimeMillis() - started
        return MacroResult(false, "滚动 $maxScrolls 次到底仍未找到「$query」", listOf("not_found"), elapsed)
    }

    private fun normalizeMatchToken(s: String): String {
        return s.trim().lowercase()
            .replace(Regex("[\\s\\-_·•()（）\\[\\]【】「」\"'.,，。:：]"), "")
    }

    private fun scoreContactCandidate(query: String, candidateText: String, aliases: List<String> = emptyList()): Int {
        val rawCand = candidateText.trim()
        if (rawCand.isEmpty()) return 0
        val qNorm = normalizeMatchToken(query)
        val cNorm = normalizeMatchToken(rawCand)
        if (qNorm.isEmpty() || cNorm.isEmpty()) return 0

        // Strip trailing group member count like "(12)" or "（8）"
        val cNoCount = normalizeMatchToken(rawCand.replace(Regex("[（(]\\d+[）)]$"), ""))
        val allQueries = (listOf(query) + aliases).map { normalizeMatchToken(it) }.filter { it.isNotEmpty() }.distinct()

        var best = 0
        for (q in allQueries) {
            val s = when {
                cNorm == q || cNoCount == q -> 100
                cNorm.contains("微信号$q") || cNorm.contains("昵称$q") || cNorm.contains("包含$q") || cNorm.contains("标签$q") -> 94
                cNorm.startsWith(q) || cNoCount.startsWith(q) -> 86
                cNorm.contains(q) -> 80
                q.length >= 2 && q.contains(cNoCount) && cNoCount.length >= 2 -> 76
                else -> {
                    // Character overlap fuzzy complementarity (handles slight Chinese/English spacing or typo)
                    var hits = 0
                    for (ch in q) if (cNorm.contains(ch)) hits++
                    val ratio = hits.toDouble() / q.length.toDouble()
                    if (q.length >= 2 && ratio >= 0.75) (ratio * 78).toInt() else 0
                }
            }
            if (s > best) best = s
        }
        return best
    }

    private fun findRankedContactCandidates(
        query: String,
        aliases: List<String>,
        minY: Int,
        maxY: Int,
        preferPackage: String,
    ): List<Triple<AccessibilityNodeInfo, Rect, Pair<String, Int>>> {
        val (w, h) = screenDims()
        val roots = collectCandidateRoots(preferPackage)
        val skipHeaders = setOf("联系人", "群聊", "最常使用", "功能", "聊天记录", "搜一搜", "网络查找", "查找微信号", "更多联系人", "更多群聊")
        val found = mutableListOf<Triple<AccessibilityNodeInfo, Rect, Pair<String, Int>>>()
        val dedupY = HashSet<Int>()
        val deadline = System.currentTimeMillis() + 650L
        val visited = IntArray(1) { 0 }

        fun dfs(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24 || visited[0]++ > 1_200 || System.currentTimeMillis() > deadline) return
            val rect = Rect()
            runCatching { node.getBoundsInScreen(rect) }
            if (depth >= 2 && rect.width() > 0 && rect.height() > 0 &&
                (rect.right <= 0 || rect.left >= w || rect.bottom <= 0 || rect.top >= h)
            ) return

            val cls = node.className?.toString().orEmpty()
            val isEdit = node.isEditable || cls.endsWith("EditText")
            if (!isEdit && isOnScreen(rect, w, h) && rect.centerY() in minY..maxY) {
                val t = node.text?.toString()?.trim().orEmpty()
                val d = node.contentDescription?.toString()?.trim().orEmpty()
                val label = t.ifBlank { d }
                if (label.isNotEmpty() && label !in skipHeaders && !label.contains("搜一搜") && !label.startsWith("查找微信号")) {
                    val sc = scoreContactCandidate(query, label, aliases)
                    if (sc >= 72) {
                        val rowBucket = rect.centerY() / 70
                        if (dedupY.add(rowBucket)) {
                            found.add(Triple(node, rect, label to sc))
                        }
                    }
                }
            }
            for (i in 0 until node.childCount.coerceAtMost(50)) {
                val c = runCatching { node.getChild(i) }.getOrNull() ?: continue
                dfs(c, depth + 1)
            }
        }
        for (r in roots) dfs(r, 0)
        return found.sortedByDescending { it.third.second }
    }

    suspend fun wechatSendMacro(
        contact: String,
        message: String,
        autoSend: Boolean,
        contactAliases: List<String> = emptyList(),
        launchWeChat: () -> Boolean,
    ): MacroResult {
        val started = System.currentTimeMillis()
        val trace = mutableListOf<String>()
        val (w, h) = screenDims()
        val wechatPkg = "com.tencent.mm"

        fun isWeChatForeground(): Boolean {
            if (currentPackageName() == wechatPkg) return true
            val wins = runCatching { windows }.getOrNull().orEmpty()
            return wins.any { wInfo ->
                wInfo.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    (wInfo.isActive || wInfo.isFocused) &&
                    runCatching { wInfo.root?.packageName?.toString() }.getOrNull() == wechatPkg
            }
        }

        fun isOnWeChatMainTabs(): Boolean {
            val minTabY = (h * 0.84f).toInt()
            val hasContacts = findMatchingNode("通讯录", exact = true, minY = minTabY, skipEditText = true, preferPackage = wechatPkg) != null
            val hasDiscover = findMatchingNode("发现", exact = true, minY = minTabY, skipEditText = true, preferPackage = wechatPkg) != null
            val hasMe = findMatchingNode("我", exact = true, minY = minTabY, skipEditText = true, preferPackage = wechatPkg) != null
            return hasContacts || hasDiscover || hasMe
        }

        fun isInsideTargetChat(): Boolean {
            val headerCandidates = findRankedContactCandidates(contact, contactAliases, minY = 0, maxY = (h * 0.16f).toInt(), preferPackage = wechatPkg)
            if (headerCandidates.isEmpty() || headerCandidates.first().third.second < 76) return false
            return findVisibleEditText(minY = (h * 0.45f).toInt(), preferPackage = wechatPkg) != null ||
                findMatchingNode("按住 说话", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg) != null ||
                findMatchingNode("切换到键盘", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg) != null
        }

        try {
            // 1) Calmly bring WeChat to foreground ONLY if it is not already active
            if (!isWeChatForeground()) {
                OverlayController.updateStatus("正在打开微信...")
                if (!launchWeChat()) {
                    return MacroResult(false, "拉起微信失败，请开启「后台弹出界面：始终允许」", trace, System.currentTimeMillis() - started)
                }
                trace.add("打开微信")
                val launchDeadline = System.currentTimeMillis() + 5_000L
                while (!isWeChatForeground() && System.currentTimeMillis() < launchDeadline) {
                    delay(200L)
                }
                delay(700L)
                awaitSettled(450L, 2_200L)
            } else {
                trace.add("微信已在前台")
                delay(450L)
            }

            if (!isWeChatForeground()) {
                return MacroResult(false, "微信未切到前台，请检查系统后台弹出权限后重试", trace, System.currentTimeMillis() - started)
            }

            // 2) Navigate to target contact/group chat with exact + fuzzy complementarity & ambiguity safety gate
            var matchedDisplayLabel = contact
            if (!isInsideTargetChat()) {
                var enteredChat = false

                if (!isOnWeChatMainTabs()) {
                    for (step in 0..1) {
                        if (isOnWeChatMainTabs() || isInsideTargetChat() || !isWeChatForeground()) break
                        val backBtn = findMatchingNode("返回", exact = true, minY = 0, maxY = (h * 0.16f).toInt(), maxX = (w * 0.25f).toInt(), skipEditText = true, preferPackage = wechatPkg)
                        if (backBtn != null) {
                            OverlayController.updateStatus("返回微信消息页...")
                            clickNodeSurgically(backBtn.first, backBtn.second)
                            trace.add("点左上返回")
                            delay(650L)
                            awaitSettled(380L, 1_600L)
                        } else {
                            break
                        }
                    }
                }

                if (isOnWeChatMainTabs()) {
                    val wxTab = findMatchingNode("微信", exact = true, minY = (h * 0.85f).toInt(), maxX = (w * 0.28f).toInt(), skipEditText = true, preferPackage = wechatPkg)
                    if (wxTab != null && !isInsideTargetChat()) {
                        clickNodeSurgically(wxTab.first, wxTab.second)
                        delay(500L)
                    }
                }

                // 2a) Ranked exact+fuzzy scan directly on visible chat list (only auto-enter if uniquely matched!)
                if (!isInsideTargetChat()) {
                    OverlayController.updateStatus("匹配「$contact」...")
                    val listCands = findRankedContactCandidates(contact, contactAliases, minY = (h * 0.12f).toInt(), maxY = (h * 0.84f).toInt(), preferPackage = wechatPkg)
                    val top = listCands.firstOrNull()
                    val second = listCands.getOrNull(1)
                    if (top != null && top.third.second >= 80 && (second == null || top.third.second - second.third.second >= 12)) {
                        matchedDisplayLabel = top.third.first
                        clickNodeSurgically(top.first, top.second)
                        trace.add("列表唯一定位「$matchedDisplayLabel」(${top.third.second}分)")
                        delay(750L)
                        awaitSettled(420L, 1_800L)
                        enteredChat = isInsideTargetChat()
                    }
                } else {
                    enteredChat = true
                }

                // 2b) Use WeChat native Search (supports remark, nickname, WeChat ID, group name, tags!)
                if (!enteredChat) {
                    OverlayController.updateStatus("点开微信搜索...")
                    var searchBtn: Pair<AccessibilityNodeInfo, Rect>? = null
                    val searchFindDeadline = System.currentTimeMillis() + 2_600L
                    while (System.currentTimeMillis() < searchFindDeadline) {
                        searchBtn = findMatchingNode(
                            query = "搜索",
                            exact = true,
                            exclude = "更多",
                            minY = 30,
                            maxY = (h * 0.22f).toInt(),
                            maxX = (w * 0.90f).toInt(),
                            skipEditText = true,
                            preferPackage = wechatPkg,
                        )
                        if (searchBtn != null) break
                        delay(250L)
                    }

                    if (searchBtn == null) {
                        return MacroResult(
                            false,
                            "已打开微信，但在当前页未找到顶部「搜索」按钮（已防止误按返回退出微信），请切回微信主消息页再试",
                            trace,
                            System.currentTimeMillis() - started,
                        )
                    }

                    clickNodeSurgically(searchBtn.first, searchBtn.second)
                    trace.add("点顶部搜索")
                    delay(700L)

                    var searchEdit: Pair<AccessibilityNodeInfo, Rect>? = null
                    val editDeadline = System.currentTimeMillis() + 3_000L
                    while (System.currentTimeMillis() < editDeadline) {
                        searchEdit = findVisibleEditText(minY = 0, preferPackage = wechatPkg)
                        if (searchEdit != null) break
                        delay(200L)
                    }
                    if (searchEdit == null) {
                        return MacroResult(false, "进入搜索页后未检测到搜索输入框", trace, System.currentTimeMillis() - started)
                    }

                    // Search primary query (or mapped alias if provided)
                    val searchTerm = contactAliases.firstOrNull { it.isNotBlank() } ?: contact
                    OverlayController.updateStatus("搜索「$searchTerm」...")
                    delay(280L)
                    writeToEditNode(searchEdit.first, searchEdit.second, searchTerm)
                    trace.add("搜索「$searchTerm」")
                    delay(1_000L)

                    var ranked: List<Triple<AccessibilityNodeInfo, Rect, Pair<String, Int>>> = emptyList()
                    val resDeadline = System.currentTimeMillis() + 3_500L
                    while (System.currentTimeMillis() < resDeadline) {
                        ranked = findRankedContactCandidates(
                            query = contact,
                            aliases = contactAliases,
                            minY = searchEdit.second.bottom + 30,
                            maxY = (h * 0.84f).toInt(),
                            preferPackage = wechatPkg,
                        )
                        if (ranked.isNotEmpty()) break
                        delay(240L)
                    }
                    if (ranked.isEmpty()) {
                        return MacroResult(false, "搜索结果中未找到「$contact」（支持备注/昵称/微信号/群名/标签），零误发已中止。", trace, System.currentTimeMillis() - started)
                    }

                    // Ambiguity safety gate: if top 2 candidates are both strong & close, refuse to guess!
                    val top = ranked[0]
                    val second = ranked.getOrNull(1)
                    if (second != null && second.third.second >= 78 && (top.third.second - second.third.second) < 12) {
                        val listText = ranked.take(3).mapIndexed { idx, item -> "${idx + 1}. ${item.third.first}" }.joinToString(" / ")
                        return MacroResult(
                            false,
                            "⚠️ 模糊匹配「$contact」命中了多个近似联系人/群聊（$listText），为保证零误发已安全暂停！请指定更准确的备注、群名或微信号重试。",
                            trace + "多候选消歧拦截($listText)",
                            System.currentTimeMillis() - started,
                        )
                    }

                    matchedDisplayLabel = top.third.first
                    OverlayController.updateStatus("进入「$matchedDisplayLabel」...")
                    clickNodeSurgically(top.first, top.second)
                    trace.add("唯一定位「$matchedDisplayLabel」(${top.third.second}分)")
                    delay(850L)
                    awaitSettled(420L, 1_800L)
                }
            } else {
                trace.add("已在「$contact」聊天页")
                delay(380L)
            }

            // 3) Calmly locate chat input box & type message
            OverlayController.updateStatus("输入消息内容...")
            var chatInput: Pair<AccessibilityNodeInfo, Rect>? = null
            val inputDeadline = System.currentTimeMillis() + 3_200L
            while (System.currentTimeMillis() < inputDeadline) {
                chatInput = findVisibleEditText(minY = (h * 0.42f).toInt(), preferPackage = wechatPkg)
                if (chatInput != null) break
                val kbSwitch = findMatchingNode("切换到键盘", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg)
                    ?: findMatchingNode("键盘", minY = (h * 0.6f).toInt(), maxX = 260, preferPackage = wechatPkg)
                if (kbSwitch != null) {
                    clickNodeSurgically(kbSwitch.first, kbSwitch.second)
                    trace.add("语音切回键盘")
                    delay(550L)
                } else {
                    delay(220L)
                }
            }
            if (chatInput == null) {
                return MacroResult(false, "未找到微信底部聊天输入框，请确认已进入聊天对话页", trace, System.currentTimeMillis() - started)
            }

            delay(250L)
            if (!writeToEditNode(chatInput.first, chatInput.second, message)) {
                return MacroResult(false, "向聊天输入框写入消息失败", trace, System.currentTimeMillis() - started)
            }
            trace.add("填入消息")

            if (!autoSend) {
                val elapsed = System.currentTimeMillis() - started
                return MacroResult(true, "已为「$matchedDisplayLabel」填好草稿（耗时 ${elapsed}ms）", trace, elapsed)
            }

            // 4) Pause naturally so WeChat swaps "+" to the green "发送" button, then tap it
            delay(550L)
            OverlayController.updateStatus("点击发送...")
            var sendBtn: Pair<AccessibilityNodeInfo, Rect>? = null
            val sendDeadline = System.currentTimeMillis() + 2_200L
            while (System.currentTimeMillis() < sendDeadline) {
                sendBtn = findMatchingNode("发送", exact = true, minY = (h * 0.35f).toInt(), skipEditText = true, preferPackage = wechatPkg)
                if (sendBtn != null) break
                delay(180L)
            }
            val sent = if (sendBtn != null) {
                clickNodeSurgically(sendBtn.first, sendBtn.second)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { chatInput.first.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }.getOrDefault(false)
            } else {
                false
            }
            delay(400L)
            val elapsed = System.currentTimeMillis() - started
            trace.add(if (sent) "点击发送完成" else "未触发发送")
            return MacroResult(
                ok = sent,
                message = if (sent) "已向微信「$matchedDisplayLabel」发送：${message.take(40)}（耗时 ${(elapsed / 1000.0).let { String.format("%.1f", it) }}s）" else "消息已填入输入框，但未触发发送按钮",
                steps = trace,
                elapsedMs = elapsed,
            )
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - started
            return MacroResult(false, "微信操控过程异常：${e.message ?: e.javaClass.simpleName}", trace, elapsed)
        }
    }

    /**
     * Visibly opens a real Music App on screen, skips splash ads, searches for the song (if specified),
     * and taps the UI Play button at natural human pace.
     */
    suspend fun musicPlayMacro(
        pkg: String,
        appLabel: String,
        songQuery: String,
        action: String,
        launchApp: () -> Boolean,
    ): MacroResult {
        val started = System.currentTimeMillis()
        val trace = mutableListOf<String>()
        val (w, h) = screenDims()

        try {
            if (currentPackageName() != pkg) {
                OverlayController.updateStatus("打开「$appLabel」...")
                if (!launchApp()) {
                    return MacroResult(false, "拉起「$appLabel」失败，请检查「后台弹出界面」权限", trace, System.currentTimeMillis() - started)
                }
                trace.add("打开$appLabel")
                val deadline = System.currentTimeMillis() + 5_500L
                while (currentPackageName() != pkg && System.currentTimeMillis() < deadline) {
                    delay(220L)
                }
                delay(1_200L)
                awaitSettled(450L, 2_200L)
            } else {
                trace.add("$appLabel 已在前台")
                delay(500L)
            }

            if (currentPackageName() != pkg) {
                return MacroResult(false, "未能切入「$appLabel」前台界面（当前位于 ${currentPackageName().ifBlank { "未知页面" }}）", trace, System.currentTimeMillis() - started)
            }

            // Auto-skip splash ad if visible
            val skipBtn = findMatchingNode("跳过", minY = 0, maxY = (h * 0.25f).toInt(), skipEditText = true, preferPackage = pkg)
            if (skipBtn != null) {
                clickNodeSurgically(skipBtn.first, skipBtn.second)
                trace.add("跳过开屏页")
                delay(900L)
                awaitSettled(400L, 1_800L)
            }

            if (action == "pause" || action == "next" || action == "prev") {
                val queryText = when (action) {
                    "pause" -> listOf("暂停", "停止播放")
                    "next" -> listOf("下一首", "下一曲")
                    else -> listOf("上一首", "上一曲")
                }
                var clicked = false
                for (q in queryText) {
                    val btn = findMatchingNode(q, skipEditText = true, preferPackage = pkg)
                    if (btn != null) {
                        clickNodeSurgically(btn.first, btn.second)
                        trace.add("点击界面「$q」")
                        clicked = true
                        delay(450L)
                        break
                    }
                }
                return MacroResult(clicked, if (clicked) "已在「$appLabel」界面执行 $action" else "已打开「$appLabel」，准备用媒体键控制 $action", trace, System.currentTimeMillis() - started)
            }

            // Action == play
            if (songQuery.isNotBlank()) {
                OverlayController.updateStatus("在 $appLabel 搜索「$songQuery」...")
                val searchBar = findMatchingNode("搜索", minY = 40, maxY = (h * 0.24f).toInt(), preferPackage = pkg)
                    ?: findVisibleEditText(minY = 40, preferPackage = pkg)
                if (searchBar != null) {
                    clickNodeSurgically(searchBar.first, searchBar.second)
                    trace.add("点击搜索栏")
                    delay(800L)

                    var edit: Pair<AccessibilityNodeInfo, Rect>? = null
                    val editEnd = System.currentTimeMillis() + 3_000L
                    while (System.currentTimeMillis() < editEnd) {
                        edit = findVisibleEditText(minY = 0, preferPackage = pkg)
                        if (edit != null) break
                        delay(200L)
                    }
                    if (edit != null) {
                        writeToEditNode(edit.first, edit.second, songQuery)
                        trace.add("输入「$songQuery」")
                        delay(500L)
                        val goSearch = findMatchingNode("搜索", exact = true, minY = 30, maxY = (h * 0.22f).toInt(), skipEditText = true, preferPackage = pkg)
                        if (goSearch != null) {
                            clickNodeSurgically(goSearch.first, goSearch.second)
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            runCatching { edit.first.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }
                        }
                        trace.add("提交搜索")
                        delay(1_400L)
                        awaitSettled(450L, 2_200L)

                        OverlayController.updateStatus("点击播放「$songQuery」...")
                        val playResult = findMatchingNode("播放全部", minY = (h * 0.16f).toInt(), maxY = (h * 0.85f).toInt(), skipEditText = true, preferPackage = pkg)
                            ?: findMatchingNode("播放", minY = (h * 0.18f).toInt(), maxY = (h * 0.85f).toInt(), skipEditText = true, preferPackage = pkg)
                            ?: findMatchingNode(songQuery, minY = (h * 0.20f).toInt(), maxY = (h * 0.80f).toInt(), skipEditText = true, preferPackage = pkg)
                        if (playResult != null) {
                            clickNodeSurgically(playResult.first, playResult.second)
                            trace.add("点击播放结果")
                            delay(900L)
                            return MacroResult(true, "已在「$appLabel」搜索并点播「$songQuery」", trace, System.currentTimeMillis() - started)
                        }
                    }
                }
            }

            // No specific song (or search fallback): visibly find and tap Play / Daily Mix / Mini-player Play button
            OverlayController.updateStatus("点击「$appLabel」播放按钮...")
            val playCandidates = listOf("播放全部", "播放", "每日推荐", "私人漫游", "私人FM", "猜你喜欢")
            for (label in playCandidates) {
                val hit = findMatchingNode(
                    query = label,
                    exclude = "暂停",
                    minY = (h * 0.12f).toInt(),
                    maxY = (h * 0.96f).toInt(),
                    skipEditText = true,
                    preferPackage = pkg,
                )
                if (hit != null) {
                    clickNodeSurgically(hit.first, hit.second)
                    trace.add("点击「$label」")
                    delay(1_000L)
                    // If we entered a playlist card (e.g. 每日推荐), tap 播放全部 inside it
                    if (label in setOf("每日推荐", "猜你喜欢")) {
                        awaitSettled(400L, 1_800L)
                        val innerPlay = findMatchingNode("播放全部", skipEditText = true, preferPackage = pkg)
                            ?: findMatchingNode("播放", exclude = "暂停", minY = (h * 0.18f).toInt(), skipEditText = true, preferPackage = pkg)
                        if (innerPlay != null) {
                            clickNodeSurgically(innerPlay.first, innerPlay.second)
                            trace.add("点击「播放全部」")
                            delay(900L)
                        }
                    }
                    return MacroResult(true, "已在「$appLabel」界面触发播放", trace, System.currentTimeMillis() - started)
                }
            }

            return MacroResult(false, "已打开「$appLabel」，但首页未识别到「播放」按钮文字", trace, System.currentTimeMillis() - started)
        } catch (e: Exception) {
            return MacroResult(false, "音乐操控异常：${e.message ?: e.javaClass.simpleName}", trace, System.currentTimeMillis() - started)
        }
    }

    // ==================== Extended WeChat Full-Operation Primitives (@Mention, Voice, Call, Scrape) ====================

    private suspend fun ensureWeChatChatRoom(
        contact: String,
        contactAliases: List<String>,
        launchWeChat: () -> Boolean,
        trace: MutableList<String>,
    ): Pair<Boolean, String> {
        val (w, h) = screenDims()
        val wechatPkg = "com.tencent.mm"

        fun isWeChatFg(): Boolean = currentPackageName() == wechatPkg
        fun isMainTabs(): Boolean {
            val minTabY = (h * 0.84f).toInt()
            return findMatchingNode("通讯录", exact = true, minY = minTabY, skipEditText = true, preferPackage = wechatPkg) != null ||
                findMatchingNode("发现", exact = true, minY = minTabY, skipEditText = true, preferPackage = wechatPkg) != null
        }
        fun isInTarget(): Boolean {
            val hdr = findRankedContactCandidates(contact, contactAliases, 0, (h * 0.16f).toInt(), wechatPkg)
            if (hdr.isEmpty() || hdr.first().third.second < 76) return false
            return findVisibleEditText((h * 0.45f).toInt(), wechatPkg) != null ||
                findMatchingNode("按住 说话", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg) != null ||
                findMatchingNode("切换到键盘", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg) != null
        }

        if (!isWeChatFg()) {
            OverlayController.updateStatus("打开微信...")
            if (!launchWeChat()) return false to "拉起微信失败，请开启「后台弹出界面：始终允许」"
            trace.add("打开微信")
            val end = System.currentTimeMillis() + 5_000L
            while (!isWeChatFg() && System.currentTimeMillis() < end) delay(200L)
            delay(700L)
            awaitSettled(420L, 2_000L)
        }
        if (!isWeChatFg()) return false to "微信未切到前台"
        if (isInTarget()) {
            trace.add("已在「$contact」聊天页")
            return true to contact
        }

        if (!isMainTabs()) {
            for (i in 0..1) {
                if (isMainTabs() || isInTarget() || !isWeChatFg()) break
                val backBtn = findMatchingNode("返回", exact = true, minY = 0, maxY = (h * 0.16f).toInt(), maxX = (w * 0.25f).toInt(), skipEditText = true, preferPackage = wechatPkg)
                if (backBtn != null) {
                    clickNodeSurgically(backBtn.first, backBtn.second)
                    delay(650L)
                    awaitSettled(380L, 1_500L)
                } else break
            }
        }
        if (isMainTabs()) {
            findMatchingNode("微信", exact = true, minY = (h * 0.85f).toInt(), maxX = (w * 0.28f).toInt(), skipEditText = true, preferPackage = wechatPkg)?.let {
                clickNodeSurgically(it.first, it.second)
                delay(480L)
            }
        }

        // Try visible chat list first
        val listCands = findRankedContactCandidates(contact, contactAliases, (h * 0.12f).toInt(), (h * 0.84f).toInt(), wechatPkg)
        val topL = listCands.firstOrNull()
        val secL = listCands.getOrNull(1)
        if (topL != null && topL.third.second >= 80 && (secL == null || topL.third.second - secL.third.second >= 12)) {
            clickNodeSurgically(topL.first, topL.second)
            trace.add("列表定位「${topL.third.first}」")
            delay(750L)
            awaitSettled(400L, 1_600L)
            if (isInTarget()) return true to topL.third.first
        }

        // Structural Search Bar navigation
        var searchBtn: Pair<AccessibilityNodeInfo, Rect>? = null
        val sEnd = System.currentTimeMillis() + 2_500L
        while (System.currentTimeMillis() < sEnd) {
            searchBtn = findMatchingNode("搜索", exact = true, exclude = "更多", minY = 30, maxY = (h * 0.22f).toInt(), maxX = (w * 0.90f).toInt(), skipEditText = true, preferPackage = wechatPkg)
            if (searchBtn != null) break
            delay(250L)
        }
        if (searchBtn == null) return false to "未找到微信顶部搜索按钮"
        clickNodeSurgically(searchBtn.first, searchBtn.second)
        trace.add("点顶部搜索")
        delay(700L)

        var edit: Pair<AccessibilityNodeInfo, Rect>? = null
        val eEnd = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < eEnd) {
            edit = findVisibleEditText(0, wechatPkg)
            if (edit != null) break
            delay(200L)
        }
        if (edit == null) return false to "搜索输入框未出现"
        val term = contactAliases.firstOrNull { it.isNotBlank() } ?: contact
        writeToEditNode(edit.first, edit.second, term)
        trace.add("搜索「$term」")
        delay(1_000L)

        var ranked: List<Triple<AccessibilityNodeInfo, Rect, Pair<String, Int>>> = emptyList()
        val rEnd = System.currentTimeMillis() + 3_200L
        while (System.currentTimeMillis() < rEnd) {
            ranked = findRankedContactCandidates(contact, contactAliases, edit.second.bottom + 30, (h * 0.84f).toInt(), wechatPkg)
            if (ranked.isNotEmpty()) break
            delay(240L)
        }
        if (ranked.isEmpty()) return false to "未找到「$contact」"
        val top = ranked[0]
        val sec = ranked.getOrNull(1)
        if (sec != null && sec.third.second >= 78 && top.third.second - sec.third.second < 12) {
            val names = ranked.take(3).joinToString(" / ") { it.third.first }
            return false to "匹配到多个近似对象（$names），为防误发已暂停，请指定更准确名称"
        }
        clickNodeSurgically(top.first, top.second)
        trace.add("进入「${top.third.first}」")
        delay(850L)
        awaitSettled(420L, 1_800L)
        return true to top.third.first
    }

    /**
     * Real Native WeChat Group @Mention (@single / @multiple / @all) + Message Send!
     */
    suspend fun wechatMentionSendMacro(
        chatName: String,
        mentions: List<String>,
        message: String,
        contactAliases: List<String>,
        launchWeChat: () -> Boolean,
    ): MacroResult {
        val started = System.currentTimeMillis()
        val trace = mutableListOf<String>()
        val (_, h) = screenDims()
        val wechatPkg = "com.tencent.mm"

        try {
            val (entered, resolvedName) = ensureWeChatChatRoom(chatName, contactAliases, launchWeChat, trace)
            if (!entered) return MacroResult(false, resolvedName, trace, System.currentTimeMillis() - started)

            // Ensure keyboard EditText is visible
            var chatInput = findVisibleEditText((h * 0.42f).toInt(), wechatPkg)
            if (chatInput == null) {
                findMatchingNode("切换到键盘", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg)?.let {
                    clickNodeSurgically(it.first, it.second)
                    delay(550L)
                }
                chatInput = findVisibleEditText((h * 0.42f).toInt(), wechatPkg)
            }
            if (chatInput == null) return MacroResult(false, "未找到聊天输入框", trace, System.currentTimeMillis() - started)

            // Trigger WeChat native '@' picker for each requested mention!
            var accumulatedPrefix = ""
            for (rawTarget in mentions) {
                val target = rawTarget.trim().removePrefix("@")
                if (target.isEmpty()) continue
                val isAll = target in setOf("所有人", "全部", "全部人", "全体", "all", "everyone")
                OverlayController.updateStatus("群内 @${if (isAll) "所有人" else target}...")
                chatInput = findVisibleEditText((h * 0.42f).toInt(), wechatPkg) ?: break
                val curText = chatInput.first.text?.toString().orEmpty()
                writeToEditNode(chatInput.first, chatInput.second, "$curText@")
                delay(850L)

                // Check if WeChat opened "选择提醒的人" picker
                val pickerTitle = findMatchingNode("选择提醒的人", minY = 0, maxY = (h * 0.22f).toInt(), preferPackage = wechatPkg)
                if (pickerTitle != null) {
                    val want = if (isAll) "所有人" else target
                    var hit = findMatchingNode(want, minY = (h * 0.14f).toInt(), maxY = (h * 0.88f).toInt(), skipEditText = true, preferPackage = wechatPkg)
                    if (hit == null && !isAll) {
                        val pickerSearch = findVisibleEditText(0, wechatPkg)
                        if (pickerSearch != null) {
                            writeToEditNode(pickerSearch.first, pickerSearch.second, target)
                            delay(750L)
                            hit = findMatchingNode(target, minY = pickerSearch.second.bottom + 20, maxY = (h * 0.86f).toInt(), skipEditText = true, preferPackage = wechatPkg)
                        }
                    }
                    if (hit != null) {
                        clickNodeSurgically(hit.first, hit.second)
                        trace.add("原生选择 @$want")
                        delay(700L)
                    } else {
                        pressSystemKey("back")
                        delay(500L)
                        accumulatedPrefix += "@$want "
                        trace.add("文本回退 @$want")
                    }
                } else {
                    accumulatedPrefix += "@${if (isAll) "所有人" else target} "
                }
            }

            chatInput = findVisibleEditText((h * 0.42f).toInt(), wechatPkg)
                ?: return MacroResult(false, "返回聊天页后未找到输入框", trace, System.currentTimeMillis() - started)
            val existing = chatInput.first.text?.toString().orEmpty()
            val finalBody = if (existing.isNotBlank()) "$existing $message".trim() else "$accumulatedPrefix$message".trim()
            writeToEditNode(chatInput.first, chatInput.second, finalBody)
            trace.add("填入消息正文")
            delay(550L)

            val sendBtn = findMatchingNode("发送", exact = true, minY = (h * 0.35f).toInt(), skipEditText = true, preferPackage = wechatPkg)
            val sent = if (sendBtn != null) {
                clickNodeSurgically(sendBtn.first, sendBtn.second)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { chatInput.first.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }.getOrDefault(false)
            } else false
            delay(400L)
            val elapsed = System.currentTimeMillis() - started
            return MacroResult(
                sent,
                if (sent) "已在「$resolvedName」完成 @提醒并发送：${message.take(40)}" else "消息已填入但未触发发送",
                trace + if (sent) "已发送" else "未发送",
                elapsed,
            )
        } catch (e: Exception) {
            return MacroResult(false, "群 @ 发送异常：${e.message}", trace, System.currentTimeMillis() - started)
        }
    }

    /**
     * Real WeChat Voice Message Sender: switches to "按住 说话", holds button continuously while playing synthesized voice!
     */
    suspend fun wechatVoiceSendMacro(
        contact: String,
        durationMs: Long,
        contactAliases: List<String>,
        launchWeChat: () -> Boolean,
        playVoiceNow: () -> Unit,
    ): MacroResult {
        val started = System.currentTimeMillis()
        val trace = mutableListOf<String>()
        val (_, h) = screenDims()
        val wechatPkg = "com.tencent.mm"

        try {
            val (entered, resolvedName) = ensureWeChatChatRoom(contact, contactAliases, launchWeChat, trace)
            if (!entered) return MacroResult(false, resolvedName, trace, System.currentTimeMillis() - started)

            var holdBtn = findMatchingNode("按住 说话", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg)
            if (holdBtn == null) {
                val voiceSwitch = findMatchingNode("切换到按住说话", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg)
                    ?: findMatchingNode("语音", minY = (h * 0.65f).toInt(), maxX = 240, skipEditText = true, preferPackage = wechatPkg)
                if (voiceSwitch != null) {
                    clickNodeSurgically(voiceSwitch.first, voiceSwitch.second)
                    trace.add("切至语音输入")
                    delay(600L)
                    holdBtn = findMatchingNode("按住 说话", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg)
                }
            }
            if (holdBtn == null) {
                return MacroResult(false, "未检测到微信底部「按住 说话」按钮，请确认已授予微信麦克风权限", trace, System.currentTimeMillis() - started)
            }

            OverlayController.updateStatus("🎙️ 正在录发语音至「$resolvedName」...")
            val holdDuration = (durationMs + 900L).coerceIn(1_800L, 52_000L)
            var heldOk = false
            coroutineScope {
                launch(Dispatchers.Main) {
                    delay(320L)
                    playVoiceNow()
                }
                heldOk = holdPress(holdBtn.second.centerX().toFloat(), holdBtn.second.centerY().toFloat(), holdDuration)
            }
            delay(450L)
            val elapsed = System.currentTimeMillis() - started
            trace.add("按住说话 ${(holdDuration / 1000.0).let { String.format("%.1f", it) }}s 并松手发送")
            return MacroResult(
                heldOk,
                if (heldOk) "已向「$resolvedName」录发语音消息（时长 ${(durationMs / 1000.0).let { String.format("%.1f", it) }}s）" else "语音长按手势被中断",
                trace,
                elapsed,
            )
        } catch (e: Exception) {
            return MacroResult(false, "微信发语音异常：${e.message}", trace, System.currentTimeMillis() - started)
        }
    }

    /**
     * WeChat Voice / Video Call Macro (always gated by user confirmation before execution!).
     */
    suspend fun wechatCallMacro(
        contact: String,
        isVideo: Boolean,
        contactAliases: List<String>,
        launchWeChat: () -> Boolean,
    ): MacroResult {
        val started = System.currentTimeMillis()
        val trace = mutableListOf<String>()
        val (w, h) = screenDims()
        val wechatPkg = "com.tencent.mm"

        try {
            val (entered, resolvedName) = ensureWeChatChatRoom(contact, contactAliases, launchWeChat, trace)
            if (!entered) return MacroResult(false, resolvedName, trace, System.currentTimeMillis() - started)

            OverlayController.updateStatus("打开通话菜单...")
            val plusBtn = findMatchingNode("更多功能按钮", minY = (h * 0.6f).toInt(), preferPackage = wechatPkg)
                ?: findMatchingNode("更多", minY = (h * 0.65f).toInt(), maxY = h, preferPackage = wechatPkg)
            if (plusBtn == null) return MacroResult(false, "未找到聊天页右下角「+」功能栏", trace, System.currentTimeMillis() - started)
            clickNodeSurgically(plusBtn.first, plusBtn.second)
            trace.add("点开+功能栏")
            delay(750L)

            val callEntry = findMatchingNode("视频通话", minY = (h * 0.45f).toInt(), skipEditText = true, preferPackage = wechatPkg)
                ?: findMatchingNode("语音通话", minY = (h * 0.45f).toInt(), skipEditText = true, preferPackage = wechatPkg)
            if (callEntry == null) return MacroResult(false, "未在「+」面板中找到通话入口（群聊需选成员）", trace, System.currentTimeMillis() - started)
            clickNodeSurgically(callEntry.first, callEntry.second)
            trace.add("点击通话入口")
            delay(700L)

            val modeText = if (isVideo) "视频通话" else "语音通话"
            val modeBtn = findMatchingNode(modeText, minY = (h * 0.55f).toInt(), skipEditText = true, preferPackage = wechatPkg)
            if (modeBtn != null) {
                clickNodeSurgically(modeBtn.first, modeBtn.second)
                trace.add("发起$modeText")
                delay(500L)
            }
            val elapsed = System.currentTimeMillis() - started
            return MacroResult(true, "已向微信「$resolvedName」发起$modeText", trace, elapsed)
        } catch (e: Exception) {
            return MacroResult(false, "发起微信通话异常：${e.message}", trace, System.currentTimeMillis() - started)
        }
    }

    /**
     * Active WeChat Chat Content Scraper (scrolls calmly & collects visible message lines + URLs).
     */
    suspend fun wechatScrapeChatMacro(
        chatName: String,
        maxScrolls: Int,
        contactAliases: List<String>,
        launchWeChat: () -> Boolean,
    ): Pair<MacroResult, List<String>> {
        val started = System.currentTimeMillis()
        val trace = mutableListOf<String>()
        val (w, h) = screenDims()
        val collected = LinkedHashSet<String>()

        try {
            val (entered, resolvedName) = ensureWeChatChatRoom(chatName, contactAliases, launchWeChat, trace)
            if (!entered) return MacroResult(false, resolvedName, trace, System.currentTimeMillis() - started) to emptyList()

            val scrolls = maxScrolls.coerceIn(1, 5)
            for (s in 0 until scrolls) {
                OverlayController.updateStatus("抓取「$resolvedName」第 ${s + 1}/$scrolls 屏...")
                val snap = captureSnapshot()
                snap.nodes.forEach { n ->
                    if (n.centerY() in (h * 0.13f).toInt()..(h * 0.84f).toInt() && !n.editable) {
                        val txt = n.text.trim()
                        if (txt.length >= 2 && txt !in setOf("发送", "按住 说话", "微信")) {
                            collected.add(txt)
                        }
                    }
                }
                if (s < scrolls - 1) {
                    swipe(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.72f, 360L)
                    delay(700L)
                    awaitSettled(360L, 1_500L)
                }
            }
            val elapsed = System.currentTimeMillis() - started
            trace.add("共抓取 ${collected.size} 条聊天内容")
            return MacroResult(true, "已抓取「$resolvedName」${collected.size} 条消息", trace, elapsed) to collected.toList()
        } catch (e: Exception) {
            return MacroResult(false, "抓取聊天记录异常：${e.message}", trace, System.currentTimeMillis() - started) to collected.toList()
        }
    }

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
                    val r = findAndTapByText(st.optString("text"), st.optString("exclude", ""), st.optLong("timeoutMs", 2_500L))
                    trace.add(r.message)
                    if (!r.ok && !st.optBoolean("optional", false)) {
                        return MacroResult(false, "步骤 #${i + 1} 失败: ${r.message}", trace, System.currentTimeMillis() - started)
                    }
                }
                "scroll_tap" -> {
                    val r = scrollFindAndTap(st.optString("text"), st.optInt("maxScrolls", 4))
                    trace.add(r.message)
                    if (!r.ok && !st.optBoolean("optional", false)) {
                        return MacroResult(false, "步骤 #${i + 1} 失败: ${r.message}", trace, System.currentTimeMillis() - started)
                    }
                }
                "input" -> {
                    val text = st.optString("text")
                    val edit = findVisibleEditText()
                    val ok = if (edit != null) writeToEditNode(edit.first, edit.second, text) else inputText(text)
                    trace.add("input: $ok")
                    if (!ok) return MacroResult(false, "步骤 #${i + 1} 输入失败", trace, System.currentTimeMillis() - started)
                }
                "tap" -> {
                    val ok = tap(st.optDouble("x").toFloat(), st.optDouble("y").toFloat(), 55L)
                    trace.add("tap: $ok")
                }
                "key" -> {
                    pressSystemKey(st.optString("key"))
                    trace.add("key(${st.optString("key")})")
                }
            }
            awaitSettled(220L, 1_000L)
        }
        val elapsed = System.currentTimeMillis() - started
        return MacroResult(true, "批量宏完成（${stepsJson.length()} 步，耗时 ${elapsed}ms）", trace, elapsed)
    }

    suspend fun tap(x: Float, y: Float, durationMs: Long = 55L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(20L, 2_000L))
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun holdPress(x: Float, y: Float, holdMs: Long): Boolean {
        val safeHold = holdMs.coerceIn(900L, 55_000L)
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeHold)
        return dispatchLong(GestureDescription.Builder().addStroke(stroke).build(), safeHold + 3_000L)
    }

    private suspend fun dispatchLong(gesture: GestureDescription, timeoutMs: Long): Boolean {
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
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300L): Boolean {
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
            delay(200L)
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
                if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
                setClipboardSafely(text)
                delay(120L)
                if (focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true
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
        OverlayController.setTemporarilyHidden(true)
        delay(60L)
        try {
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
        } finally {
            OverlayController.setTemporarilyHidden(false)
        }
    }

    suspend fun captureAnnotatedScreenshotBase64(): String? {
        val bmp = takeScreenshotBitmap() ?: return null
        return try {
            val copy = bmp.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(copy)
            val linePaint = Paint().apply {
                color = Color.argb(72, 255, 110, 48)
                style = Paint.Style.STROKE
                strokeWidth = 2f
            }
            val labelPaint = Paint().apply {
                color = Color.argb(215, 255, 130, 60)
                textSize = 24f
                isAntiAlias = true
            }
            for (step in 200 until copy.width step 200) {
                canvas.drawLine(step.toFloat(), 0f, step.toFloat(), copy.height.toFloat(), linePaint)
                canvas.drawText("x=$step", step + 4f, 44f, labelPaint)
            }
            for (step in 200 until copy.height step 200) {
                canvas.drawLine(0f, step.toFloat(), copy.width.toFloat(), step.toFloat(), linePaint)
                canvas.drawText("y=$step", 8f, step - 6f, labelPaint)
            }
            // Zai v0.2.7 optimal compression: maxSide = 840, JPEG Q = 62 (~45% faster transfer!)
            val maxSide = 840
            val scale = minOf(1f, maxSide.toFloat() / maxOf(copy.width, copy.height))
            val small = if (scale < 1f) {
                Bitmap.createScaledBitmap(copy, (copy.width * scale).toInt(), (copy.height * scale).toInt(), true)
            } else {
                copy
            }
            val out = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 62, out)
            if (small !== copy) small.recycle()
            copy.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            bmp.recycle()
        }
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
