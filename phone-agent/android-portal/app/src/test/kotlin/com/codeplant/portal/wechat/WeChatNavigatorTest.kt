package com.codeplant.portal.wechat

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatNavigatorTest {

    private class FakeWxDevice(
        var current: WxSnapshot,
        private val rowsByPage: Map<WxPage, List<String>> = emptyMap(),
        private val deliverBubbleOnSend: Boolean = true,
        private val backTarget: WxSnapshot? = null,
    ) : WxDevice {
        var searchTappedInWrongChat = false
        var sendTapCount = 0
        var backCount = 0

        override suspend fun observe(): WxSnapshot = current

        override suspend fun launchWeChat(): Boolean {
            current = WxSnapshot(WxPageClassifier.WECHAT_PKG, WxPage.MAIN, onChatsTab = true, fingerprint = "main:chats")
            return true
        }

        override suspend fun back(): Boolean {
            backCount++
            current = backTarget ?: WxSnapshot(WxPageClassifier.WECHAT_PKG, WxPage.MAIN, onChatsTab = true, fingerprint = "main:back:$backCount")
            return true
        }

        override suspend fun tapChatsTab(): Boolean {
            current = current.copy(onChatsTab = true, fingerprint = "main:chats")
            return true
        }

        override suspend fun tapSearch(): Boolean {
            if (current.page == WxPage.CHAT || current.page == WxPage.MORE_PANEL) {
                searchTappedInWrongChat = true
                return false
            }
            current = WxSnapshot(WxPageClassifier.WECHAT_PKG, WxPage.SEARCH, searchText = "", fingerprint = "search:empty")
            return true
        }

        override suspend fun typeSearch(query: String): Boolean {
            current = current.copy(searchText = query, fingerprint = "search:$query")
            return true
        }

        override suspend fun tapExactRow(target: Contact): Boolean {
            val rows = rowsByPage[current.page].orEmpty().map { it to it }
            val hit = WeChatResolver.pickRow(target, rows) ?: return false
            current = WxSnapshot(WxPageClassifier.WECHAT_PKG, WxPage.CHAT, title = hit, fingerprint = "chat:$hit")
            return true
        }

        override suspend fun typeChat(text: String): Boolean {
            current = current.copy(inputText = text, fingerprint = "chat:${current.title}:typed")
            return true
        }

        override suspend fun tapSend(): Boolean {
            sendTapCount++
            if (deliverBubbleOnSend) {
                val txt = current.inputText
                current = current.copy(
                    inputText = "",
                    bubbles = current.bubbles + txt,
                    fingerprint = "chat:${current.title}:sent:${current.bubbles.size + 1}",
                )
            }
            return true
        }

        override suspend fun settle() = Unit
    }

    @Test
    fun `wrong chat backs out to main then searches and verifies send`() = runTest {
        val target = Contact("张三")
        val dev = FakeWxDevice(
            current = WxSnapshot(WxPageClassifier.WECHAT_PKG, WxPage.CHAT, title = "张三丰", fingerprint = "chat:张三丰"),
            rowsByPage = mapOf(
                WxPage.MAIN to listOf("张三丰", "李四"),
                WxPage.SEARCH to listOf("张三丰", "张三"),
            ),
        )
        val nav = WeChatNavigator(dev)
        val report = nav.send(target, "晚上见")

        assertEquals(Outcome.VERIFIED, report.outcome)
        assertFalse(dev.searchTappedInWrongChat)
        assertEquals(1, dev.backCount)
        assertEquals(1, dev.sendTapCount)
    }

    @Test
    fun `existing draft in input box is never overwritten`() = runTest {
        val target = Contact("文件传输助手")
        val dev = FakeWxDevice(
            current = WxSnapshot(
                WxPageClassifier.WECHAT_PKG,
                WxPage.CHAT,
                title = "文件传输助手",
                inputText = "我还没写完的草稿",
                fingerprint = "chat:draft",
            ),
        )
        val report = WeChatNavigator(dev).send(target, "新消息")

        assertEquals(Outcome.NEEDS_USER, report.outcome)
        assertEquals(0, dev.sendTapCount)
        assertEquals("我还没写完的草稿", dev.current.inputText)
    }

    @Test
    fun `unconfirmed send returns UNVERIFIED and never retries`() = runTest {
        val target = Contact("文件传输助手")
        val dev = FakeWxDevice(
            current = WxSnapshot(WxPageClassifier.WECHAT_PKG, WxPage.CHAT, title = "文件传输助手", fingerprint = "chat:ok"),
            deliverBubbleOnSend = false,
        )
        val report = WeChatNavigator(dev).send(target, "断网测试")

        assertEquals(Outcome.UNVERIFIED, report.outcome)
        assertEquals(1, dev.sendTapCount)
    }

    @Test
    fun `unreadable page exits immediately as Unreadable`() = runTest {
        val dev = FakeWxDevice(
            current = WxSnapshot(WxPageClassifier.WECHAT_PKG, WxPage.UNREADABLE, fingerprint = "unreadable"),
        )
        val navRes = WeChatNavigator(dev).openChat(Contact("文件传输助手"))
        assertTrue(navRes is NavResult.Unreadable)
    }

    @Test
    fun `stuck identical screen stops after 3 consecutive observations`() = runTest {
        val stuckSnap = WxSnapshot(WxPageClassifier.WECHAT_PKG, WxPage.UNKNOWN, fingerprint = "popup:stuck")
        val dev = FakeWxDevice(current = stuckSnap, backTarget = stuckSnap)
        val navRes = WeChatNavigator(dev).openChat(Contact("文件传输助手"))
        assertTrue(navRes is NavResult.Stopped)
        assertEquals(3, (navRes as NavResult.Stopped).trace.size)
    }

    @Test
    fun `semi auto call opens exact chat and returns NEEDS_USER`() = runTest {
        val target = Contact("张三")
        val dev = FakeWxDevice(
            current = WxSnapshot(WxPageClassifier.WECHAT_PKG, WxPage.MAIN, onChatsTab = true, fingerprint = "main"),
            rowsByPage = mapOf(WxPage.MAIN to listOf("张三")),
        )
        val report = WeChatNavigator(dev).openChatForSemiAutoCall(target, "微信语音通话")
        assertEquals(Outcome.NEEDS_USER, report.outcome)
        assertEquals("张三", dev.current.title)
    }
}
