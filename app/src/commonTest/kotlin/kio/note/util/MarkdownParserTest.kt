package kio.note.util

import kio.note.domain.BlockType
import kio.note.domain.parseTableRows
import kotlin.test.Test
import kotlin.test.assertEquals

class MarkdownParserTest {

    @Test
    fun parsesHeadingsHrAndParagraphs() {
        val md = """
            # Heading 1
            ## Heading 2
            ### Heading 3
            #### Heading 4
            ##### Heading 5
            ###### Heading 6

            First paragraph line 1
            First paragraph line 2

            ---

            Second paragraph
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(
            listOf(
                ParsedMarkdownBlock(BlockType.H1, "Heading 1"),
                ParsedMarkdownBlock(BlockType.H2, "Heading 2"),
                ParsedMarkdownBlock(BlockType.H3, "Heading 3"),
                ParsedMarkdownBlock(BlockType.H4, "Heading 4"),
                ParsedMarkdownBlock(BlockType.H5, "Heading 5"),
                ParsedMarkdownBlock(BlockType.H6, "Heading 6"),
                ParsedMarkdownBlock(BlockType.TEXT, "First paragraph line 1\nFirst paragraph line 2"),
                ParsedMarkdownBlock(BlockType.HR),
                ParsedMarkdownBlock(BlockType.TEXT, "Second paragraph"),
            ),
            blocks,
        )
    }

    @Test
    fun parsesListsWithIndentAndTaskCheckboxes() {
        val md = """
            - [ ] Todo unchecked
            - [x] Todo checked
            - Bullet 0
              - Bullet 1
                - Bullet 2
            1. First
              1. Nested
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(
            listOf(
                ParsedMarkdownBlock(BlockType.TASK_LIST_ITEM, "Todo unchecked", checked = false),
                ParsedMarkdownBlock(BlockType.TASK_LIST_ITEM, "Todo checked", checked = true),
                ParsedMarkdownBlock(BlockType.BULLET_LIST_ITEM, "Bullet 0", indent = 0),
                ParsedMarkdownBlock(BlockType.BULLET_LIST_ITEM, "Bullet 1", indent = 1),
                ParsedMarkdownBlock(BlockType.BULLET_LIST_ITEM, "Bullet 2", indent = 2),
                ParsedMarkdownBlock(BlockType.ORDERED_LIST_ITEM, "First", indent = 0),
                ParsedMarkdownBlock(BlockType.ORDERED_LIST_ITEM, "Nested", indent = 1),
            ),
            blocks,
        )
    }

    @Test
    fun parsesQuoteAndCodeBlocks() {
        val md = """
            > Quote line 1
            > Quote line 2

            ```kotlin
            fun hello() {
                println("hi")
            }
            ```
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(
            listOf(
                ParsedMarkdownBlock(BlockType.QUOTE, "Quote line 1\nQuote line 2"),
                ParsedMarkdownBlock(BlockType.CODE, "fun hello() {\n    println(\"hi\")\n}"),
            ),
            blocks,
        )
    }

    @Test
    fun parsesTableWithEscapedPipesAndLineBreaks() {
        val md = """
            | Name | Notes |
            | --- | --- |
            | a\|b | line1<br>line2 |
            | c | |
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(1, blocks.size)
        val table = blocks.first()
        assertEquals(BlockType.TABLE, table.type)
        assertEquals(
            listOf(
                listOf("Name", "Notes"),
                listOf("a|b", "line1\nline2"),
                listOf("c", ""),
            ),
            parseTableRows(table.textContent),
        )
    }

    @Test
    fun treatsImagesAsPlainText() {
        val md = "![alt](./image.webp)"
        val blocks = parseMarkdownBlocks(md)
        assertEquals(
            listOf(ParsedMarkdownBlock(BlockType.TEXT, "![alt](./image.webp)")),
            blocks,
        )
    }
}
