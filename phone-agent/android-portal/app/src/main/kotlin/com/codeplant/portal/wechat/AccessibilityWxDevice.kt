package com.codeplant.portal.wechat

import com.codeplant.portal.accessibility.PortalAccessibilityService
import kotlinx.coroutines.delay

/**
 * Android AccessibilityService adapter implementing [WxDevice] (C07/C08).
 *
 * Guarantees:
 * - Hard package filter: ONLY reads windows belonging to `com.tencent.mm` (ignores split-screen/overlays).
 * - Uses [WeChatResolver.pickRow] for every contact/group click — NEVER fuzzy matches.
 * - Records live snapshots to [WeChatDiagnostics] for one-click diagnosis export.
 */
class AccessibilityWxDevice(
    private val a11y: PortalAccessibilityService,
    private val launchWeChatFn: () -> Boolean,
) : WxDevice {

    private val navHeaderExcludes = setOf("返回", "搜索", "更多", "更多功能按钮", "聊天信息", "通讯录", "发现", "我")

    override suspend fun observe(): WxSnapshot {
        val (pkg, nodes) = a11y.captureStrictWeChatNodes()
        val page = WxPageClassifier.classify(pkg, nodes)

        val title = extractHeaderTitle(page, nodes)
        val onChatsTab = if (page == WxPage.MAIN) {
            nodes.any { it.cy > 0.88f && it.label == "微信" && it.selected } ||
                nodes.any { it.cy < 0.14f && (it.label == "微信" || it.label.startsWith("微信(") || it.label.startsWith("微信（")) }
        } else {
            false
        }

        val searchText = if (page == WxPage.SEARCH) {
            nodes.firstOrNull { it.editable && it.cy < 0.15f }?.text.orEmpty()
        } else {
            ""
        }

        val inputText = if (page == WxPage.CHAT || page == WxPage.MORE_PANEL) {
            nodes.firstOrNull { it.editable && it.cy > 0.45f }?.text.orEmpty()
        } else {
            ""
        }

        val bubbles = if (page == WxPage.CHAT || page == WxPage.MORE_PANEL) {
            nodes
                .filter { !it.editable && it.cy in 0.14f..0.84f && it.text.isNotBlank() }
                .map { it.text.trim() }
        } else {
            emptyList()
        }

        val fp = buildString {
            append(pkg).append('|').append(page.name).append('|').append(title)
            append('|').append(onChatsTab).append('|').append(searchText).append('|').append(inputText)
            append('|').append(nodes.size)
            append('|').append(nodes.take(12).joinToString(",") { "${it.label}@${(it.cy * 20).toInt()}" })
        }

        val snap = WxSnapshot(
            pkg = pkg,
            page = page,
            title = title,
            onChatsTab = onChatsTab,
            searchText = searchText,
            inputText = inputText,
            bubbles = bubbles,
            fingerprint = fp,
            nodes = nodes,
        )
        WeChatDiagnostics.recordSnapshot(snap)
        return snap
    }

    override suspend fun launchWeChat(): Boolean {
        val ok = launchWeChatFn()
        if (ok) delay(1_100L)
        return ok
    }

    override suspend fun back(): Boolean {
        val ok = a11y.pressSystemKey("back")
        delay(550L)
        return ok
    }

    override suspend fun tapChatsTab(): Boolean {
        val (_, nodes) = a11y.captureStrictWeChatNodes()
        val tab = nodes.firstOrNull { it.cy > 0.88f && it.label == "微信" } ?: return false
        return tapNormalized(tab.cx, tab.cy)
    }

    override suspend fun tapSearch(): Boolean {
        val (_, nodes) = a11y.captureStrictWeChatNodes()
        val searchNode = nodes.firstOrNull {
            it.cy in 0.02f..0.15f && !it.editable &&
                (it.label == "搜索" || it.desc == "搜索" || it.label.contains("搜索"))
        } ?: return false
        return tapNormalized(searchNode.cx, searchNode.cy)
    }

    override suspend fun typeSearch(query: String): Boolean {
        return a11y.writeStrictWeChatEditText(topSearchBox = true, text = query)
    }

    override suspend fun tapExactRow(target: Contact): Boolean {
        val (pkg, nodes) = a11y.captureStrictWeChatNodes()
        if (pkg != WxPageClassifier.WECHAT_PKG) return false
        val page = WxPageClassifier.classify(pkg, nodes)
        val minY = if (page == WxPage.SEARCH) 0.14f else 0.12f
        val maxY = if (page == WxPage.SEARCH) 0.86f else 0.87f

        val skipHeaders = setOf("联系人", "群聊", "最常使用", "功能", "聊天记录", "搜一搜", "网络查找", "查找微信号", "更多联系人", "更多群聊")
        val candidates = nodes
            .filter { !it.editable && it.cy in minY..maxY && it.label.isNotEmpty() && it.label !in skipHeaders }
            .distinctBy { "${it.label}:${(it.cy * 22).toInt()}" }
            .map { it to it.label }

        val picked = WeChatResolver.pickRow(target, candidates) ?: return false
        return tapNormalized(picked.cx, picked.cy)
    }

    override suspend fun typeChat(text: String): Boolean {
        return a11y.writeStrictWeChatEditText(topSearchBox = false, text = text)
    }

    override suspend fun tapSend(): Boolean {
        val (pkg, nodes) = a11y.captureStrictWeChatNodes()
        if (pkg != WxPageClassifier.WECHAT_PKG) return false
        val sendBtn = nodes.firstOrNull {
            !it.editable && it.cy > 0.45f && it.cx > 0.72f && (it.label == "发送" || it.desc == "发送")
        } ?: return false
        return tapNormalized(sendBtn.cx, sendBtn.cy)
    }

    override suspend fun settle() {
        a11y.awaitSettled(quietMs = 360L, timeoutMs = 1_600L)
        delay(220L)
    }

    private suspend fun tapNormalized(cx: Float, cy: Float): Boolean {
        val (w, h) = a11y.screenDims()
        return a11y.tap(cx * w, cy * h, 60L)
    }

    private fun extractHeaderTitle(page: WxPage, nodes: List<UiNode>): String {
        if (page != WxPage.CHAT && page != WxPage.MORE_PANEL) return ""
        return nodes
            .filter {
                !it.editable &&
                    it.cy in 0.02f..0.14f &&
                    it.cx in 0.13f..0.82f &&
                    it.label.isNotBlank() &&
                    it.label !in navHeaderExcludes &&
                    !it.label.matches(Regex("^\\d{1,2}:\\d{2}$"))
            }
            .minByOrNull { it.cx }
            ?.label
            ?.trim()
            .orEmpty()
    }
}
