package kio.note.database

import kio.postgres.types.PgInt4
import kio.postgres.types.PgInt8
import kio.postgres.types.PgTimestampTz
import kio.postgres.types.PgText
import kio.postgres.conn.PgConnection
import kio.postgres.conn.TransactionScope
import kio.postgres.conn.exec
import kio.postgres.conn.param
import kio.postgres.conn.query
import kio.postgres.conn.transaction
import kio.postgres.types.PgArray
import kio.postgres.types.PgBool
import kio.postgres.types.PostgresBoolSerializer
import kio.postgres.types.PostgresInt4Serializer
import kio.postgres.types.PostgresInt8Serializer
import kio.postgres.types.PostgresTextSerializer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.toCollection
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable

suspend fun PgConnection.createUser(userName: String, passwordHash: String): NoteUserEntity? {
    val ret: Flow<NoteUserEntity> = query(
        """
        insert into users (
            username,
            password_hash
        )
        values ($1, $2)
        ON CONFLICT (username) DO NOTHING
        returning id, username, password_hash, create_at
        """.trimIndent()
    ) {
        param(userName, PostgresTextSerializer)
        param(passwordHash, PostgresTextSerializer)
    }
    return ret.firstOrNull()
}

suspend fun PgConnection.createSession(userId: Long, sessionId: String) {
    val ret = exec(
        """
            insert into sessions(
                id,
                user_id
            )
            values ($1, $2)
            """.trimIndent()
    ) {
        param(sessionId, PostgresTextSerializer)
        param(userId, PostgresInt8Serializer)
    }

    if (ret != "INSERT 0 1") {
        error("create session failed $ret")
    }
}

suspend fun PgConnection.deleteSession(sessionId: String) {
    exec("delete from sessions where id = $1") {
        param(sessionId, PostgresTextSerializer)
    }
}

suspend fun PgConnection.getUserIdBySessionId(sessionId: String): Long? {
    @Serializable
    class UserId(val userId: PgInt8)

    return query<UserId>(
        """
            select user_id
            from sessions
            where id = $1
            limit 1
            """.trimIndent()
    ) {
        param(sessionId, PostgresTextSerializer)
    }.firstOrNull()?.userId
}

suspend fun PgConnection.getUserByUsername(userName: String): NoteUserEntity? {
    val ret: Flow<NoteUserEntity> = query(
        """
        select *
        from users
        where username = $1
        limit 1
        """.trimIndent()
    ) {
        param(userName, PostgresTextSerializer)
    }
    return ret.firstOrNull()
}

suspend fun PgConnection.deleteNoteById(id: Long) {
    exec("delete from notes where id = $1") {
        param(id, PostgresInt8Serializer)
    }
}

suspend fun PgConnection.createNoteForUser(title: PgText, userId: Long): NotesEntity {
    val ret: Flow<NotesEntity> = query(
        """
            insert into notes(title, user_id)
            values ($1, $2)
            returning id, title, create_at, update_at, user_id, note_folder_id, tags
        """.trimIndent()
    ) {
        param(title, PostgresTextSerializer)
        param(userId, PostgresInt8Serializer)
    }
    return ret.firstOrNull() ?: error("note create failed")
}

data class NewBlockRecord(
    val type: String,
    val textContent: String,
    val checked: Boolean = false,
    val indent: Int = 0,
)

/**
 * add multiple blocks in order after [afterBlockId] (or at head if null)
 */
