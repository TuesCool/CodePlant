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

    private fun collectCandidateRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenHashes = HashSet<Int>()

        fun addRoot(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val key = System.identityHashCode(node)
            if (seenHashes.add(key)) roots.add(node)
        }

        // Prefer active TYPE_APPLICATION windows from multi-window list (critical for WeChat & HyperOS!)
        val winList = runCatching { windows }.getOrNull().orEmpty()
        val appWindows = winList
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { w ->
                var score = 0
                if (w.isActive) score += 10
                if (w.isFocused) score += 8
                val pkg = runCatching { w.root?.packageName?.toString() }.getOrNull().orEmpty()
                if (pkg.isNotEmpty() && pkg == lastForegroundPackage) score += 6
                if (pkg == "com.tencent.mm") score += 4
                score
            }

        for (w in appWindows) {
            runCatching { addRoot(w.root) }
        }

        // Include IME window if visible (for keyboard send/search keys)
        for (w in winList.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) {
            runCatching { addRoot(w.root) }
        }

        // Always fallback to rootInActiveWindow if nothing collected
        if (roots.isEmpty()) {
            runCatching { addRoot(rootInActiveWindow) }
        }
        return roots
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
        val deadlineMs = System.currentTimeMillis() + 1_400L
        val dedup = HashSet<String>()

        try {
            for (root in roots) {
                if (out.size >= 140 || visited[0] >= 900 || System.currentTimeMillis() > deadlineMs) break
                collectNodes(root, screenWidth, screenHeight, out, 0, visited, deadlineMs, dedup)
            }
        } finally {
            for (root in roots) {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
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
        if (node == null || depth > 22 || out.size >= 140) return
        if (visited[0]++ >= 900 || System.currentTimeMillis() > deadlineMs) return

        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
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
            if (out.size >= 140 || visited[0] >= 900 || System.currentTimeMillis() > deadlineMs) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectNodes(child, w, h, out, depth + 1, visited, deadlineMs, dedup)
            @Suppress("DEPRECATION")
            runCatching { child.recycle() }
        }
    }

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
            kotlinx.coroutines.delay(240L)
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
                kotlinx.coroutines.delay(140L)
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
            for (r in roots) {
                @Suppress("DEPRECATION")
                runCatching { r.recycle() }
            }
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
