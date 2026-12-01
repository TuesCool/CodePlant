package com.codeplant.portal.wechat

/**
 * Abstract device interface for deterministic WeChat state-machine navigation and unit testing (C07).
 */
interface WxDevice {
    suspend fun observe(): WxSnapshot
    suspend fun launchWeChat(): Boolean
    suspend fun back(): Boolean
    suspend fun tapChatsTab(): Boolean
    suspend fun tapSearch(): Boolean
    suspend fun typeSearch(query: String): Boolean
    suspend fun tapExactRow(target: Contact): Boolean
    suspend fun typeChat(text: String): Boolean
    suspend fun tapSend(): Boolean
    suspend fun settle()
}

sealed interface NavResult {
    data class Opened(val trace: List<WxPage>) : NavResult
    data class Unreadable(val trace: List<WxPage>) : NavResult
    data class Stopped(val reason: String, val trace: List<WxPage>) : NavResult
}

data class SendReport(
    val outcome: Outcome,
    val detail: String,
    val trace: List<WxPage>,
)

/**
 * Single unified WeChat state-machine navigator & post-condition verifier (C07).
 *
 * Key safety invariants:
 * - Always classifies current page BEFORE taking any action.
 * - Never searches inside a wrong chat room (exits via [WxDevice.back] first).
 * - Hard limit of [maxSteps] (default 8) and 3 consecutive identical fingerprints -> stops cleanly.
 * - Never overwrites a non-empty chat input draft.
 * - Only returns [Outcome.VERIFIED] when input clears AND matching bubble count increases within 6 checks.
 * - Once Send has been tapped, NEVER auto-retries (returns [Outcome.UNVERIFIED] if unconfirmed).
 */