suspend fun PgConnection.createBlocksAfter(
    userId: Long,
    noteId: Long,
    afterBlockId: Long?,
    blocks: List<NewBlockRecord>,
): List<NoteBlockEntity>? = transaction { t ->
    if (!t.noteBelongsToUser(userId, noteId)) return@transaction null
    if (blocks.isEmpty()) return@transaction emptyList()

    val sortOrders = t.findInsertSortOrders(noteId, afterBlockId, blocks.size) ?: return@transaction null
    val created = mutableListOf<NoteBlockEntity>()
    for ((index, block) in blocks.withIndex()) {
        val ret: Flow<NoteBlockEntity> = t.query(
            """
                insert into note_blocks(
                    note_id,
                    type,
                    sort_order,
                    text_content,
                    checked,
                    indent
                )
                values ($1, $2, $3, $4, $5, $6)
                returning id, note_id, type, sort_order, text_content, image_url, checked, indent
            """.trimIndent(),
        ) {
            param(noteId, PostgresInt8Serializer)
            param(block.type, PostgresTextSerializer)
            param(sortOrders[index], PostgresInt8Serializer)
            param(block.textContent, PostgresTextSerializer)
            param(block.checked, PostgresBoolSerializer)
            param(block.indent, PostgresInt4Serializer)
        }
        created.add(ret.firstOrNull() ?: error("can not create note block."))
    }
    t.touchNote(noteId)
    created
}

/**
 * add block to head if [afterBlockId] is null
 */
suspend fun PgConnection.createBlockAfter(
    userId: Long,
    noteId: Long,
    noteBlockType: String,
    afterBlockId: Long?,
    indent: Int = 0,
): NoteBlockEntity? = transaction { t ->
    if (!t.noteBelongsToUser(userId, noteId)) return@transaction null

    val sortOrder = t.findInsertSortOrder(noteId, afterBlockId)
    val ret: Flow<NoteBlockEntity> = t.query(
        """
            insert into note_blocks(
                note_id,
                type,
                sort_order,
                indent
            )
            values ($1, $2, $3, $4)
            returning id, note_id, type, sort_order, text_content, image_url, checked, indent
        """.trimIndent(),
    ) {
        param(noteId, PostgresInt8Serializer)
        param(noteBlockType, PostgresTextSerializer)
        param(sortOrder, PostgresInt8Serializer)
        param(indent, PostgresInt4Serializer)
    }
    t.touchNote(noteId)
    ret.firstOrNull() ?: error("can not create note block.")
}

suspend fun PgConnection.getAllNote(userId: Long): List<NotesEntity> {
    val ret: Flow<NotesEntity> = query("""
        select * from notes where user_id = $1 order by update_at desc
    """.trimIndent()) {
        param(userId, PostgresInt8Serializer)
    }
    val list = mutableListOf<NotesEntity>()
    ret.toCollection(list)
    return list
}

suspend fun PgConnection.updateContentForTextBlock(
    userId: Long,
    noteId: Long,
    noteBlockId: Long,
    content: String,
): NoteBlockEntity? = transaction { t ->
    if (!t.blocksBelongsToUser(userId, noteBlockId)) return@transaction null
    val ret: Flow<NoteBlockEntity> = t.query(
        """
        update note_blocks
        set text_content = $1
        where id = $2 and note_id = $3
        returning id, note_id, type, sort_order, text_content, image_url, checked, indent
        """.trimIndent()
    ) {
        param(content, PostgresTextSerializer)
        param(noteBlockId, PostgresInt8Serializer)
        param(noteId, PostgresInt8Serializer)
    }
    t.touchNote(noteId)
    ret.firstOrNull()
}

suspend fun PgConnection.changeNoteTitle(userId: Long, noteId: PgInt8, title: PgText): NotesEntity? = transaction { t ->
    val ret: Flow<NotesEntity> = t.query(
        """
        update notes
        set title = $2, update_at = now()
        where id = $1 and user_id = $3
        returning id, title, create_at, update_at, user_id, note_folder_id, tags
        """.trimIndent()
    ) {
        param(noteId, PostgresInt8Serializer)
        param(title, PostgresTextSerializer)
        param(userId, PostgresInt8Serializer)
    }
    t.touchNote(noteId)
    ret.firstOrNull()
}

