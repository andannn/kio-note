package kio.note.util

import kio.note.domain.BlockType
import kio.note.domain.encodeTableRowsJson

/**
 * Represents a single block parsed from Markdown before persistence.
 */
data class ParsedMarkdownBlock(
    val type: BlockType,
    val textContent: String = "",
    val checked: Boolean = false,
    val indent: Int = 0,
)

private val HEADING_REGEX = Regex("""^(#{1,6})\s+(.*)$""")
private val TASK_LIST_REGEX = Regex("""^\s*[-*+]\s+\[([ xX])]\s*(.*)$""")
private val BULLET_LIST_REGEX = Regex("""^( *)[-*+]\s+(.*)$""")
private val ORDERED_LIST_REGEX = Regex("""^( *)\d+\.\s+(.*)$""")
private val HR_REGEX = Regex("""^\s*(?:[-*_]\s*){3,}$""")
private val CODE_FENCE_REGEX = Regex("""^\s*```.*$""")
private val TABLE_SEPARATOR_CELL_REGEX = Regex("""^:?-{1,}:?$""")

/**
 * Parses [markdown] into a list of [ParsedMarkdownBlock]s matching kio-note's export format.
 */
fun parseMarkdownBlocks(markdown: String): List<ParsedMarkdownBlock> {
    val lines = markdown.replace("\r\n", "\n").replace("\r", "\n").lines()
    val result = mutableListOf<ParsedMarkdownBlock>()
    var i = 0

    while (i < lines.size) {
        val line = lines[i]
        if (line.isBlank()) {
            i++
            continue
        }

        // Fenced code block
        if (CODE_FENCE_REGEX.matches(line)) {
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size && !CODE_FENCE_REGEX.matches(lines[i])) {
                codeLines.add(lines[i])
                i++
            }
            if (i < lines.size) {
                i++ // consume closing fence
            }
            result.add(
                ParsedMarkdownBlock(
                    type = BlockType.CODE,
                    textContent = codeLines.joinToString("\n"),
                )
            )
            continue
        }

        // Horizontal rule
        if (HR_REGEX.matches(line)) {
            result.add(ParsedMarkdownBlock(type = BlockType.HR))
            i++
            continue
        }

        // Heading H1..H6
        HEADING_REGEX.matchEntire(line)?.let { match ->
            val level = match.groupValues[1].length
            val type = when (level) {
                1 -> BlockType.H1
                2 -> BlockType.H2
                3 -> BlockType.H3
                4 -> BlockType.H4
                5 -> BlockType.H5
                else -> BlockType.H6
            }
            result.add(ParsedMarkdownBlock(type = type, textContent = match.groupValues[2]))
            i++
            continue
        }

        // Task list item (must be checked before bullet list item)
        TASK_LIST_REGEX.matchEntire(line)?.let { match ->
            val checked = match.groupValues[1].equals("x", ignoreCase = true)
            result.add(
                ParsedMarkdownBlock(
                    type = BlockType.TASK_LIST_ITEM,
                    textContent = match.groupValues[2],
                    checked = checked,
                )
            )
            i++
            continue
        }

        // Bullet list item
        BULLET_LIST_REGEX.matchEntire(line)?.let { match ->
            val indent = (match.groupValues[1].length / 2).coerceIn(0, 6)
            result.add(
                ParsedMarkdownBlock(
                    type = BlockType.BULLET_LIST_ITEM,
                    textContent = match.groupValues[2],
                    indent = indent,
                )
            )
            i++
            continue
        }

        // Ordered list item
        ORDERED_LIST_REGEX.matchEntire(line)?.let { match ->
            val indent = (match.groupValues[1].length / 2).coerceIn(0, 6)
            result.add(
                ParsedMarkdownBlock(
                    type = BlockType.ORDERED_LIST_ITEM,
                    textContent = match.groupValues[2],
                    indent = indent,
                )
            )
            i++
            continue
        }

        // Blockquote (merge consecutive '>' lines into one Quote block)
        if (isQuoteLine(line)) {
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && isQuoteLine(lines[i])) {
                quoteLines.add(stripQuotePrefix(lines[i]))
                i++
            }
            result.add(
                ParsedMarkdownBlock(
                    type = BlockType.QUOTE,
                    textContent = quoteLines.joinToString("\n"),
                )
            )
            continue
        }

        // GFM Table (header row + separator row + optional body rows)
        if (i + 1 < lines.size && isTableRow(line) && isTableSeparatorRow(lines[i + 1])) {
            val header = splitTableRow(line).map(::unescapeTableCell)
            val rows = mutableListOf(header)
            i += 2
            while (i < lines.size && lines[i].isNotBlank() && isTableRow(lines[i])) {
                val cells = splitTableRow(lines[i]).map(::unescapeTableCell)
                val padded = List(header.size) { idx -> cells.getOrElse(idx) { "" } }
                rows.add(padded)
                i++
            }
            result.add(
                ParsedMarkdownBlock(
                    type = BlockType.TABLE,
                    textContent = encodeTableRowsJson(rows),
                )
            )
            continue
        }

        // Paragraph (plain text block; stops on blank line or next block-level syntax)
        val paragraphLines = mutableListOf<String>()
        while (
            i < lines.size &&
            lines[i].isNotBlank() &&
            !startsBlockElement(lines, i)
        ) {
            paragraphLines.add(lines[i])
            i++
        }
        if (paragraphLines.isNotEmpty()) {
            result.add(
                ParsedMarkdownBlock(
                    type = BlockType.TEXT,
                    textContent = paragraphLines.joinToString("\n"),
                )
            )
        } else {
            // Fallback safety to guarantee forward progress
            i++
        }
    }

    return result
}