class WeChatNavigator(
    private val dev: WxDevice,
    private val maxSteps: Int = 8,
) {

    suspend fun openChat(target: Contact): NavResult {
        val trace = mutableListOf<WxPage>()
        var lastFp = ""
        var unchanged = 0
        var listTried = false

        repeat(maxSteps) {
            val s = dev.observe()
            trace += s.page
            unchanged = if (s.fingerprint.isNotEmpty() && s.fingerprint == lastFp) unchanged + 1 else 0
            lastFp = s.fingerprint
            if (unchanged >= 2) {
                return NavResult.Stopped("同一页面连续 3 次没有变化，已安全停止", trace)
            }

            when (s.page) {
                WxPage.NOT_WECHAT -> {
                    if (!dev.launchWeChat()) {
                        return NavResult.Stopped("拉起微信失败，请检查「后台弹出界面」权限", trace)
                    }
                }
                WxPage.UNREADABLE -> return NavResult.Unreadable(trace)
                WxPage.CHAT, WxPage.MORE_PANEL -> {
                    if (WeChatResolver.isSameChat(target, s.title)) {
                        return NavResult.Opened(trace)
                    } else {
                        dev.back() // Wrong chat: back out first, NEVER look for Search inside a chat!
                    }
                }
                WxPage.MAIN -> when {
                    !s.onChatsTab -> dev.tapChatsTab()
                    !listTried && dev.tapExactRow(target) -> listTried = true
                    !dev.tapSearch() -> return NavResult.Stopped("微信主页未找到顶部搜索入口", trace)
                }
                WxPage.SEARCH -> {
                    if (s.searchText.trim() != target.searchKey.trim()) {
                        if (!dev.typeSearch(target.searchKey)) {
                            return NavResult.Stopped("搜索页写入关键词失败", trace)
                        }
                    } else {
                        if (!dev.tapExactRow(target)) {
                            return NavResult.Stopped("搜索结果中未找到唯一匹配「${target.chatTitle}」", trace)
                        }
                    }
                }
                WxPage.UNKNOWN -> dev.back()
            }
            dev.settle()
        }
        return NavResult.Stopped("超过导航步数上限（$maxSteps 步），已安全停止", trace)
    }

    suspend fun send(target: Contact, text: String): SendReport {
        val navRes = openChat(target)
        val trace = when (navRes) {
            is NavResult.Opened -> navRes.trace.toMutableList()
            is NavResult.Unreadable -> return SendReport(
                Outcome.NEEDS_USER,
                "微信界面节点不可读，已退出自动控屏并准备转交半自动通道",
                navRes.trace,
            )
            is NavResult.Stopped -> return SendReport(
                Outcome.NEEDS_USER,
                navRes.reason,
                navRes.trace,
            )
        }

        val opened = dev.observe()
        trace += opened.page
        if (!ready(opened, target)) {
            return SendReport(Outcome.NEEDS_USER, "进入会话后标题核对不一致（当前：${opened.title.ifBlank { "未知" }}），已停止输入", trace)
        }
        if (opened.inputText.isNotEmpty()) {
            return SendReport(Outcome.NEEDS_USER, "检测到输入框已有未发送草稿，为避免覆盖已暂停交由你处理", trace)
        }

        if (!dev.typeChat(text)) {
            return SendReport(Outcome.FAILED, "向聊天输入框写入消息失败", trace)
        }
        dev.settle()

        val typed = dev.observe()
        trace += typed.page
        if (!ready(typed, target) || typed.inputText != text) {
            return SendReport(Outcome.NEEDS_USER, "写入后核对标题或输入框文本不一致，已停止点击发送", trace)
        }

        val beforeCount = typed.bubbles.count { it == text }
        if (!dev.tapSend()) {
            return SendReport(Outcome.FAILED, "未找到或未能点击「发送」按钮", trace)
        }

        // Post-condition verification: wait up to 6 cycles (~3s). NEVER auto-retry after tapping Send!
        repeat(6) {
            dev.settle()
            val after = dev.observe()
            if (ready(after, target) && after.inputText.isEmpty() && after.bubbles.count { it == text } > beforeCount) {
                return SendReport(Outcome.VERIFIED, "已验证发送至「${target.chatTitle}」（输入框已清空且消息气泡已出现）", trace)
            }
        }
        return SendReport(
            Outcome.UNVERIFIED,
            "已点击发送但未观测到气泡确认（可能断网或延迟），为防止重复发送不会自动重试，请到微信确认",
            trace,
        )
    }

    /**
     * Stage-1 Semi-Auto WeChat Call: opens & verifies the exact target chat page,
     * then hands over to the user to tap '+' -> Voice/Video Call (zero false success!).
     */
    suspend fun openChatForSemiAutoCall(target: Contact, callKindZh: String): SendReport {
        val navRes = openChat(target)
        return when (navRes) {
            is NavResult.Opened -> {
                val snap = dev.observe()
                if (ready(snap, target)) {
                    SendReport(
                        Outcome.NEEDS_USER,
                        "已打开并核对「${target.chatTitle}」聊天页，请你手动点击右下角「+」发起$callKindZh",
                        navRes.trace,
                    )
                } else {
                    SendReport(
                        Outcome.NEEDS_USER,
                        "当前页面标题核对未通过（${snap.title.ifBlank { "未知" }}），请你手动进入「${target.chatTitle}」发起$callKindZh",
                        navRes.trace,
                    )
                }
            }
            is NavResult.Unreadable -> SendReport(
                Outcome.NEEDS_USER,
                "微信节点不可读，请你手动打开「${target.chatTitle}」发起$callKindZh",
                navRes.trace,
            )
            is NavResult.Stopped -> SendReport(
                Outcome.NEEDS_USER,
                "${navRes.reason}；请你手动进入「${target.chatTitle}」发起$callKindZh",
                navRes.trace,
            )
        }
    }

    private fun ready(snap: WxSnapshot, target: Contact): Boolean =
        (snap.page == WxPage.CHAT || snap.page == WxPage.MORE_PANEL) &&
            WeChatResolver.isSameChat(target, snap.title)
}
