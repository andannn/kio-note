package kio.note.domain

import kio.async.AsyncRawSource
import kio.async.buffered
import kio.async.poller
import kio.http.currentLogger
import kio.http.info
import kio.http.trace
import kio.note.util.compressImageSourceToWebp
import kio.note.util.fileSink
import kotlinx.coroutines.currentCoroutineContext
import kio.note.database.NewBlockRecord
import kio.note.database.NoteBlockEntity
import kio.note.database.NoteFolderEntity
import kio.note.database.NoteUserEntity
import kio.note.database.NoteWithBlockRow
import kio.note.database.NoteWithFolderRow
import kio.note.database.NotesEntity
import kio.note.database.addNoteTagAndReturnUpdated
import kio.note.database.changeNoteFolder
import kio.note.database.changeNoteFolderName
import kio.note.database.changeNoteTitle
import kio.note.database.createBlockAfter
import kio.note.database.createBlocksAfter
import kio.note.database.createNewNoteFolder
import kio.note.database.createNoteForUser
import kio.note.database.deleteSession
import kio.note.database.createSession
import kio.note.database.createUser
import kio.note.database.deleteBlockById
import kio.note.database.deleteNoteById
import kio.note.database.deleteNoteFolder
import kio.note.database.getAllNote
import kio.note.database.getAllNoteFolder
import kio.note.database.getNoteBlocksById
import kio.note.database.getNoteBlocksByNoteBlockId
import kio.note.database.getNoteBlocksFlow
import kio.note.database.getNoteByIdAndBlocks
import kio.note.database.getNoteFolderById
import kio.note.database.getNoteFolderByNoteId
import kio.note.database.getUserByUsername
import kio.note.database.getUserIdBySessionId
import kio.note.database.removeNoteTagAndReturnUpdated
import kio.note.database.saveCheckedToBlock
import kio.note.database.saveImageToBlockAndChangeTypeToImage
import kio.note.database.saveIndentToBlock
import kio.note.database.updateContentForTextBlock
import kio.note.database.updateImageBlock
import kio.note.database.updateNoteBlock
import kio.note.util.Config
import kio.note.util.ParsedMarkdownBlock
import kio.note.util.hashPassword
import kio.note.util.removeFile
import kio.postgres.conn.PgConnectionPool
import kio.postgres.conn.useConnection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.io.files.Path
import kotlin.uuid.Uuid

enum class BlockType {
    H1,
    H2,
    H3,
    H4,
    H5,
    H6,
    TEXT,
    IMAGE,
    TASK_LIST_ITEM,
    BULLET_LIST_ITEM,
    ORDERED_LIST_ITEM,
    CODE,
    HR,
    QUOTE,
    TABLE,
    ;

    fun isTextBlock(): Boolean {
        return this == H1 ||
                this == H2 ||
                this == H3 ||
                this == H4 ||
                this == H5 ||
                this == H6 ||
                this == TEXT ||
                this == CODE ||
                this == TASK_LIST_ITEM ||
                this == BULLET_LIST_ITEM ||
                this == ORDERED_LIST_ITEM ||
                this == HR ||
                this == QUOTE ||
                this == TABLE
    }

    companion object {
        fun parse(value: String): BlockType? {
            return BlockType.entries.firstOrNull { it.name == value.uppercase() }
        }
    }
}

data class User(
    val id: Long,
    val username: String,
    val passwordHash: String
)

data class Session(val userId: Long)

data class NoteFolder(
    val id: Long,
    val name: String,
    val notes: List<Note>,
)

data class Note(
    val id: Long,
    val title: String,
    val blocks: List<NoteBlock> = listOf(),
    val tags: List<String> = emptyList(),
)

sealed interface NoteBlock {
    val blockId: Long

    sealed class Text(
        override val blockId: Long,
        open val text: String,
    ) : NoteBlock {
        data class H1(override val blockId: Long, override val text: String) : Text(blockId, text)
        data class H2(override val blockId: Long, override val text: String) : Text(blockId, text)
        data class H3(override val blockId: Long, override val text: String) : Text(blockId, text)
        data class H4(override val blockId: Long, override val text: String) : Text(blockId, text)
        data class H5(override val blockId: Long, override val text: String) : Text(blockId, text)
        data class H6(override val blockId: Long, override val text: String) : Text(blockId, text)
        data class Content(override val blockId: Long, override val text: String) : Text(blockId, text)
        data class Quote(override val blockId: Long, override val text: String) : Text(blockId, text)
    }

