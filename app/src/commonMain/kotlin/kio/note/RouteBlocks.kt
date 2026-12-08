package kio.note

import io.ktor.http.HttpStatusCode
import kio.async.AsyncRawSource
import kio.http.CallContext
import kio.http.CallInterceptor
import kio.http.Route
import kio.http.currentLogger
import kio.http.delete
import kio.http.info
import kio.http.post
import kio.http.receiveFormParameters
import kio.http.receiveMultipart
import kio.http.respond
import kio.http.respondHtml
import kio.http.route
import kio.note.components.noteBlock
import kio.note.domain.BlockType
import kio.note.domain.Repository
import kio.note.domain.encodeTableRowsJson
import kio.note.util.parseMarkdownBlocks
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

context(_: Repository)
fun Route.noteBlockOperations() {
    route("{blockId}") {
        inject(BlockId()) {
            delete { call -> call.handleDeleteBlock() }
            post("text") { call -> call.handleChangeTextBlock() }
            post("upload-image") { call -> call.handleUploadImageBlock() }
            post("paste-image") { call -> call.handlePasteImageToTextBlock() }
            post("after") { call -> call.handleAddBlockAfter() }
            post("import-markdown") { call -> call.handleImportMarkdownAfter() }
            post("type") { call -> call.handleChangeTextBlockType() }
            post("checkbox") { call -> call.handleChangeCheckBox() }
            post("indent") { call -> call.handleChangeBlockIndent() }
        }
    }
}

private fun BlockId() = CallInterceptor { call, proceed ->
    val noteBlockId = call.requestParameters["blockId"]?.toLongOrNull()
    if (noteBlockId == null) {
        call.respond(
            HttpStatusCode.BadRequest,
            message = "request blockId parameter but get ${call.requestParameters["blockId"]}"
        )
    } else {
        withContext(CoroutineBlockId(noteBlockId)) {
            proceed(call)
        }
    }
}

private suspend fun requireBlockId(): Long {
    return currentCoroutineContext()[CoroutineBlockId]?.blockId ?: error("no block id")
}

private data class CoroutineBlockId(
    val blockId: Long
) : AbstractCoroutineContextElement(CoroutineBlockId) {
    companion object Key : CoroutineContext.Key<CoroutineBlockId>

    override fun toString(): String = "CoroutineBlockId(${blockId})"
}

context(repo: Repository)
private suspend fun CallContext.handleDeleteBlock() {
    val noteId = requireNoteId()
    val noteBlockId = requireBlockId()

    repo.deleteBlock(userId = requireSession().userId, noteId, noteBlockId)
    respond(HttpStatusCode.OK)
}

context(repo: Repository)
private suspend fun CallContext.handleChangeTextBlock() {
    val noteId = requireNoteId()
    val noteBlockId = requireBlockId()

    val content = receiveFormParameters()["text"]
    if (content == null) {
        respond(HttpStatusCode.BadRequest)
        return
    }

    repo.saveTextToTextBlock(userId = requireSession().userId, noteId, noteBlockId, content)
    respond(HttpStatusCode.OK)
}

context(repo: Repository)
private suspend fun CallContext.handleUploadImageBlock() {
    val noteId = requireNoteId()
    val noteBlockId = requireBlockId()

    val reader = receiveMultipart()
    var imageFileSource: AsyncRawSource? = null
    while (true) {
        val part = reader.nextPart() ?: break
        if (part.contentDisposition?.name == "image") {
            imageFileSource = part.body
            break
        }
    }

    if (imageFileSource == null) {
        respond(HttpStatusCode.BadRequest)
        return
    }
    val image = repo.saveImageToImageBlock(userId = requireSession().userId, noteId, noteBlockId, imageFileSource)

    if (image == null) {
        respond(HttpStatusCode.BadRequest)
        return
    }

    respondHtml {
        noteBlock(noteId, image, autoFocus = true)
    }
}

context(repo: Repository)
private suspend fun CallContext.handlePasteImageToTextBlock() {
    val noteId = requireNoteId()
    val noteBlockId = requireBlockId()

    val reader = receiveMultipart()
    var imageFileSource: AsyncRawSource? = null
    while (true) {
        val part = reader.nextPart() ?: break
        if (part.contentDisposition?.name == "image") {
            imageFileSource = part.body
            break
        }
    }

    if (imageFileSource == null) {
        respond(HttpStatusCode.BadRequest, "no image file source.")
        return
    }

    val image = repo.saveImageAndChangeBlockTypeToImage(userId = requireSession().userId, noteId, noteBlockId, imageFileSource)

    if (image == null) {
        respond(HttpStatusCode.BadRequest, "image save failed")
        return
    }

    respondHtml {
        noteBlock(noteId, image, autoFocus = true)
    }
}


context(repo: Repository)
private suspend fun CallContext.handleAddBlockAfter() {
    val type = requestParameters["type"]
    val noteId = requireNoteId()
    val noteBlockId = requireBlockId()
    currentLogger().info("Trying to add block after noteBlockId=$noteBlockId for note=$noteId.")
    if (type == null) {
        respond(HttpStatusCode.BadRequest)
        return
    }

    val blockType = BlockType.parse(type)
    if (blockType == null) {
        respond(HttpStatusCode.BadRequest)
        return
    }

    val indent = requestParameters["indent"]?.toIntOrNull()?.coerceIn(0, 6) ?: 0
    val newBlock = repo.addBlockAfter(userId = requireSession().userId, noteId, noteBlockId, blockType, indent)
    if (newBlock == null) {
        respond(HttpStatusCode.NotFound)
        return
    }

    respondHtml {
        noteBlock(noteId, newBlock, autoFocus = true)
    }
}