@Serializable
data class NoteWithBlockRow(
    val id: PgInt8,
    val title: PgText,
    val createAt: PgTimestampTz,
    val updateAt: PgTimestampTz,
    val userId: PgInt8,
    val folderId: PgInt8?,
    val tags: PgArray<PgText>,
    val blockId: PgInt8?,
    val type: PgText?,
    val sortOrder: PgInt8?,
    val textContent: PgText?,
    val imageUrl: PgText?,
    val checked: PgBool?,
    val indent: PgInt4?,
)

suspend fun PgConnection.getNoteByIdAndBlocks(userId: Long, noteId: PgInt8): List<NoteWithBlockRow> {
    val rows = query<NoteWithBlockRow>(
        """
        select n.id, n.title, n.create_at, n.update_at, n.user_id, n.note_folder_id, n.tags,
               b.id as block_id, b.type, b.sort_order, b.text_content, b.image_url, b.checked, b.indent
        from notes n
        left join note_blocks b on b.note_id = n.id
        where n.id = $1 and n.user_id = $2
        order by b.sort_order, b.id
    """.trimIndent()
    ) {
        param(noteId, PostgresInt8Serializer)
        param(userId, PostgresInt8Serializer)
    }

    return rows.toList()
}

suspend fun PgConnection.getNoteBlocksByNoteBlockId(userId: Long, noteBlockId: PgInt8): NoteBlockEntity? = transaction { t ->
    if (!t.blocksBelongsToUser(userId, noteBlockId)) return@transaction null

    val ret: Flow<NoteBlockEntity> =
        t.query("select * from note_blocks where id = $1 order by sort_order") {
            param(noteBlockId, PostgresInt8Serializer)
        }
    ret.firstOrNull()
}

suspend fun PgConnection.getNoteBlocksById(userId: Long, noteId: Long): List<NoteBlockEntity> {
    val ret = getNoteBlocksFlow(userId, noteId)
    val list = mutableListOf<NoteBlockEntity>()
    ret.toCollection(list)
    return list
}

fun PgConnection.getNoteBlocksFlow(userId: Long, noteId: Long): Flow<NoteBlockEntity> {
    val ret: Flow<NoteBlockEntity> =
        query("""
            select * from note_blocks 
            where note_id = $1
            order by sort_order
        """.trimIndent()) {
            param(noteId, PostgresInt8Serializer)
            param(userId, PostgresInt8Serializer)
        }
    return ret
}

// return image_url or null if not image block
suspend fun PgConnection.deleteBlockById(userId: Long, noteId: Long, blockId: Long): String? = transaction { t ->
    if (!t.blocksBelongsToUser(userId, blockId)) return@transaction null

    @Serializable data class Ret(@SerialName("image_url") val imageUrl: PgText?)
    val ret = t.query<Ret>("""
        delete from note_blocks
        where id = $1
        returning image_url
    """.trimIndent()) {
        param(blockId, PostgresInt8Serializer)
    }
    t.touchNote(noteId = noteId)
    ret.firstOrNull()?.imageUrl
}

suspend fun PgConnection.saveImageToBlockAndChangeTypeToImage(
    userId: Long,
    noteId: Long,
    noteBlockId: Long,
    imageUrl: String
): NoteBlockEntity? = transaction { t ->
    if (!t.blocksBelongsToUser(userId, noteBlockId)) return@transaction null
    val ret: Flow<NoteBlockEntity> = t.query(
        """
        update note_blocks 
        set image_url = $1,
            type = 'image',
            text_content = NULL
        where id = $2
        returning id, note_id, type, sort_order, text_content, image_url, checked, indent
        """.trimIndent(),
    ) {
        param(imageUrl, PostgresTextSerializer)
        param(noteBlockId, PostgresInt8Serializer)
    }

    t.touchNote(noteId)
    ret.firstOrNull()
}

