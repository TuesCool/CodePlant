package com.codeplant.portal.qq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QqParserTest {

    @Test
    fun parseGroupFileNotificationExtractsNameFormatAndSource() {
        val parsed = QqParser.parseNotification(
            packageName = QqParser.QQ_PKG,
            rawTitle = "硬件项目研发群 (3条新消息)",
            rawText = "李工: [文件] 电源原理图_v2.pdf",
        )
        assertNotNull(parsed)
        assertTrue(parsed!!.isGroup)
        assertEquals("硬件项目研发群", parsed.chatName)
        assertEquals("李工", parsed.sender)
        assertNotNull(parsed.detectedFile)
        assertEquals("电源原理图_v2.pdf", parsed.detectedFile!!.fileName)
        assertEquals("PDF", parsed.detectedFile!!.fileExt)
        assertEquals("PDF文档", parsed.detectedFile!!.fileCategory)
    }

    @Test
    fun parsePrivateFileNotificationExtractsCadFormat() {
        val parsed = QqParser.parseNotification(
            packageName = QqParser.TIM_PKG,
            rawTitle = "[2条] 张三",
            rawText = "发来一个文件：机械臂支架.step",
        )
        assertNotNull(parsed)
        assertFalse(parsed!!.isGroup)
        assertEquals("张三", parsed.chatName)
        assertEquals("张三", parsed.sender)
        assertEquals("机械臂支架.step", parsed.detectedFile?.fileName)
        assertEquals("STEP", parsed.detectedFile?.fileExt)
        assertEquals("工程/硬件图纸", parsed.detectedFile?.fileCategory)
    }

    @Test
    fun parseGroupMentionAndSelfEchoProtection() {
        val mention = QqParser.parseNotification(
            packageName = QqParser.QQ_PKG,
            rawTitle = "产品评审群",
            rawText = "[有人@我] 王经理: 麻烦发一下最新报价表.xlsx",
        )
        assertNotNull(mention)
        assertTrue(mention!!.isGroup)
        assertTrue(mention.mentionsMe)
        assertEquals("XLSX", mention.detectedFile?.fileExt)

        val selfMsg = QqParser.parseNotification(
            packageName = QqParser.QQ_PKG,
            rawTitle = "产品评审群",
            rawText = "我的昵称: 好的收到",
            selfAliases = setOf("我的昵称"),
        )
        assertNotNull(selfMsg)
        assertTrue(selfMsg!!.isSelfEcho)
    }

    @Test
    fun evaluateAutoReplyEnforcesWhitelistCooldownAndKeywordRules() {
        val parsed = QqParser.parseNotification(
            packageName = QqParser.QQ_PKG,
            rawTitle = "老王",
            rawText = "在吗，帮我看下文档",
        )!!
        val rules = listOf(QqReplyRule(1L, "在吗", "在的，请直说～", "private", true))

        // 1. Disabled -> Skip
        val dDisabled = QqParser.evaluateAutoReply(parsed, false, "老王", true, 30, 0L, 100_000L, rules)
        assertTrue(dDisabled is QqAutoReplyDecision.Skip)

        // 2. Enabled + Whitelisted + Rule match -> Allow
        val dAllow = QqParser.evaluateAutoReply(parsed, true, "老王, 李四", true, 30, 0L, 100_000L, rules)
        assertTrue(dAllow is QqAutoReplyDecision.Allow)
        assertEquals("在的，请直说～", (dAllow as QqAutoReplyDecision.Allow).matchedRule?.replyText)

        // 3. Cooldown active -> Skip (prevents reply loop!)
        val dCooldown = QqParser.evaluateAutoReply(parsed, true, "老王", true, 30, 90_000L, 100_000L, rules)
        assertTrue(dCooldown is QqAutoReplyDecision.Skip)

        // 4. Not in whitelist -> Skip
        val dNotWl = QqParser.evaluateAutoReply(parsed, true, "李四", true, 30, 0L, 100_000L, rules)
        assertTrue(dNotWl is QqAutoReplyDecision.Skip)
    }

    @Test
    fun localFileMatchingAndDeepLinkGeneration() {
        assertTrue(QqParser.matchLocalFileToNotification("架构评审(1).pdf", "架构评审.pdf"))
        assertFalse(QqParser.matchLocalFileToNotification("a.txt", "b.pdf"))

        assertEquals(
            "mqqapi://card/show_pslcard?src_type=internal&version=1&card_type=group&uin=123456789",
            QqParser.buildQqDeepLink("123456789", isGroup = true),
        )
        assertEquals(
            "mqqwpa://im/chat?chat_type=wpa&uin=987654321",
            QqParser.buildQqDeepLink("987654321", isGroup = false),
        )
        assertNull(QqParser.buildQqDeepLink("12", isGroup = false))
    }
}