    data class Image(
        override val blockId: Long,
        val url: String?,
    ) : NoteBlock

    data class TaskListItem(
        override val blockId: Long,
        val checked: Boolean,
        val text: String,
    ) : NoteBlock

    data class BulletListItem(
        override val blockId: Long,
        val indent: Int,
        val text: String,
    ) : NoteBlock

    data class OrderedListItem(
        override val blockId: Long,
        val indent: Int,
        val text: String,
    ) : NoteBlock

    data class Code(
        override val blockId: Long,
        val text: String,
    ): NoteBlock

    data class Hr(
        override val blockId: Long,
    ) : NoteBlock

    data class Table(
        override val blockId: Long,
        val rows: List<List<String>>,
    ) : NoteBlock
}

fun encodeTableRowsJson(rows: List<List<String>>): String {
    fun escapeJson(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }
    val rowsJson = rows.joinToString(",") { row ->
        row.joinToString(",", prefix = "[", postfix = "]") { escapeJson(it) }
    }
    return """{"rows":[$rowsJson]}"""
}

fun parseTableRows(textContent: String?): List<List<String>> {
    val defaultRows = listOf(listOf("", ""), listOf("", ""))
    if (textContent.isNullOrBlank()) return defaultRows

    val rowsStart = textContent.indexOf('[', textContent.indexOf("\"rows\"").coerceAtLeast(0))
    if (rowsStart == -1) return defaultRows

    val parsed = mutableListOf<List<String>>()
    var currentRow: MutableList<String>? = null
    var i = rowsStart + 1
    val len = textContent.length

    while (i < len) {
        when (val ch = textContent[i]) {
            '[' -> {
                currentRow = mutableListOf()
                i++
            }
            ']' -> {
                if (currentRow != null) {
                    parsed.add(currentRow)
                    currentRow = null
                    i++
                } else {
                    break
                }
            }
            '"' -> {
                i++
                val sb = StringBuilder()
                while (i < len) {
                    val c = textContent[i]
                    if (c == '\\' && i + 1 < len) {
                        when (val esc = textContent[i + 1]) {
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            '\\', '"', '/' -> sb.append(esc)
                            'u' if i + 5 < len -> {
                                textContent.substring(i + 2, i + 6).toIntOrNull(16)?.let { sb.append(it.toChar()) }
                                i += 4
                            }
                            else -> sb.append(esc)
                        }
                        i += 2
                    } else if (c == '"') {
                        i++
                        break
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                currentRow?.add(sb.toString())
            }
            else -> i++
        }
    }

    return parsed.takeIf { it.isNotEmpty() && it.first().isNotEmpty() } ?: defaultRows
}

fun Repository(pgPool: PgConnectionPool): Repository = RepositoryImpl(pgPool)

interface Repository {
    // login
    suspend fun findUserByUsername(userName: String): User?
    suspend fun verifyPassword(user: User, password: String): Boolean
    suspend fun createSession(userId: Long): String
    suspend fun deleteSession(sessionId: String)
    suspend fun getSessionById(sessionId: String): Session?
    suspend fun createUser(userName: String, password: String): User?

    // note
    suspend fun createNewNoteForUser(userId: Long): Note
    suspend fun getAllNoteFolder(userId: Long, excludedFolderIds: List<Long> = emptyList()): List<NoteFolder>
    suspend fun getAllNoteMetaData(userId: Long): List<Note>
    suspend fun getNoteById(userId: Long, id: Long): Note?
    suspend fun getNoteFolderByNoteId(userId: Long, noteId: Long): NoteFolder?
    suspend fun getNoteBlocksFlow(userId: Long, id: Long): Flow<NoteBlock>
    suspend fun changeNoteTitleById(userId: Long, id: Long, title: String): Note?
    suspend fun deleteNoteById(userId: Long, id: Long)
    suspend fun addBlockAfter(userId: Long, noteId: Long, blockId: Long?, type: BlockType, indent: Int = 0): NoteBlock?
    suspend fun addBlocksAfter(userId: Long, noteId: Long, blockId: Long?, blocks: List<ParsedMarkdownBlock>): List<NoteBlock>?
    suspend fun updateNoteBlock(userId: Long, noteId: Long, blockId: Long, type: BlockType, textContent: String, extra: Any?): NoteBlock?
    suspend fun deleteBlock(userId: Long, noteId: Long, noteBlockId: Long)
    suspend fun saveImageToImageBlock(userId: Long, noteId: Long, noteBlockId: Long, fileSource: AsyncRawSource): NoteBlock.Image?
    suspend fun saveImageAndChangeBlockTypeToImage(userId: Long, noteId: Long, noteBlockId: Long, fileSource: AsyncRawSource): NoteBlock.Image?
    suspend fun saveTextToTextBlock(userId: Long, noteId: Long, noteBlockId: Long, content: String): NoteBlock.Text?
    suspend fun saveCheckedToTaskListItemBlock(userId: Long, noteId: Long, noteBlockId: Long, checked: Boolean): NoteBlock.TaskListItem?
    suspend fun saveIndentToBlock(userId: Long, noteId: Long, noteBlockId: Long, indent: Int): NoteBlock?

    // folder
    suspend fun getNoteFolderById(userId: Long, folderId: Long): NoteFolder?
    suspend fun newFolder(userId: Long, folderName: String): NoteFolder
    suspend fun changeFolderName(userId: Long, folderId: Long, name: String): NoteFolder?
    suspend fun deleteNoteFolder(userId: Long, folderId: Long): NoteFolder?
    suspend fun changeNoteFolder(userId: Long, noteId: Long, folderId: Long?): Note?

    // tag
    suspend fun addNoteTag(userId: Long, noteId: Long, tag: String): List<String>?
    suspend fun removeNoteTag(userId: Long, noteId: Long, tag: String): List<String>?
}

private class RepositoryImpl(
    private val pgPool: PgConnectionPool,
) : Repository {
    override suspend fun addNoteTag(userId: Long, noteId: Long, tag: String): List<String>? {
        return pgPool.useConnection { it.addNoteTagAndReturnUpdated(userId, noteId, tag)?.values }
    }

    override suspend fun removeNoteTag(userId: Long, noteId: Long, tag: String): List<String>? {
        return pgPool.useConnection { it.removeNoteTagAndReturnUpdated(userId, noteId, tag)?.values }
    }

    override suspend fun findUserByUsername(userName: String): User? {
        return pgPool.useConnection { it.getUserByUsername(userName) }?.toUser()
    }

    override suspend fun verifyPassword(user: User, password: String): Boolean {
        val actualHash = hashPassword(password)

        return actualHash == user.passwordHash
    }

    override suspend fun createSession(userId: Long): String {
        currentLogger().info("createSession for user $userId")
        val session = generateSessionId()
        pgPool.useConnection { it.createSession(userId, session) }
        return session
    }

    private fun generateSessionId(): String {
        return Uuid.random().toString()
    }

    override suspend fun deleteSession(sessionId: String) {
        pgPool.useConnection { it.deleteSession(sessionId) }
    }

    override suspend fun getSessionById(sessionId: String): Session? {
        val userId = pgPool.useConnection { it.getUserIdBySessionId(sessionId) } ?: return null
        return Session(userId)
    }

    override suspend fun createUser(userName: String, password: String): User? {
        val actualHash = hashPassword(password)
        return pgPool.useConnection { it.createUser(userName, actualHash) }?.toUser()
    }

    override suspend fun createNewNoteForUser(userId: Long): Note {
        return pgPool.useConnection { it.createNoteForUser("Untitled", userId) }.toNote()
    }

    override suspend fun getAllNoteFolder(userId: Long, excludedFolderIds: List<Long>): List<NoteFolder> {
        return pgPool.useConnection {
            noteWithFolderRowToModels(it.getAllNoteFolder(userId, excludedFolderIds))
        }
    }

    override suspend fun getAllNoteMetaData(userId: Long): List<Note> {
        return pgPool.useConnection { it.getAllNote(userId) }.map { it.toNote() }
    }

    override suspend fun getNoteById(userId: Long, id: Long): Note? {
        return pgPool.useConnection { connection ->
            val result = connection.getNoteByIdAndBlocks(userId, id)
            noteWithBlockRowToModels(result).firstOrNull()
        }
    }

    override suspend fun getNoteFolderByNoteId(userId: Long, noteId: Long): NoteFolder? {
        return pgPool.useConnection {
            noteWithFolderRowToModels(it.getNoteFolderByNoteId(userId, noteId)).firstOrNull()
        }
    }

    override suspend fun getNoteBlocksFlow(userId: Long, id: Long): Flow<NoteBlock> {
        return pgPool.useConnection { it.getNoteBlocksFlow(userId, id).map { it.toNoteBlock() } }
    }

    override suspend fun changeNoteTitleById(userId: Long, id: Long, title: String): Note? {
        return pgPool.useConnection { it.changeNoteTitle(userId, id, title) }?.toNote()
    }

    override suspend fun deleteNoteById(userId: Long, id: Long) {
        pgPool.useConnection { c ->
            val imageUrls = c.getNoteBlocksById(userId, id).mapNotNull { it.imageUrl }
            c.deleteNoteById(id)

            imageUrls.forEach { removeFile(imageUrlToLocalPath(it)) }
        }
    }

    override suspend fun addBlockAfter(
        userId: Long,
        noteId: Long,
        blockId: Long?,
        type: BlockType,
        indent: Int,
    ): NoteBlock? {
        val block = pgPool.useConnection { it.createBlockAfter(userId, noteId, type.toEntityType(), blockId, indent) }
        return block?.toNoteBlock()
    }

    override suspend fun addBlocksAfter(
        userId: Long,
        noteId: Long,
        blockId: Long?,
        blocks: List<ParsedMarkdownBlock>,
    ): List<NoteBlock>? {
        val records = blocks.map {
            NewBlockRecord(
                type = it.type.toEntityType(),
                textContent = it.textContent,
                checked = it.checked,
                indent = it.indent,
            )
        }
        val created = pgPool.useConnection { it.createBlocksAfter(userId, noteId, blockId, records) }
        return created?.map { it.toNoteBlock() }
    }

    override suspend fun updateNoteBlock(
        userId: Long,
        noteId: Long,
        blockId: Long,
        type: BlockType,
        textContent: String,
        extra: Any?
    ): NoteBlock? {
        val block = pgPool.useConnection { c ->
            if (type == BlockType.TASK_LIST_ITEM) {
                c.updateNoteBlock(userId, noteId, blockId, type.toEntityType(), textContent, checked = extra == true)
            } else {
                c.updateNoteBlock(userId, noteId, blockId, type.toEntityType(), textContent)
            }
        }
        return block?.toNoteBlock()
    }

    override suspend fun deleteBlock(userId: Long, noteId: Long, noteBlockId: Long) {
        val deletedUrl = pgPool.useConnection { it.deleteBlockById(userId, noteId, noteBlockId) }
        if (deletedUrl != null) {
            removeFile(imageUrlToLocalPath(deletedUrl))
        }
    }

    override suspend fun saveImageToImageBlock(
        userId: Long,
        noteId: Long,
        noteBlockId: Long,
        fileSource: AsyncRawSource
    ): NoteBlock.Image? {
        val oldBlock = pgPool.useConnection { it.getNoteBlocksByNoteBlockId(userId, noteBlockId) }
        if (oldBlock?.type != "image") return null

        val newImageUrl = saveImageAndRemoveOldIfNotNull(fileSource, oldBlock.imageUrl)

        return pgPool.useConnection { it.updateImageBlock(userId,noteId, noteBlockId, newImageUrl) }
            ?.toNoteBlock() as? NoteBlock.Image
    }

    override suspend fun saveImageAndChangeBlockTypeToImage(
        userId: Long,
        noteId: Long,
        noteBlockId: Long,
        fileSource: AsyncRawSource
    ): NoteBlock.Image? {
        val oldBlock = pgPool.useConnection { it.getNoteBlocksByNoteBlockId(userId, noteBlockId) }
        if (oldBlock == null) return null

        val newImageUrl = saveImageAndRemoveOldIfNotNull(fileSource, oldBlock.imageUrl)

        return pgPool.useConnection { it.saveImageToBlockAndChangeTypeToImage(userId, noteId, noteBlockId, newImageUrl) }
            ?.toNoteBlock() as? NoteBlock.Image
    }

    override suspend fun saveTextToTextBlock(
        userId: Long,
        noteId: Long,
        noteBlockId: Long,
        content: String
    ): NoteBlock.Text? {
        val block = pgPool.useConnection { it.updateContentForTextBlock(userId, noteId, noteBlockId, content) }
            ?.toNoteBlock() as? NoteBlock.Text
        return block
    }

    override suspend fun saveCheckedToTaskListItemBlock(
        userId: Long,
        noteId: Long,
        noteBlockId: Long,
        checked: Boolean
    ): NoteBlock.TaskListItem? {
        val oldBlock = pgPool.useConnection { it.getNoteBlocksByNoteBlockId(userId, noteBlockId) }
        if (oldBlock == null) return null

        return pgPool.useConnection { it.saveCheckedToBlock(userId, noteId, noteBlockId, checked) }
            ?.toNoteBlock() as? NoteBlock.TaskListItem
    }

    override suspend fun saveIndentToBlock(
        userId: Long,
        noteId: Long,
        noteBlockId: Long,
        indent: Int
    ): NoteBlock? {
        return pgPool.useConnection { it.saveIndentToBlock(userId, noteId, noteBlockId, indent) }
            ?.toNoteBlock()
    }

    override suspend fun getNoteFolderById(userId: Long, folderId: Long): NoteFolder? {
        return pgPool.useConnection {
            noteWithFolderRowToModels(it.getNoteFolderById(userId, folderId)).firstOrNull()
        }
    }

    override suspend fun newFolder(userId: Long, folderName: String): NoteFolder {
        return pgPool.useConnection { it.createNewNoteFolder(userId, folderName) }.toFolder()
    }

    override suspend fun changeFolderName(userId: Long, folderId: Long, name: String): NoteFolder? {
        return pgPool.useConnection {
            noteWithFolderRowToModels(it.changeNoteFolderName(userId, folderId, name)).firstOrNull()
        }
    }

    override suspend fun deleteNoteFolder(userId: Long, folderId: Long): NoteFolder? {
        return pgPool.useConnection { it.deleteNoteFolder(userId, folderId)?.toFolder() }
    }

    override suspend fun changeNoteFolder(userId: Long, noteId: Long, folderId: Long?): Note? {
        return pgPool.useConnection { it.changeNoteFolder(userId, noteId, folderId)?.toNote() }
    }
}

private fun NoteUserEntity.toUser(): User = User(id = id, username = username, passwordHash = passwordHash)
private fun NotesEntity.toNote(): Note = Note(id = id, title = title)
private fun NoteFolderEntity.toFolder(notes: List<Note> = emptyList()): NoteFolder = NoteFolder(id = id, name = name, notes = notes)
private fun noteWithFolderRowToModels(
    rows: List<NoteWithFolderRow>,
): List<NoteFolder> =
    rows.groupBy { it.folderId }.map { (folderId, items) ->
        NoteFolder(
            id = folderId,
            name = items.first().folderName,
            notes = items.mapNotNull { item ->
                val noteId = item.noteId ?: return@mapNotNull null
                val title = item.noteTitle ?: return@mapNotNull null
                Note(id = noteId, title = title)
            },
        )
    }

private fun noteWithBlockRowToModels(
    rows: List<NoteWithBlockRow>,
): List<Note> =
    rows.groupBy { it.id }.map { (noteId, items) ->
        Note(
            id = noteId,
            title = items.first().title,
            tags = items.first().tags.values,
            blocks = items.mapNotNull { item ->
                NoteBlockEntity(
                    id = item.blockId ?: return@mapNotNull null,
                    noteId = noteId,
                    type = item.type!!,
                    sortOrder = item.sortOrder!!,
                    textContent = item.textContent,
                    imageUrl = item.imageUrl,
                    checked = item.checked!!,
                    indent = item.indent!!,
                ).toNoteBlock()
            }
        )
    }

private fun NoteBlockEntity.toNoteBlock(): NoteBlock = when (type) {
    NoteBlockEntity.BLOCK_TYPE_H1 -> NoteBlock.Text.H1(blockId = id, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_H2 -> NoteBlock.Text.H2(blockId = id, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_H3 -> NoteBlock.Text.H3(blockId = id, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_H4 -> NoteBlock.Text.H4(blockId = id, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_H5 -> NoteBlock.Text.H5(blockId = id, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_H6 -> NoteBlock.Text.H6(blockId = id, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_TEXT -> NoteBlock.Text.Content(blockId = id, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_IMAGE -> NoteBlock.Image(blockId = id, imageUrl)
    NoteBlockEntity.BLOCK_TYPE_TASK_LIST_ITEM -> NoteBlock.TaskListItem(blockId = id, checked, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_BULLET_LIST_ITEM -> NoteBlock.BulletListItem(blockId = id, indent, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_ORDERED_LIST_ITEM -> NoteBlock.OrderedListItem(blockId = id, indent, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_CODE -> NoteBlock.Code(blockId = id, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_HR -> NoteBlock.Hr(blockId = id)
    NoteBlockEntity.BLOCK_TYPE_QUOTE -> NoteBlock.Text.Quote(blockId = id, textContent ?: "")
    NoteBlockEntity.BLOCK_TYPE_TABLE -> NoteBlock.Table(blockId = id, parseTableRows(textContent))
    else -> error("not valid block type $type")
}

private fun BlockType.toEntityType(): String {
    return when (this) {
        BlockType.TEXT -> NoteBlockEntity.BLOCK_TYPE_TEXT
        BlockType.IMAGE -> NoteBlockEntity.BLOCK_TYPE_IMAGE
        BlockType.H1 -> NoteBlockEntity.BLOCK_TYPE_H1
        BlockType.H2 -> NoteBlockEntity.BLOCK_TYPE_H2
        BlockType.H3 -> NoteBlockEntity.BLOCK_TYPE_H3
        BlockType.H4 -> NoteBlockEntity.BLOCK_TYPE_H4
        BlockType.H5 -> NoteBlockEntity.BLOCK_TYPE_H5
        BlockType.H6 -> NoteBlockEntity.BLOCK_TYPE_H6
        BlockType.TASK_LIST_ITEM -> NoteBlockEntity.BLOCK_TYPE_TASK_LIST_ITEM
        BlockType.BULLET_LIST_ITEM -> NoteBlockEntity.BLOCK_TYPE_BULLET_LIST_ITEM
        BlockType.ORDERED_LIST_ITEM -> NoteBlockEntity.BLOCK_TYPE_ORDERED_LIST_ITEM
        BlockType.CODE -> NoteBlockEntity.BLOCK_TYPE_CODE
        BlockType.HR -> NoteBlockEntity.BLOCK_TYPE_HR
        BlockType.QUOTE -> NoteBlockEntity.BLOCK_TYPE_QUOTE
        BlockType.TABLE -> NoteBlockEntity.BLOCK_TYPE_TABLE
    }
}

suspend fun saveImageAndRemoveOldIfNotNull(
    fileSource: AsyncRawSource,
    oldImageUrl: String?
): String {
    val fileName = Uuid.random().toString() + ".webp"
    val filePath = Path(Config.UPLOAD_DIR, fileName).toString()

    currentLogger().trace("Compressing and saving image via FFmpeg pipeline to $filePath")
    val io = currentCoroutineContext().poller.io
    val result = io.compressImageSourceToWebp(
        doSendInput = { sink ->
            sink.transferFrom(fileSource)
        },
        doTransferData = { source ->
            val finalSink = fileSink(filePath).buffered()
            try {
                source.transferTo(finalSink)
                finalSink.flush()
            } finally {
                finalSink.close()
            }
        }
    )
    result.getOrThrow()
    currentLogger().trace("Save image finished to $filePath")

    if (oldImageUrl != null) {
        removeFile(imageUrlToLocalPath(oldImageUrl))
    }

    return "/attachments/$fileName"
}

fun imageUrlToLocalPath(url: String): String {
    return Path(Config.UPLOAD_DIR, imageFileName(url)).toString()
}

fun imageFileName(url: String): String {
    return url.substringAfterLast("/")
}