suspend fun PgConnection.saveCheckedToBlock(
    userId: Long,
    noteId: Long,
    noteBlockId: Long,
    checked: Boolean
): NoteBlockEntity? = transaction { t ->
    if (!t.blocksBelongsToUser(userId, noteBlockId)) return@transaction null
    val ret: Flow<NoteBlockEntity> = t.query(
        """
        update note_blocks
        set checked = $1,
            type = 'task-list-item'
        where id = $2
        returning id, note_id, type, sort_order, text_content, image_url, checked, indent
        """.trimIndent(),
    ) {
        param(checked, PostgresBoolSerializer)
        param(noteBlockId, PostgresInt8Serializer)
    }

    t.touchNote(noteId)
    ret.firstOrNull()
}

suspend fun PgConnection.saveIndentToBlock(
    userId: Long,
    noteId: Long,
    noteBlockId: Long,
    indent: Int
): NoteBlockEntity? = transaction { t ->
    if (!t.blocksBelongsToUser(userId, noteBlockId)) return@transaction null
    val ret: Flow<NoteBlockEntity> = t.query(
        """
        update note_blocks
        set indent = $1
        where id = $2 and note_id = $3
        returning id, note_id, type, sort_order, text_content, image_url, checked, indent
        """.trimIndent(),
    ) {
        param(indent, PostgresInt4Serializer)
        param(noteBlockId, PostgresInt8Serializer)
        param(noteId, PostgresInt8Serializer)
    }

    t.touchNote(noteId)
    ret.firstOrNull()
}

suspend fun PgConnection.updateImageBlock(
    userId: Long,
    noteId: Long,
    noteBlockId: Long,
    imageUrl: String
): NoteBlockEntity? = transaction { t ->
    if (!t.blocksBelongsToUser(userId, noteBlockId)) return@transaction null

    val ret: Flow<NoteBlockEntity> = t.query(
        """
        update note_blocks set image_url = $1 where id = $2
        returning id, note_id, type, sort_order, text_content, image_url, checked, indent
        """.trimIndent(),
    ) {
        param(imageUrl, PostgresTextSerializer)
        param(noteBlockId, PostgresInt8Serializer)
    }
    t.touchNote(noteId)
    ret.firstOrNull()
}

suspend fun PgConnection.updateNoteBlock(
    userId: Long,
    noteId: Long,
    noteBlockId: Long,
    noteBlockType: String,
    textContent: String,
    checked: Boolean = false,
    indent: Int = 0,
): NoteBlockEntity? = transaction { t ->
    if (!t.blocksBelongsToUser(userId, noteBlockId)) return@transaction null

    val ret: Flow<NoteBlockEntity> = t.query("""
        update note_blocks 
        set 
            type = $1,
            text_content = $2,
            checked = $3,
            indent = $4
        where id = $5
        returning id, note_id, type, sort_order, text_content, image_url, checked, indent
    """.trimIndent()) {
        param(noteBlockType, PostgresTextSerializer)
        param(textContent, PostgresTextSerializer)
        param(checked, PostgresBoolSerializer)
        param(indent, PostgresInt4Serializer)
        param(noteBlockId, PostgresInt8Serializer)
    }
    t.touchNote(noteId)
    ret.firstOrNull()
}

suspend fun PgConnection.changeNoteFolder(userId: Long, noteId: Long, folderId: Long?): NotesEntity? {
    val ret: Flow<NotesEntity> = query("""
        update notes
        set
            note_folder_id = $1
        where id = $2 and user_id = $3
        returning id, title, create_at, update_at, user_id, note_folder_id, tags 
    """.trimIndent()) {
        param(folderId, PostgresInt8Serializer.nullable)
        param(noteId, PostgresInt8Serializer)
        param(userId, PostgresInt8Serializer)
    }

    return ret.firstOrNull()
}

suspend fun PgConnection.deleteNoteFolder(userId: Long, folderId: Long): NoteFolderEntity? {
    val ret: Flow<NoteFolderEntity> = query("""
        delete from note_folders
        where id = $1 and user_id = $2
        returning id, user_id, folder_name, create_at
    """.trimIndent()) {
        param(folderId, PostgresInt8Serializer)
        param(userId, PostgresInt8Serializer)
    }

    return ret.firstOrNull()
}