context(repo: Repository)
private suspend fun CallContext.handleImportMarkdownAfter() {
    val noteId = requireNoteId()
    val noteBlockId = requireBlockId()
    val markdown = receiveFormParameters()["markdown"]
    if (markdown == null) {
        respond(HttpStatusCode.BadRequest)
        return
    }

    val parsedBlocks = parseMarkdownBlocks(markdown)
    if (parsedBlocks.isEmpty()) {
        respond(HttpStatusCode.NoContent)
        return
    }

    val newBlocks = repo.addBlocksAfter(
        userId = requireSession().userId,
        noteId = noteId,
        blockId = noteBlockId,
        blocks = parsedBlocks,
    )
    if (newBlocks == null) {
        respond(HttpStatusCode.NotFound)
        return
    }

    respondHtml {
        newBlocks.forEach { block ->
            noteBlock(noteId, block)
        }
    }
}

context(repo: Repository)
private suspend fun CallContext.handleChangeCheckBox() {
    val noteId = requireNoteId()
    val noteBlockId = requireBlockId()
    val checked = receiveFormParameters()["check"].toBoolean()
    val block = repo.saveCheckedToTaskListItemBlock(userId = requireSession().userId, noteId, noteBlockId, checked)
    if (block == null) {
        respond(HttpStatusCode.NotFound)
        return
    }
    respondHtml {
        noteBlock(noteId, block)
    }
}

context(repo: Repository)
private suspend fun CallContext.handleChangeBlockIndent() {
    val noteId = requireNoteId()
    val noteBlockId = requireBlockId()
    val indent = receiveFormParameters()["indent"]?.toIntOrNull()?.coerceIn(0, 6)
    if (indent == null) {
        respond(HttpStatusCode.BadRequest, "invalid indent")
        return
    }

    val block = repo.saveIndentToBlock(userId = requireSession().userId, noteId, noteBlockId, indent)
    if (block == null) {
        respond(HttpStatusCode.NotFound)
        return
    }
    respond(HttpStatusCode.OK)
}

context(repo: Repository)
private suspend fun CallContext.handleChangeTextBlockType() {
    val formParams = receiveFormParameters()
    val textContent = formParams["text"]
    val noteId = requireNoteId()
    val noteBlockId = requireBlockId()

    currentLogger().info("trying to change text block type for noteId=$noteId, noteBlock=$noteBlockId")

    if (textContent == null) {
        respond(HttpStatusCode.BadRequest, "text content is null")
        return
    }
    val (blockType, content, extra) = parseBlockTypeAndTextContent(textContent)
    if (blockType == null || !blockType.isTextBlock()) {
        respond(HttpStatusCode.BadRequest, "block type invalid. $blockType")
        return
    }

    val block = repo.updateNoteBlock(userId = requireSession().userId, noteId, noteBlockId, blockType, content, extra)
    if (block == null) {
        respond(HttpStatusCode.NotFound)
        return
    }

    respondHtml {
        noteBlock(noteId, block, autoFocus = true)
    }
}

private fun parseBlockTypeAndTextContent(text: String): Triple<BlockType?, String, Any?> {
    return when {
        text.startsWith("######") -> Triple(BlockType.H6, text.removePrefix("######"), null)
        text.startsWith("#####") -> Triple(BlockType.H5, text.removePrefix("#####"), null)
        text.startsWith("####") -> Triple(BlockType.H4, text.removePrefix("####"), null)
        text.startsWith("###") -> Triple(BlockType.H3, text.removePrefix("###"), null)
        text.startsWith("##") -> Triple(BlockType.H2, text.removePrefix("##"), null)
        text.startsWith("#") -> Triple(BlockType.H1, text.removePrefix("#"), null)
        text.startsWith("[x]") -> Triple(BlockType.TASK_LIST_ITEM, text.removePrefix("[x]"), true)
        text.startsWith("[ ]") -> Triple(BlockType.TASK_LIST_ITEM, text.removePrefix("[ ]"), false)
        text.startsWith("```") -> Triple(BlockType.CODE, text.removePrefix("```"), null)
        text == "---" -> Triple(BlockType.HR, "", null)
        text.startsWith("-") -> Triple(BlockType.BULLET_LIST_ITEM, text.removePrefix("-").removePrefix(" "), null)
        orderedListPrefixRegex.containsMatchIn(text) -> Triple(
            BlockType.ORDERED_LIST_ITEM,
            text.replaceFirst(orderedListPrefixRegex, ""),
            null
        )
        text.startsWith(">") -> Triple(BlockType.QUOTE, text.removePrefix(">").removePrefix(" "), null)
        tablePipeShortcutRegex.matches(text) -> Triple(BlockType.TABLE, parsePipeRowToTableJson(text), null)
        else -> Triple(BlockType.TEXT, text, null)
    }
}

private val orderedListPrefixRegex = Regex("""^\d+\. ?""")
private val tablePipeShortcutRegex = Regex("""^\|.+\|$""")

private fun parsePipeRowToTableJson(text: String): String {
    val header = text.removePrefix("|").removeSuffix("|").split("|").map { it.trim() }
        .ifEmpty { listOf("", "") }
    val emptyRow = List(header.size) { "" }
    return encodeTableRowsJson(listOf(header, emptyRow))
}
