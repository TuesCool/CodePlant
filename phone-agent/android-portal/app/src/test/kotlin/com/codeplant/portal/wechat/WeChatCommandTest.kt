package com.codeplant.portal.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatCommandTest {

    @Test
    fun `send without colon returns null for LLM parsing`() {
        assertNull(WeChatCommand.parse("给张三发微信说晚上见"))
    }

    @Test
    fun `send strips wechat friend prefix cleanly`() {
        val cmd = WeChatCommand.parse("给微信好友张三发消息：好")
        assertTrue(cmd is ParsedWeChatCommand.SendText)
        cmd as ParsedWeChatCommand.SendText
        assertEquals("张三", cmd.target)
        assertEquals("好", cmd.message)
    }

    @Test
    fun `wechat prefix call parses target without prefix`() {
        val cmd = WeChatCommand.parse("微信给张三打电话")
        assertTrue(cmd is ParsedWeChatCommand.Call)
        cmd as ParsedWeChatCommand.Call
        assertEquals("张三", cmd.target)
        assertEquals(CallChannel.WECHAT_UNSPECIFIED, cmd.channel)
    }

    @Test
    fun `wechat voice call parses correctly`() {
        val cmd = WeChatCommand.parse("给张三打个微信语音")
        assertTrue(cmd is ParsedWeChatCommand.Call)
        cmd as ParsedWeChatCommand.Call
        assertEquals("张三", cmd.target)
        assertEquals(CallChannel.WECHAT_VOICE, cmd.channel)
    }

    @Test
    fun `ambiguous call without wechat or phone number asks user to choose channel`() {
        val cmd = WeChatCommand.parse("给张三打电话")
        assertTrue(cmd is ParsedWeChatCommand.Call)
        cmd as ParsedWeChatCommand.Call
        assertEquals("张三", cmd.target)
        assertEquals(CallChannel.ASK_USER, cmd.channel)
    }

    @Test
    fun `phone number dial routes to cellular`() {
        val cmd = WeChatCommand.parse("拨打电话 13800138000")
        assertTrue(cmd is ParsedWeChatCommand.Call)
        cmd as ParsedWeChatCommand.Call
        assertEquals("13800138000", cmd.target)
        assertEquals(CallChannel.CELLULAR, cmd.channel)
    }

    @Test
    fun `broadcast and voice send return DisabledFeature`() {
        assertTrue(WeChatCommand.parse("群发给 张三, 李四：开会") is ParsedWeChatCommand.DisabledFeature)
        assertTrue(WeChatCommand.parse("给张三发语音：晚上见") is ParsedWeChatCommand.DisabledFeature)
    }
}