suspend fun PgConnection.getAllNoteFolder(
    userId: Long,
    excludedFolderIds: List<Long>,
): List<NoteWithFolderRow> {
    val excludeClause = if (excludedFolderIds.isEmpty()) {
        ""
    } else {
        val placeholders = excludedFolderIds.indices.joinToString(", ") {
            $$"$$${it + 2}"
        }
        "and note_folders.id not in ($placeholders)"
    }

    val ret: Flow<NoteWithFolderRow> = query("""
        select
            note_folders.id as folder_id,
            note_folders.folder_name as folder_name,
            notes.id,
            notes.title
        from note_folders
        left join notes
            on notes.note_folder_id = note_folders.id
        where note_folders.user_id = $1
        $excludeClause
        order by note_folders.create_at desc
    """.trimIndent()) {
        param(userId, PostgresInt8Serializer)
        excludedFolderIds.forEach {
            param(it, PostgresInt8Serializer)
        }
    }

    return ret.toList()
}

suspend fun PgConnection.changeNoteFolderName(userId: Long, folderId: Long, folderName: String): List<NoteWithFolderRow> {
    return transaction { t ->
        t.exec("""
            update note_folders
            set
                folder_name = $1
            where id = $2 and user_id = $3
            returning id, user_id, folder_name, create_at
        """.trimIndent()) {
            param(folderName, PostgresTextSerializer)
            param(folderId, PostgresInt8Serializer)
            param(userId, PostgresInt8Serializer)
        }

        t.getNoteFolderById(userId, folderId)
    }
}

@Serializable
data class NoteWithFolderRow(
    @SerialName("folder_id")
    val folderId: PgInt8,
    @SerialName("folder_name")
    val folderName: PgText,
    @SerialName("id")
    val noteId: PgInt8?,
    @SerialName("title")
    val noteTitle: PgText?,
)

suspend fun PgConnection.getNoteFolderById(userId: Long, folderId: Long): List<NoteWithFolderRow> {
    return transaction { t ->
        t.getNoteFolderById(userId, folderId)
    }
}

suspend fun PgConnection.removeNoteTagAndReturnUpdated(userId: Long, noteId: Long, tag: String): PgArray<PgText>? = transaction { t ->
    if (!t.noteBelongsToUser(userId, noteId)) return@transaction null

    val normalized = tag.trim()

    @Serializable class Tags(val value: PgArray<PgText>)
    val ret: Flow<Tags> = t.query<Tags>(
        """
        select tags from notes where id = $1 limit 1
        """.trimIndent()
    ) {
        param(noteId, PostgresInt8Serializer)
    }

    val tags = ret.firstOrNull()?.value ?: return@transaction null
    if (!tags.values.contains(normalized)) return@transaction null

    val ret2: Flow<Tags> = t.query<Tags>(
        """
        update notes
        set tags = array_remove(tags, $2)
        where id = $1 and user_id = $3
        returning tags
        """.trimIndent()
    ) {
        param(noteId, PostgresInt8Serializer)
        param(normalized, PostgresTextSerializer)
        param(userId, PostgresInt8Serializer)
    }

    val retTags = ret2.firstOrNull()?.value ?: return@transaction null

    t.touchNote(noteId)
    retTags
}

suspend fun PgConnection.addNoteTagAndReturnUpdated(userId: Long, noteId: Long, tag: String): PgArray<PgText>? = transaction { t ->
    if (!t.noteBelongsToUser(userId, noteId)) return@transaction null

    val normalized = tag.trim()

    @Serializable class Tags(val value: PgArray<PgText>)
    val ret: Flow<Tags> = t.query<Tags>(
        """
        select tags from notes where id = $1 limit 1
        """.trimIndent()
    ) {
        param(noteId, PostgresInt8Serializer)
    }

    val tags = ret.firstOrNull()?.value ?: return@transaction null
    if (tags.values.contains(normalized)) return@transaction null

    val ret2: Flow<Tags> = t.query<Tags>("""
        update notes
        set tags = array_append(tags, $2)
        where id = $1 and user_id = $3
        returning tags
    """.trimIndent()) {
        param(noteId, PostgresInt8Serializer)
        param(normalized, PostgresTextSerializer)
        param(userId, PostgresInt8Serializer)
    }

    val retTags = ret2.firstOrNull()?.value ?: return@transaction null

    t.touchNote(noteId)
    retTags
}

