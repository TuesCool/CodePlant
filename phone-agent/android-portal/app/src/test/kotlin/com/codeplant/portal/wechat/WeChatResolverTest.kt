package com.codeplant.portal.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatResolverTest {

    private val zhangSan = Contact(chatTitle = "张三", searchKey = "张三", aliases = listOf("老张"))
    private val zhangSanFeng = Contact(chatTitle = "张三丰", searchKey = "张三丰")
    private val zhangWeiMing = Contact(chatTitle = "张伟明")
    private val zhangMingWei = Contact(chatTitle = "张明伟")
    private val groupA = Contact(chatTitle = "产品项目群", isGroup = true)

    @Test
    fun `zhang san never matches zhang san feng in contact book`() {
        val book = listOf(zhangSanFeng, zhangSan)
        val res = WeChatResolver.resolve("张三", book)
        assertTrue(res is Resolution.Unique)
        assertEquals("张三", (res as Resolution.Unique).contact.chatTitle)
    }

    @Test
    fun `zhang san when only zhang san feng exists resolves as unknown literal`() {
        val res = WeChatResolver.resolve("张三", listOf(zhangSanFeng))
        assertTrue(res is Resolution.Unknown)
        assertEquals("张三", (res as Resolution.Unknown).literal.chatTitle)
    }

    @Test
    fun `duplicate alias or name returns ambiguous`() {
        val dup1 = Contact(chatTitle = "王芳-销售", aliases = listOf("王芳"))
        val dup2 = Contact(chatTitle = "王芳-产品", aliases = listOf("王芳"))
        val res = WeChatResolver.resolve("王芳", listOf(dup1, dup2))
        assertTrue(res is Resolution.Ambiguous)
        assertEquals(2, (res as Resolution.Ambiguous).options.size)
    }

    @Test
    fun `isSameChat rejects prefix and anagram mismatches`() {
        assertFalse(WeChatResolver.isSameChat(zhangSan, "张三丰"))
        assertFalse(WeChatResolver.isSameChat(zhangWeiMing, "张明伟"))
        assertFalse(WeChatResolver.isSameChat(zhangSan, "张三: 明天开会"))
        assertTrue(WeChatResolver.isSameChat(zhangSan, "张三"))
    }

    @Test
    fun `isSameChat allows group member count suffix only for groups`() {
        assertTrue(WeChatResolver.isSameChat(groupA, "产品项目群(12)"))
        assertTrue(WeChatResolver.isSameChat(groupA, "产品项目群（8）"))
        assertFalse(WeChatResolver.isSameChat(zhangSan, "张三(2)"))
    }

    @Test
    fun `pickRow selects unique exact match and rejects duplicates`() {
        val rows = listOf(
            "row_preview" to "张三: 明天开会",
            "row_other" to "张三丰",
            "row_exact" to "张三",
        )
        assertEquals("row_exact", WeChatResolver.pickRow(zhangSan, rows))

        val dupRows = listOf("r1" to "张三", "r2" to "张三")
        assertNull(WeChatResolver.pickRow(zhangSan, dupRows))
    }
}
