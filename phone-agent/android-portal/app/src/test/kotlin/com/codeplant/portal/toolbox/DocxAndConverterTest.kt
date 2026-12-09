package com.codeplant.portal.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class DocxAndConverterTest {

    @Test
    fun markdownToDocxAndBack_preservesHeadingsListsAndTables() {
        val md = """
            # 测试标题

            这是一段中文正文内容，包含标点符号。

            - 第一条待办
            - 第二条待办

            | 项目 | 状态 | 备注 |
            | --- | --- | --- |
            | 语音转文字 | 已完成 | 支持离线 |
            | 格式转换 | 运行中 | PDF/MD/DOCX/CSV |
        """.trimIndent()

        val (docxBytes, _) = DocumentConverterEngine.convertBytes(
            md.toByteArray(StandardCharsets.UTF_8),
            "md",
            "docx",
            "测试",
        )
        assertTrue("DOCX zip should start with PK", docxBytes[0] == 'P'.code.toByte() && docxBytes[1] == 'K'.code.toByte())

        val (_, roundTripMd) = DocumentConverterEngine.convertBytes(docxBytes, "docx", "md", "测试")
        assertTrue(roundTripMd.contains("# 测试标题"))
        assertTrue(roundTripMd.contains("这是一段中文正文内容"))
        assertTrue(roundTripMd.contains("第一条待办"))
        assertTrue(roundTripMd.contains("| 语音转文字 | 已完成 | 支持离线 |"))
    }

    @Test
    fun csvAndMarkdownTable_roundTripsQuotesCommasAndUtf8Bom() {
        val csv = "\uFEFF姓名,描述,分数\n张三,\"包含,逗号和\"\"引号\"\"\",98\n李四,普通内容,85\n"
        val (mdBytes, mdPreview) = DocumentConverterEngine.convertBytes(
            csv.toByteArray(StandardCharsets.UTF_8),
            "csv",
            "md",
            "成绩表",
        )
        assertTrue(mdPreview.contains("| 姓名 | 描述 | 分数 |"))
        assertTrue(mdPreview.contains("包含,逗号和\"引号\""))

        val (csvBytes, _) = DocumentConverterEngine.convertBytes(mdBytes, "md", "csv", "成绩表")
        val csvOut = csvBytes.toString(StandardCharsets.UTF_8)
        assertTrue(csvOut.startsWith("\uFEFF"))
        val reparsed = DocumentConverterEngine.parseCsv(csvOut)
        val tbl = reparsed.blocks.first() as DocBlock.Table
        assertEquals(3, tbl.rows.size)
        assertEquals("包含,逗号和\"引号\"", tbl.rows[1][1])
    }
}
