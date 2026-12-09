package com.codeplant.portal.toolbox

import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin bidirectional converter across Markdown (.md), Word (.docx), and RFC-4180 CSV (.csv),
 * plus plain-text/PDF-text parsing into StructuredDoc.
 */
object DocumentConverterEngine {

    fun parseMarkdown(md: String, title: String = "Document"): StructuredDoc {
        val normalized = md.replace("\r\n", "\n").replace("\r", "\n")
        val lines = normalized.split("\n")
        val blocks = mutableListOf<DocBlock>()
        val paraBuf = mutableListOf<String>()

        fun flushPara() {
            if (paraBuf.isNotEmpty()) {
                val joined = paraBuf.joinToString("\n").trim()
                if (joined.isNotBlank()) blocks.add(DocBlock.Paragraph(joined))
                paraBuf.clear()
            }
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                flushPara()
                i++
                continue
            }

            // Markdown table
            if (trimmed.startsWith("|") && trimmed.contains("|", startIndex = 1)) {
                flushPara()
                val rows = mutableListOf<List<String>>()
                while (i < lines.size) {
                    val rowLine = lines[i].trim()
                    if (!rowLine.startsWith("|")) break
                    val cells = rowLine.trim('|').split("|").map { it.trim() }
                    val isSeparator = cells.all { c -> c.isNotEmpty() && c.all { ch -> ch == '-' || ch == ':' || ch == ' ' } }
                    if (!isSeparator) rows.add(cells)
                    i++
                }
                if (rows.isNotEmpty()) blocks.add(DocBlock.Table(rows))
                continue
            }

            val hMatch = Regex("^(#{1,4})\\s+(.+)$").find(trimmed)
            if (hMatch != null) {
                flushPara()
                val lvl = hMatch.groupValues[1].length.coerceIn(1, 3)
                blocks.add(DocBlock.Heading(lvl, hMatch.groupValues[2].trim()))
                i++
                continue
            }

            val listMatch = Regex("^([-*+•]|\\d+\\.)\\s+(.+)$").find(trimmed)
            if (listMatch != null) {
                flushPara()
                blocks.add(DocBlock.ListItem(listMatch.groupValues[2].trim()))
                i++
                continue
            }

            paraBuf.add(line.trimEnd())
            i++
        }
        flushPara()

        val firstTitle = blocks.filterIsInstance<DocBlock.Heading>().firstOrNull()?.text
        return StructuredDoc(title = firstTitle?.ifBlank { title } ?: title, blocks = blocks)
    }

    fun toMarkdown(doc: StructuredDoc): String = buildString {
        doc.blocks.forEachIndexed { idx, b ->
            if (idx > 0) append("\n")
            when (b) {
                is DocBlock.Heading -> append("${"#".repeat(b.level.coerceIn(1, 4))} ${b.text}\n")
                is DocBlock.Paragraph -> append("${b.text}\n")
                is DocBlock.ListItem -> append("- ${b.text}\n")
                is DocBlock.Table -> {
                    if (b.rows.isNotEmpty()) {
                        val cols = b.rows.maxOf { it.size }.coerceAtLeast(1)
                        b.rows.forEachIndexed { rIdx, r ->
                            val padded = (0 until cols).map { c -> r.getOrNull(c).orEmpty().replace("|", "\\|") }
                            append("| ${padded.joinToString(" | ")} |\n")
                            if (rIdx == 0) {
                                append("| ${(0 until cols).joinToString(" | ") { "---" }} |\n")
                            }
                        }
                    }
                }
            }
        }
    }.trim()

    fun parseCsv(rawCsv: String, title: String = "Table"): StructuredDoc {
        val clean = rawCsv.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < clean.length) {
            val ch = clean[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < clean.length && clean[i + 1] == '"') {
                        field.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow.add(field.toString().trim())
                        field.setLength(0)
                    }
                    '\n' -> {
                        currentRow.add(field.toString().trim())
                        field.setLength(0)
                        if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
                        currentRow.clear()
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString().trim())
            if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
        }
        val blocks = if (rows.isNotEmpty()) listOf(DocBlock.Table(rows)) else emptyList()
        return StructuredDoc(title, blocks)
    }

    fun toCsv(doc: StructuredDoc): String {
        val sb = StringBuilder("\uFEFF")
        fun writeRow(cells: List<String>) {
            sb.append(
                cells.joinToString(",") { cell ->
                    val needsQuote = cell.contains(',') || cell.contains('"') || cell.contains('\n') || cell.contains('\r')
                    if (needsQuote) "\"${cell.replace("\"", "\"\"")}\"" else cell
                },
            ).append('\n')
        }

        val tables = doc.blocks.filterIsInstance<DocBlock.Table>()
        if (tables.isNotEmpty()) {
            tables.forEachIndexed { idx, t ->
                if (idx > 0) sb.append('\n')
                t.rows.forEach { writeRow(it) }
            }
        } else {
            writeRow(listOf("index", "type", "content"))
            var section = doc.title
            doc.blocks.forEachIndexed { idx, b ->
                when (b) {
                    is DocBlock.Heading -> {
                        section = b.text
                        writeRow(listOf((idx + 1).toString(), "heading_${b.level}", b.text))
                    }
                    is DocBlock.ListItem -> writeRow(listOf((idx + 1).toString(), "list($section)", b.text))
                    is DocBlock.Paragraph -> writeRow(listOf((idx + 1).toString(), "paragraph($section)", b.text))
                    is DocBlock.Table -> Unit
                }
            }
        }
        return sb.toString()
    }

    fun parsePlainText(rawText: String, title: String = "Document"): StructuredDoc {
        val lines = rawText.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        val blocks = mutableListOf<DocBlock>()
        val buf = mutableListOf<String>()
        fun flush() {
            if (buf.isNotEmpty()) {
                val txt = buf.joinToString("\n").trim()
                if (txt.isNotBlank()) blocks.add(DocBlock.Paragraph(txt))
                buf.clear()
            }
        }
        for (line in lines) {
            if (line.isBlank()) flush() else buf.add(line.trimEnd())
        }
        flush()
        return StructuredDoc(title, blocks)
    }

    fun convertBytes(
        bytes: ByteArray,
        sourceFormat: String,
        targetFormat: String,
        title: String = "Document",
    ): Pair<ByteArray, String> {
        val src = sourceFormat.lowercase().trim()
        val dst = targetFormat.lowercase().trim()
        val doc = when (src) {
            "docx", "word" -> DocxCodec.readDocx(bytes, title)
            "csv" -> parseCsv(bytes.toString(StandardCharsets.UTF_8), title)
            "md", "markdown" -> parseMarkdown(bytes.toString(StandardCharsets.UTF_8), title)
            else -> parsePlainText(bytes.toString(StandardCharsets.UTF_8), title)
        }
        return when (dst) {
            "docx", "word" -> DocxCodec.writeDocx(doc) to toMarkdown(doc)
            "csv" -> {
                val csv = toCsv(doc)
                csv.toByteArray(StandardCharsets.UTF_8) to csv.removePrefix("\uFEFF")
            }
            else -> {
                val md = toMarkdown(doc)
                md.toByteArray(StandardCharsets.UTF_8) to md
            }
        }
    }
}
