package kio.note.util

import kio.async.buffered
import kio.async.writeString
import kio.compression.WriteZipScope
import kio.compression.file
import kio.note.domain.Note
import kio.note.domain.NoteBlock
import kio.note.domain.imageFileName
import kio.note.domain.imageUrlToLocalPath
import kotlinx.coroutines.flow.Flow

fun validName(source: String): String {
    return source
        .replace(Regex("""[<>:"/\\|?*\s\x00-\x1F]+"""), "-")
        .trim('-')
        .trimEnd('.')
        .ifEmpty { "untitled" }
}

suspend fun WriteZipScope.writeMarkdownFolder(parentFolder: String?, note: Note, blocksGetter: suspend (noteId: Long) -> Flow<NoteBlock>) {
    val folderName = validName(note.title)

    val folderPath = if (parentFolder == null) {
        folderName
    } else {
        "$parentFolder/$folderName"
    }
    val imageUrls = mutableListOf<String>()
    file("${folderPath}/content.md") { zipSink ->
        var prevBlock: NoteBlock? = null
        val orderedCounters = mutableMapOf<Int, Int>()
        blocksGetter(note.id).collect { block ->
            if (prevBlock != null) {
                val bothList = (prevBlock is NoteBlock.BulletListItem && block is NoteBlock.BulletListItem) ||
                    (prevBlock is NoteBlock.OrderedListItem && block is NoteBlock.OrderedListItem) ||
                    (prevBlock is NoteBlock.TaskListItem && block is NoteBlock.TaskListItem)
                zipSink.writeString(if (bothList) "\n" else "\n\n")
            }

            if (block !is NoteBlock.OrderedListItem) {
                orderedCounters.clear()
            }

            val markdownBlock = when (block) {
                is NoteBlock.Image -> {
                    if (block.url != null) {
                        imageUrls.add(block.url)
                        "![${block.blockId}](./${imageFileName(block.url)})"
                    } else {
                        ""
                    }
                }
                is NoteBlock.TaskListItem -> """- [${if(block.checked) "x" else " " }] ${block.text}"""
                is NoteBlock.BulletListItem -> "${"  ".repeat(block.indent)}- ${block.text}"
                is NoteBlock.OrderedListItem -> {
                    orderedCounters.keys.removeAll { it > block.indent }
                    val num = (orderedCounters[block.indent] ?: 0) + 1
                    orderedCounters[block.indent] = num
                    "${"  ".repeat(block.indent)}$num. ${block.text}"
                }
                is NoteBlock.Text.Content -> block.text
                is NoteBlock.Text.H1 -> "# ${block.text}"
                is NoteBlock.Text.H2 -> "## ${block.text}"
                is NoteBlock.Text.H3 -> "### ${block.text}"
                is NoteBlock.Text.H4 -> "#### ${block.text}"
                is NoteBlock.Text.H5 -> "##### ${block.text}"
                is NoteBlock.Text.H6 -> "###### ${block.text}"
                is NoteBlock.Text.Quote -> block.text.lines().joinToString("\n") { "> $it" }
                is NoteBlock.Code -> """
```
${block.text}
```
                        """.trimIndent()
                is NoteBlock.Hr -> "---"
                is NoteBlock.Table -> formatMarkdownTable(block.rows)
            }

            zipSink.writeString(markdownBlock)
            prevBlock = block
        }
        if (prevBlock != null) {
            zipSink.writeString("\n")
        }
    }

    imageUrls.forEach { url ->
        val fileName = imageFileName(url)
        val localPath = imageUrlToLocalPath(url)
        file("${folderPath}/${fileName}") { sink ->
            val source = fileSource(localPath).buffered()
            sink.transferFrom(source)
        }
    }
}

private fun formatMarkdownTable(rows: List<List<String>>): String {
    if (rows.isEmpty()) return ""
    fun escapeCell(cell: String): String =
        cell.replace("|", "\\|").replace("\r\n", "<br>").replace("\n", "<br>")

    val header = rows.first()
    val headerLine = "| ${header.joinToString(" | ") { escapeCell(it) }} |"
    val separatorLine = "| ${header.joinToString(" | ") { "---" }} |"
    val bodyLines = rows.drop(1).map { row ->
        val padded = List(header.size) { index -> escapeCell(row.getOrElse(index) { "" }) }
        "| ${padded.joinToString(" | ")} |"
    }
    return (listOf(headerLine, separatorLine) + bodyLines).joinToString("\n")
}