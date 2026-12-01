package com.codeplant.portal.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WxPageTest {

    private val wx = WxPageClassifier.WECHAT_PKG

    @Test
    fun `non wechat package classified as NOT_WECHAT`() {
        val nodes = listOf(UiNode("微信", 0.1f, 0.95f), UiNode("通讯录", 0.35f, 0.95f), UiNode("发现", 0.65f, 0.95f))
        assertEquals(WxPage.NOT_WECHAT, WxPageClassifier.classify("com.miui.home", nodes))
    }

    @Test
    fun `fewer than 3 labeled nodes classified as UNREADABLE`() {
        val nodes = listOf(UiNode("", 0.5f, 0.5f), UiNode("返回", 0.08f, 0.06f), UiNode("微信", 0.2f, 0.06f))
        assertEquals(WxPage.UNREADABLE, WxPageClassifier.classify(wx, nodes))
    }

    @Test
    fun `main tabs classified as MAIN and passes health check`() {
        val nodes = listOf(
            UiNode("微信", 0.12f, 0.94f),
            UiNode("通讯录", 0.37f, 0.94f),
            UiNode("发现", 0.62f, 0.94f),
            UiNode("我", 0.87f, 0.94f),
        )
        assertEquals(WxPage.MAIN, WxPageClassifier.classify(wx, nodes))
        assertTrue(WxPageClassifier.isMainPageHealthy(wx, nodes))
    }

    @Test
    fun `top editable classified as SEARCH`() {
        val nodes = listOf(
            UiNode("搜索", 0.5f, 0.08f, editable = true),
            UiNode("取消", 0.9f, 0.08f),
            UiNode("搜索指定内容", 0.5f, 0.3f),
        )
        assertEquals(WxPage.SEARCH, WxPageClassifier.classify(wx, nodes))
    }

    @Test
    fun `bottom editable classified as CHAT`() {
        val nodes = listOf(
            UiNode("返回", 0.08f, 0.06f),
            UiNode("文件传输助手", 0.35f, 0.06f),
            UiNode("", 0.45f, 0.93f, editable = true),
            UiNode("更多功能按钮", 0.92f, 0.93f),
        )
        assertEquals(WxPage.CHAT, WxPageClassifier.classify(wx, nodes))
    }

    @Test
    fun `more panel with album and camera classified as MORE_PANEL`() {
        val nodes = listOf(
            UiNode("文件传输助手", 0.35f, 0.06f),
            UiNode("", 0.45f, 0.58f, editable = true),
            UiNode("相册", 0.15f, 0.72f),
            UiNode("拍摄", 0.40f, 0.72f),
            UiNode("视频通话", 0.65f, 0.72f),
        )
        assertEquals(WxPage.MORE_PANEL, WxPageClassifier.classify(wx, nodes))
        assertFalse(WxPageClassifier.isMainPageHealthy(wx, nodes))
    }
}
