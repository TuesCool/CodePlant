package com.codeplant.portal.toolbox

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

sealed class DocBlock {
    data class Heading(val level: Int, val text: String) : DocBlock()
    data class Paragraph(val text: String) : DocBlock()
    data class ListItem(val text: String) : DocBlock()
    data class Table(val rows: List<List<String>>) : DocBlock()
}

data class StructuredDoc(
    val title: String,
    val blocks: List<DocBlock>,
)

/**
 * Pure-Kotlin OOXML (.docx) reader and writer requiring zero Apache POI dependencies.
 * Reads paragraphs, headings, and tables from word/document.xml; writes compliant Word ZIP packages.
 */
object DocxCodec {

    fun readDocx(bytes: ByteArray, fallbackTitle: String = "Document"): StructuredDoc {
        var documentXml = ""
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.equals("word/document.xml", ignoreCase = true)) {
                    documentXml = zis.readBytes().toString(StandardCharsets.UTF_8)
                    break
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        if (documentXml.isBlank()) {
            return StructuredDoc(fallbackTitle, listOf(DocBlock.Paragraph("(未能读取到 word/document.xml 内容)")))
        }

        val blocks = mutableListOf<DocBlock>()
        // Scan top-level body children (<w:tbl> or <w:p>)
        val bodyMatch = Regex("<w:body[^>]*>([\\s\\S]*)</w:body>", RegexOption.IGNORE_CASE).find(documentXml)
        val body = bodyMatch?.groupValues?.get(1) ?: documentXml

        var pos = 0
        val len = body.length
        while (pos < len) {
            val nextTbl = body.indexOf("<w:tbl", pos)
            val nextP = body.indexOf("<w:p", pos)
            if (nextTbl < 0 && nextP < 0) break

            val pickTbl = nextTbl >= 0 && (nextP < 0 || nextTbl < nextP)
            if (pickTbl) {
                val endTbl = body.indexOf("</w:tbl>", nextTbl)
                if (endTbl < 0) break
                val tblXml = body.substring(nextTbl, endTbl + 8)
                val rows = parseTableXml(tblXml)
                if (rows.isNotEmpty()) blocks.add(DocBlock.Table(rows))
                pos = endTbl + 8
            } else {
                // Ensure it is <w:p> or <w:p ...>, not <w:pPr> or <w:pBdr>
                val afterTag = body.getOrNull(nextP + 4)
                if (afterTag != null && afterTag != '>' && afterTag != ' ' && afterTag != '/') {
                    pos = nextP + 4
                    continue
                }
                val selfCloseEnd = body.indexOf("/>", nextP)
                val openCloseEnd = body.indexOf(">", nextP)
                if (openCloseEnd < 0) break
                if (selfCloseEnd >= 0 && selfCloseEnd < openCloseEnd) {
                    pos = selfCloseEnd + 2
                    continue
                }
                val endP = body.indexOf("</w:p>", nextP)
                if (endP < 0) break
                val pXml = body.substring(nextP, endP + 6)
                parseParagraphXml(pXml)?.let { blocks.add(it) }
                pos = endP + 6
            }
        }

        val firstHeading = blocks.filterIsInstance<DocBlock.Heading>().firstOrNull()?.text
        return StructuredDoc(title = firstHeading?.ifBlank { fallbackTitle } ?: fallbackTitle, blocks = blocks)
    }