private fun startsBlockElement(lines: List<String>, index: Int): Boolean {
    val line = lines[index]
    return CODE_FENCE_REGEX.matches(line) ||
        HR_REGEX.matches(line) ||
        HEADING_REGEX.matches(line) ||
        TASK_LIST_REGEX.matches(line) ||
        BULLET_LIST_REGEX.matches(line) ||
        ORDERED_LIST_REGEX.matches(line) ||
        isQuoteLine(line) ||
        (index + 1 < lines.size && isTableRow(line) && isTableSeparatorRow(lines[index + 1]))
}

private fun isQuoteLine(line: String): Boolean {
    val trimmed = line.trimStart()
    return trimmed.startsWith(">")
}

private fun stripQuotePrefix(line: String): String {
    val afterMarker = line.trimStart().removePrefix(">")
    return if (afterMarker.startsWith(" ")) afterMarker.drop(1) else afterMarker
}

private fun isTableRow(line: String): Boolean {
    val trimmed = line.trim()
    return trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.length >= 2
}

private fun isTableSeparatorRow(line: String): Boolean {
    if (!isTableRow(line)) return false
    val cells = splitTableRow(line)
    return cells.isNotEmpty() && cells.all { cell ->
        val trimmed = cell.trim()
        trimmed.isNotEmpty() && TABLE_SEPARATOR_CELL_REGEX.matches(trimmed)
    }
}

private fun splitTableRow(line: String): List<String> {
    val trimmed = line.trim()
    val inner = trimmed.substring(1, trimmed.length - 1)
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var i = 0
    while (i < inner.length) {
        val ch = inner[i]
        if (ch == '\\' && i + 1 < inner.length && inner[i + 1] == '|') {
            current.append("\\|")
            i += 2
            continue
        }
        if (ch == '|') {
            cells.add(current.toString().trim())
            current.clear()
        } else {
            current.append(ch)
        }
        i++
    }
    cells.add(current.toString().trim())
    return cells
}

private fun unescapeTableCell(cell: String): String {
    return cell
        .replace("\\|", "|")
        .replace("<br/>", "\n")
        .replace("<br>", "\n")
}
