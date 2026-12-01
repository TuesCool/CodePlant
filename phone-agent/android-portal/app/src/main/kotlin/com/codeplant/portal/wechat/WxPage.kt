package com.codeplant.portal.wechat

/**
 * Pure normalized UI node snapshot (coordinates are relative 0f..1f).
 */
data class UiNode(
    val label: String,
    val cx: Float,
    val cy: Float,
    val editable: Boolean = false,
    val clickable: Boolean = false,
    val selected: Boolean = false,
    val viewId: String = "",
    val className: String = "",
    val text: String = "",
    val desc: String = "",
)

enum class WxPage {
    NOT_WECHAT,
    UNREADABLE,
    MAIN,
    SEARCH,
    CHAT,
    MORE_PANEL,
    UNKNOWN,
}

/**
 * Four-state honest execution outcome (never fakes success, never auto-retries after tapping Send).
 */
enum class Outcome(val labelZh: String) {
    VERIFIED("已验证成功"),
    UNVERIFIED("已发起未确认"),
    NEEDS_USER("等你操作"),
    FAILED("失败"),
}

data class WxSnapshot(
    val pkg: String,
    val page: WxPage,
    val title: String = "",
    val onChatsTab: Boolean = false,
    val searchText: String = "",
    val inputText: String = "",
    val bubbles: List<String> = emptyList(),
    val fingerprint: String = "",
    val nodes: List<UiNode> = emptyList(),
)

/**
 * Configurable WeChat page classifier (C07).
 * Anchor sets can be tuned from real-device node exports without rewriting navigation logic.
 */
object WxPageClassifier {

    const val WECHAT_PKG = "com.tencent.mm"

    val defaultTabs = setOf("微信", "通讯录", "发现", "我")
    val defaultMorePanelLabels = setOf("相册", "拍摄", "视频通话", "语音通话", "位置", "红包", "文件")

    fun classify(
        pkg: String,
        nodes: List<UiNode>,
        tabs: Set<String> = defaultTabs,
        panelLabels: Set<String> = defaultMorePanelLabels,
    ): WxPage {
        if (pkg != WECHAT_PKG) return WxPage.NOT_WECHAT
        if (nodes.count { it.label.isNotEmpty() } < 3) return WxPage.UNREADABLE

        val tabHits = nodes
            .filter { it.cy > 0.88f && it.label in tabs }
            .map { it.label }
            .distinct()
            .size
        if (tabHits >= 3) return WxPage.MAIN

        val panelHits = nodes
            .filter { it.cy > 0.55f && it.label in panelLabels }
            .map { it.label }
            .distinct()
            .size
        if (panelHits >= 2) return WxPage.MORE_PANEL

        val topSearchEdit = nodes.any { it.editable && it.cy < 0.15f }
        if (topSearchEdit) return WxPage.SEARCH

        val bottomInput = nodes.any { it.cy > 0.45f && (it.editable || it.label == "按住 说话") }
        if (bottomInput) return WxPage.CHAT

        return WxPage.UNKNOWN
    }

    /**
     * Health check on WeChat main page: verifies at least 3 bottom nav tab labels are readable.
     */
    fun isMainPageHealthy(pkg: String, nodes: List<UiNode>, tabs: Set<String> = defaultTabs): Boolean {
        if (pkg != WECHAT_PKG) return false
        val tabHits = nodes
            .filter { it.cy > 0.88f && it.label in tabs }
            .map { it.label }
            .distinct()
            .size
        return tabHits >= 3
    }
}