private suspend fun TransactionScope.getNoteFolderById(userId: Long, folderId: Long): List<NoteWithFolderRow> {
    val ret: Flow<NoteWithFolderRow> = query("""
        select 
            note_folders.id as folder_id,
            note_folders.folder_name as folder_name,
            notes.id,
            notes.title
        from note_folders
        left join notes
            on notes.note_folder_id = note_folders.id
        where note_folders.id = $1 and note_folders.user_id = $2
    """.trimIndent()) {
        param(folderId, PostgresInt8Serializer)
        param(userId, PostgresInt8Serializer)
    }

    return ret.toList()
}

suspend fun PgConnection.getNoteFolderByNoteId(userId: Long, noteId: Long): List<NoteWithFolderRow> {
    val ret: Flow<NoteWithFolderRow> = query("""
        select 
            note_folders.id as folder_id,
            note_folders.folder_name as folder_name,
            notes.id,
            notes.title
        from note_folders
        left join notes
            on notes.note_folder_id = note_folders.id
        where notes.id = $1 and
            notes.user_id = $2
    """.trimIndent()) {
        param(noteId, PostgresInt8Serializer)
        param(userId, PostgresInt8Serializer)
    }

    return ret.toList()
}

suspend fun PgConnection.createNewNoteFolder(userId: Long, folderName: String): NoteFolderEntity {
    val ret: Flow<NoteFolderEntity> = query("""
        insert into note_folders(
            user_id,
            folder_name
        )
        values ($1, $2)
        returning id, user_id, folder_name, create_at
    """.trimIndent()) {
        param(userId, PostgresInt8Serializer)
        param(folderName, PostgresTextSerializer)
    }

    return ret.first()
}

private suspend fun TransactionScope.touchNote(noteId: Long) {
    exec("""
        update notes set update_at = now() where id = $1
    """.trimIndent()) {
        param(noteId, PostgresInt8Serializer)
    }
}

private suspend fun TransactionScope.findInsertSortOrders(
    noteId: Long,
    afterBlockId: Long?,
    count: Int,
): List<Long>? {
    if (count <= 0) return emptyList()

    @Serializable
    data class Sort(
        @SerialName("sort_order") val value: PgInt8
    )

    if (afterBlockId == null) {
        val firstSortOrder = query<Sort>(
            """
            select sort_order from note_blocks
            where note_id = $1
            order by sort_order
            limit 1
            """.trimIndent()
        ) {
            param(noteId, PostgresInt8Serializer)
        }.firstOrNull()

        val base = firstSortOrder?.value
        return if (base == null) {
            List(count) { i -> (i + 1) * 1000L }
        } else {
            List(count) { i -> base - (count - i) * 1000L }
        }
    }

    val currentSortOrder = query<Sort>(
        """
        select sort_order from note_blocks
        where note_id = $1 and id = $2
        """.trimIndent()
    ) {
        param(noteId, PostgresInt8Serializer)
        param(afterBlockId, PostgresInt8Serializer)
    }.firstOrNull() ?: return null

    val nextSortOrder = query<Sort>(
        """
        select sort_order from note_blocks
        where note_id = $1 AND sort_order > $2
        order by sort_order
        limit 1
        """.trimIndent()
    ) {
        param(noteId, PostgresInt8Serializer)
        param(currentSortOrder.value, PostgresInt8Serializer)
    }.firstOrNull()

    if (nextSortOrder == null) {
        return List(count) { i -> currentSortOrder.value + (i + 1) * 1000L }
    }

    val gap = nextSortOrder.value - currentSortOrder.value
    if (gap > count) {
        val step = gap / (count + 1)
        return List(count) { i -> currentSortOrder.value + step * (i + 1) }
    }

    val shift = (count + 1) * 1000L
    exec(
        """
        update note_blocks
        set sort_order = sort_order + $1
        where note_id = $2 and sort_order > $3
        """.trimIndent()
    ) {
        param(shift, PostgresInt8Serializer)
        param(noteId, PostgresInt8Serializer)
        param(currentSortOrder.value, PostgresInt8Serializer)
    }
    return List(count) { i -> currentSortOrder.value + (i + 1) * 1000L }
}