    private fun parseParagraphXml(pXml: String): DocBlock? {
        val text = extractRunsText(pXml).trim()
        if (text.isBlank()) return null
        val styleMatch = Regex("<w:pStyle\\s+w:val=\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(pXml)
        val styleVal = styleMatch?.groupValues?.get(1).orEmpty().lowercase()
        return when {
            styleVal.contains("heading1") || styleVal == "1" || styleVal == "title" -> DocBlock.Heading(1, text)
            styleVal.contains("heading2") || styleVal == "2" -> DocBlock.Heading(2, text)
            styleVal.contains("heading3") || styleVal == "3" -> DocBlock.Heading(3, text)
            pXml.contains("<w:numPr") || styleVal.contains("list") -> DocBlock.ListItem(text)
            else -> DocBlock.Paragraph(text)
        }
    }

    private fun parseTableXml(tblXml: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val trRegex = Regex("<w:tr\\b[^>]*>([\\s\\S]*?)</w:tr>", RegexOption.IGNORE_CASE)
        val tcRegex = Regex("<w:tc\\b[^>]*>([\\s\\S]*?)</w:tc>", RegexOption.IGNORE_CASE)
        for (trMatch in trRegex.findAll(tblXml)) {
            val rowCells = mutableListOf<String>()
            for (tcMatch in tcRegex.findAll(trMatch.groupValues[1])) {
                rowCells.add(extractRunsText(tcMatch.groupValues[1]).replace('\n', ' ').trim())
            }
            if (rowCells.isNotEmpty()) rows.add(rowCells)
        }
        return rows
    }

    private fun extractRunsText(xml: String): String {
        val sb = StringBuilder()
        val tokenRegex = Regex("<w:t(?:\\s+[^>]*)?>([\\s\\S]*?)</w:t>|<w:br\\s*/?>|<w:tab\\s*/?>", RegexOption.IGNORE_CASE)
        for (m in tokenRegex.findAll(xml)) {
            val whole = m.value.lowercase()
            when {
                whole.startsWith("<w:br") -> sb.append('\n')
                whole.startsWith("<w:tab") -> sb.append('\t')
                else -> sb.append(unescapeXml(m.groupValues[1]))
            }
        }
        return sb.toString()
    }

    fun writeDocx(doc: StructuredDoc): ByteArray {
        val docBodyXml = buildString {
            for (b in doc.blocks) {
                when (b) {
                    is DocBlock.Heading -> {
                        val sz = when (b.level.coerceIn(1, 3)) {
                            1 -> 34
                            2 -> 28
                            else -> 24
                        }
                        append("<w:p><w:pPr><w:pStyle w:val=\"Heading${b.level.coerceIn(1, 3)}\"/><w:spacing w:before=\"180\" w:after=\"100\"/></w:pPr>")
                        append("<w:r><w:rPr><w:b/><w:sz w:val=\"$sz\"/><w:szCs w:val=\"$sz\"/></w:rPr>")
                        append("<w:t xml:space=\"preserve\">${escapeXml(b.text)}</w:t></w:r></w:p>")
                    }
                    is DocBlock.ListItem -> {
                        append("<w:p><w:pPr><w:ind w:left=\"360\"/><w:spacing w:after=\"80\"/></w:pPr>")
                        append("<w:r><w:t xml:space=\"preserve\">• ${escapeXml(b.text)}</w:t></w:r></w:p>")
                    }
                    is DocBlock.Paragraph -> {
                        append("<w:p><w:pPr><w:spacing w:after=\"120\"/></w:pPr>")
                        val lines = b.text.split("\n")
                        lines.forEachIndexed { idx, line ->
                            if (idx > 0) append("<w:r><w:br/></w:r>")
                            append("<w:r><w:t xml:space=\"preserve\">${escapeXml(line)}</w:t></w:r>")
                        }
                        append("</w:p>")
                    }
                    is DocBlock.Table -> {
                        if (b.rows.isNotEmpty()) {
                            append("<w:tbl><w:tblPr><w:tblBorders>")
                            listOf("top", "left", "bottom", "right", "insideH", "insideV").forEach { side ->
                                append("<w:$side w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"888888\"/>")
                            }
                            append("</w:tblBorders></w:tblPr>")
                            b.rows.forEachIndexed { rIdx, row ->
                                append("<w:tr>")
                                for (cell in row) {
                                    append("<w:tc><w:p>")
                                    if (rIdx == 0) {
                                        append("<w:r><w:rPr><w:b/></w:rPr><w:t xml:space=\"preserve\">${escapeXml(cell)}</w:t></w:r>")
                                    } else {
                                        append("<w:r><w:t xml:space=\"preserve\">${escapeXml(cell)}</w:t></w:r>")
                                    }
                                    append("</w:p></w:tc>")
                                }
                                append("</w:tr>")
                            }
                            append("</w:tbl>")
                        }
                    }
                }
            }
            if (doc.blocks.isEmpty()) {
                append("<w:p><w:r><w:t>${escapeXml(doc.title)}</w:t></w:r></w:p>")
            }
        }

        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""

        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

        val wordRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"></Relationships>"""

        val documentXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    $docBodyXml
    <w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>
  </w:body>
</w:document>"""

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun addEntry(name: String, content: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
            addEntry("[Content_Types].xml", contentTypes)
            addEntry("_rels/.rels", rootRels)
            addEntry("word/_rels/document.xml.rels", wordRels)
            addEntry("word/document.xml", documentXml)
        }
        return baos.toByteArray()
    }

    private fun escapeXml(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> if (ch.code == 0x9 || ch.code == 0xA || ch.code == 0xD || ch.code >= 0x20) append(ch)
            }
        }
    }

    private fun unescapeXml(s: String): String = s
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&amp;", "&")
}