private suspend fun TransactionScope.findInsertSortOrder(noteId: Long, afterBlockId: Long?): Long {
    @Serializable
    data class Sort(
        @SerialName("sort_order") val value: PgInt8
    )

    if (afterBlockId == null) {
        val firstSortOrder = query<Sort>(
            """
            select sort_order from note_blocks
            where note_id = $1
            order by sort_order
            limit 1
            """.trimIndent()
        ) {
            param(noteId, PostgresInt8Serializer)
        }.firstOrNull()

        return firstSortOrder?.value?.minus(1000L) ?: 1000L
    }

    val currentSortOrder: Sort = query<Sort>(
        """
        select sort_order from note_blocks
        where note_id = $1 and id = $2
        """.trimIndent()
    ) {
        param(noteId, PostgresInt8Serializer)
        param(afterBlockId, PostgresInt8Serializer)
    }
        .firstOrNull() ?: error("no sort order")

    val nextSortOrder: Sort? = query<Sort>(
        """
        select sort_order from note_blocks
        where note_id = $1 AND sort_order > $2
        order by sort_order
        limit 1
        """.trimIndent()
    ) {
        param(noteId, PostgresInt8Serializer)
        param(currentSortOrder.value, PostgresInt8Serializer)
    }
        .firstOrNull()

    if (nextSortOrder == null) {
        return currentSortOrder.value + 1000
    }

    // 1 2
    val ret = (currentSortOrder.value + nextSortOrder.value) / 2
    if (ret <= currentSortOrder.value || ret >= nextSortOrder.value) {
        reassignSortOrders(noteId)
        return findInsertSortOrder(noteId, afterBlockId)
    }
    return ret
}

private suspend fun TransactionScope.reassignSortOrders(noteId: Long) {
    exec(
        """
        with ordered as (
            select id,
                   row_number() over (order by sort_order, id) * 1000 as new_order
            from note_blocks
            where note_id = $1
        )
        update note_blocks as b
        set sort_order = ordered.new_order
        from ordered
        where b.id = ordered.id
        """.trimIndent()
    ) {
        param(noteId, PostgresInt8Serializer)
    }
}

private suspend fun TransactionScope.blocksBelongsToUser(
    userId: Long,
    blockId: Long,
): Boolean {
    @Serializable
    data class Result(val belongs: PgBool)

    return query<Result>("""
        select exists(
            select 1
            from note_blocks b
            join notes n on n.id = b.note_id
            where b.id = $1 and n.user_id = $2
        ) as belongs
    """.trimIndent()) {
        param(blockId, PostgresInt8Serializer)
        param(userId, PostgresInt8Serializer)
    }.first().belongs
}

private suspend fun TransactionScope.noteBelongsToUser(
    userId: Long,
    noteId: Long,
): Boolean {
    @Serializable
    data class Result(val belongs: PgBool)

    return query<Result>("""
        select exists(
            select 1
            from notes
            where id = $1 and user_id = $2
        ) as belongs
    """.trimIndent()) {
        param(noteId, PostgresInt8Serializer)
        param(userId, PostgresInt8Serializer)
    }.first().belongs
}