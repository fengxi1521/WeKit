package com.xiao.feng.features.items.chat

import android.database.Cursor
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.items.chat.ConversationAggregation.FOLDER_PREFIX
import com.xiao.feng.features.items.chat.ConversationAggregationIntent.isFolderId
import com.xiao.feng.features.items.chat.ConversationAggregationSql.ContactTable
import com.xiao.feng.features.items.chat.ConversationAggregationSql.ConversationTable
import com.xiao.feng.features.items.chat.ConversationAggregationSql.FLAG_HIGH_MASK
import com.xiao.feng.features.items.chat.ConversationAggregationSql.FLAG_TIME_MASK
import com.xiao.feng.features.items.chat.ConversationAggregationSql.SQLITE_BIND_CHUNK_SIZE
import com.xiao.feng.features.items.chat.ConversationAggregationSql.WeChatFolderPlaceholder
import com.xiao.feng.features.items.chat.ConversationAggregationSql.autoFolderMembersSql
import com.xiao.feng.features.items.chat.ConversationAggregationSql.placeholders
import com.xiao.feng.features.items.chat.ConversationAggregationSummary.FolderSummary
import com.xiao.feng.features.items.chat.ConversationAggregationSummary.StoredFolderRow
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.data.structured.ConversationFolder as ChatFolder
import com.xiao.feng.data.structured.ConversationFolderType as FolderType

/**
 * Stateless WeChat database row queries and materialized folder row writers for
 * [ConversationAggregation]. Callers own transactions, query-rewrite suppression and
 * in-memory caches; nothing here reads feature instance state.
 */
object ConversationAggregationStore {

    private const val TAG = "AggregateChats"

    fun readFolderRowPinHigh(folderId: String): Long =
        WeDatabaseApi.rawQuery(
            "SELECT ${ConversationTable.FLAG} FROM ${ConversationTable.NAME} " +
                    "WHERE ${ConversationTable.USERNAME}=? LIMIT 1",
            arrayOf(folderId)
        ).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) and FLAG_HIGH_MASK else 0L
        }

    /**
     * Restores [ConversationTable.PARENT_REF] = [folderId] for any member whose row was
     * replaced by WeChat's own conversation update without a parentRef. Only rows where
     * parentRef is currently NULL or '' are touched — rows already mapped to this folder
     * (or to another folder) are left unchanged.
     */
    fun reanchorFolderMembers(folderId: String, members: List<String>) {
        if (members.isEmpty()) return
        members.chunked(SQLITE_BIND_CHUNK_SIZE - 1).forEach { chunk ->
            WeDatabaseApi.execStatement(
                """
                UPDATE ${ConversationTable.NAME}
                SET ${ConversationTable.PARENT_REF}=?
                WHERE ${ConversationTable.USERNAME} IN (${placeholders(chunk.size)})
                  AND (${ConversationTable.PARENT_REF} IS NULL OR ${ConversationTable.PARENT_REF}='')
                """.trimIndent(),
                arrayOf(folderId, *chunk.toTypedArray())
            )
        }
    }

    fun hasBoundRows(folderId: String): Boolean =
        WeDatabaseApi.rawQuery(
            "SELECT 1 FROM ${ConversationTable.NAME} WHERE ${ConversationTable.PARENT_REF}=? LIMIT 1",
            arrayOf(folderId)
        ).use { it.moveToFirst() }

    /** Transaction that materializes missing manual rows and binds [members] under [ChatFolder.id]. */
    fun ensureFolderMembersBound(folder: ChatFolder, members: List<String>) {
        WeDatabaseApi.transaction {
            ensureManualMemberRows(listOf(folder), members)
            members.chunked(SQLITE_BIND_CHUNK_SIZE - 1).forEach { chunk ->
                WeDatabaseApi.execStatement(
                    """
                    UPDATE ${ConversationTable.NAME}
                    SET ${ConversationTable.PARENT_REF}=?
                    WHERE ${ConversationTable.USERNAME} IN (${placeholders(chunk.size)})
                      AND (${ConversationTable.PARENT_REF} IS NULL OR ${ConversationTable.PARENT_REF}=''
                           OR ${ConversationTable.PARENT_REF}=? OR ${ConversationTable.PARENT_REF}=?)
                    """.trimIndent(),
                    arrayOf(
                        folder.id, *chunk.toTypedArray(),
                        WeChatFolderPlaceholder.CONVERSATION_BOX,
                        WeChatFolderPlaceholder.MESSAGE_FOLD,
                    )
                )
            }
        }
    }

    /**
     * 手动归拢成员里已经退出 (或被踢、群解散) 的群: 这些群在 rcontact 里已经没有记录。
     * 只要成员已经不在群里, 就不该再在归拢里占一行。
     */
    fun findVanishedGroups(folders: List<ChatFolder>): Set<String> {
        val rooms = folders.asSequence()
            .filter { it.type == FolderType.MANUAL }
            .flatMap { it.members.asSequence() }
            .filter { it.endsWith("@chatroom") }
            .distinct()
            .toList()
        if (rooms.isEmpty() || !WeDatabaseApi.isReady) return emptySet()
        val alive = linkedSetOf<String>()
        rooms.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
            val checked = runCatching {
                queryUsernames(
                    "SELECT ${ContactTable.USERNAME} FROM ${ContactTable.NAME} " +
                            "WHERE ${ContactTable.USERNAME} IN (${placeholders(chunk.size)})",
                    *chunk.toTypedArray()
                )
            }.onFailure { WeLogger.w(TAG, "failed to check vanished groups", it) }
            // 查询失败时按"都还在"处理, 不能把成员列表一次性清空。
            if (checked.isFailure) return emptySet()
            alive += checked.getOrThrow()
        }
        return rooms.filterTo(linkedSetOf()) { it !in alive }
    }

    fun readCurrentMemberOwners(): Map<String, String> {
        val result = linkedMapOf<String, String>()
        WeDatabaseApi.rawQuery(
            "SELECT ${ConversationTable.USERNAME}, ${ConversationTable.PARENT_REF} " +
                    "FROM ${ConversationTable.NAME} WHERE ${ConversationTable.PARENT_REF} LIKE ?",
            arrayOf("$FOLDER_PREFIX%")
        ).use { cursor ->
            while (cursor.moveToNext()) result[cursor.getString(0)] = cursor.getString(1)
        }
        return result
    }

    fun readStoredFolderRows(): Map<String, StoredFolderRow> {
        val result = linkedMapOf<String, StoredFolderRow>()
        WeDatabaseApi.rawQuery(
            "$storedFolderRowSelect WHERE ${ConversationTable.USERNAME} LIKE ?",
            arrayOf("$FOLDER_PREFIX%")
        ).use { cursor -> cursor.readStoredFolderRowsInto(result) }
        return result
    }

    fun readStoredFolderRows(folderIds: Collection<String>): Map<String, StoredFolderRow> {
        if (folderIds.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, StoredFolderRow>()
        folderIds.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { ids ->
            WeDatabaseApi.rawQuery(
                "$storedFolderRowSelect WHERE ${ConversationTable.USERNAME} IN (${placeholders(ids.size)})",
                ids.toTypedArray()
            ).use { cursor -> cursor.readStoredFolderRowsInto(result) }
        }
        return result
    }

    private fun Cursor.readStoredFolderRowsInto(result: MutableMap<String, StoredFolderRow>) {
        while (moveToNext()) {
            result[getStringOrEmpty(ConversationTable.USERNAME)] = StoredFolderRow(
                flag = getLongOrZero(ConversationTable.FLAG),
                attrFlag = getIntOrZero(ConversationTable.ATTR_FLAG),
                summary = FolderSummary(
                    digest = getStringOrEmpty(ConversationTable.DIGEST),
                    digestUser = getStringOrEmpty(ConversationTable.DIGEST_USER),
                    isSend = getIntOrZero(ConversationTable.IS_SEND),
                    status = getIntOrZero(ConversationTable.STATUS),
                    conversationTime = getLongOrZero(ConversationTable.CONVERSATION_TIME),
                    unreadCount = getIntOrZero(ConversationTable.UNREAD_COUNT),
                    unreadMuteCount = getIntOrZero(ConversationTable.UNREAD_MUTE_COUNT),
                    content = getStringOrEmpty(ConversationTable.CONTENT),
                    msgType = getStringOrEmpty(ConversationTable.MSG_TYPE),
                    chatMode = getIntOrZero(ConversationTable.CHAT_MODE)
                )
            )
        }
    }

    private val storedFolderRowSelect = """
        SELECT ${ConversationTable.USERNAME}, ${ConversationTable.FLAG}, ${ConversationTable.DIGEST},
               ${ConversationTable.DIGEST_USER}, ${ConversationTable.IS_SEND}, ${ConversationTable.STATUS},
               ${ConversationTable.CONVERSATION_TIME}, ${ConversationTable.UNREAD_COUNT},
               ${ConversationTable.UNREAD_MUTE_COUNT}, ${ConversationTable.CONTENT},
               ${ConversationTable.MSG_TYPE}, ${ConversationTable.CHAT_MODE}, ${ConversationTable.ATTR_FLAG}
        FROM ${ConversationTable.NAME}
    """.trimIndent()

    fun readStoredFolderIds(): Set<String> {
        val result = linkedSetOf<String>()
        listOf(ConversationTable.NAME, ContactTable.NAME, "img_flag").forEach { table ->
            WeDatabaseApi.rawQuery(
                "SELECT username FROM $table WHERE username LIKE ?",
                arrayOf("$FOLDER_PREFIX%")
            ).use { cursor -> while (cursor.moveToNext()) result += cursor.getString(0) }
        }
        return result
    }

    fun readFolderContactNames(folderIds: Set<String>): Map<String, String> {
        if (folderIds.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        folderIds.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { ids ->
            WeDatabaseApi.rawQuery(
                "SELECT ${ContactTable.USERNAME}, ${ContactTable.NICKNAME} FROM ${ContactTable.NAME} " +
                        "WHERE ${ContactTable.USERNAME} IN (${placeholders(ids.size)})",
                ids.toTypedArray()
            ).use { cursor ->
                while (cursor.moveToNext()) result[cursor.getString(0)] = cursor.getString(1) ?: ""
            }
        }
        return result
    }

    fun readExistingAvatarRows(folderIds: Set<String>): Set<String> {
        if (folderIds.isEmpty()) return emptySet()
        val result = linkedSetOf<String>()
        folderIds.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { ids ->
            WeDatabaseApi.rawQuery(
                "SELECT username FROM img_flag WHERE username IN (${placeholders(ids.size)})",
                ids.toTypedArray()
            ).use { cursor -> while (cursor.moveToNext()) result += cursor.getString(0) }
        }
        return result
    }

    fun clearStaleFolderMappings() {
        listOf(FOLDER_PREFIX).forEach { prefix ->
            WeDatabaseApi.execStatement(
                """
                DELETE FROM ${ConversationTable.NAME}
                WHERE ${ConversationTable.PARENT_REF} LIKE ?
                  AND ${ConversationTable.DIGEST}=''
                  AND ${ConversationTable.CONTENT}=''
                  AND ${ConversationTable.UNREAD_COUNT}=0
                  AND ${ConversationTable.CONVERSATION_TIME}=0
                  AND ${ConversationTable.FLAG}=0
                  AND ${ConversationTable.MSG_TYPE}=''
                  AND ${ConversationTable.STATUS}=0
                  AND ${ConversationTable.IS_SEND}=0
                """.trimIndent(),
                arrayOf("$prefix%")
            )
            WeDatabaseApi.execStatement(
                "UPDATE ${ConversationTable.NAME} SET ${ConversationTable.PARENT_REF}='' WHERE ${ConversationTable.PARENT_REF} LIKE ?",
                arrayOf("$prefix%")
            )
            WeDatabaseApi.execStatement(
                "DELETE FROM ${ConversationTable.NAME} WHERE ${ConversationTable.USERNAME} LIKE ?",
                arrayOf("$prefix%")
            )
            WeDatabaseApi.execStatement(
                "DELETE FROM ${ContactTable.NAME} WHERE ${ContactTable.USERNAME} LIKE ?",
                arrayOf("$prefix%")
            )
            WeDatabaseApi.execStatement(
                "DELETE FROM img_flag WHERE username LIKE ?",
                arrayOf("$prefix%")
            )
        }
    }

    fun deleteEmptyPlaceholderRows(members: Collection<String>) {
        members.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
            WeDatabaseApi.execStatement(
                """
                DELETE FROM ${ConversationTable.NAME}
                WHERE ${ConversationTable.USERNAME} IN (${placeholders(chunk.size)})
                  AND ${ConversationTable.PARENT_REF} LIKE ?
                  AND ${ConversationTable.DIGEST}='' AND ${ConversationTable.CONTENT}=''
                  AND ${ConversationTable.UNREAD_COUNT}=0 AND ${ConversationTable.CONVERSATION_TIME}=0
                  AND ${ConversationTable.FLAG}=0 AND ${ConversationTable.MSG_TYPE}=''
                  AND ${ConversationTable.STATUS}=0 AND ${ConversationTable.IS_SEND}=0
                """.trimIndent(),
                arrayOf(*chunk.toTypedArray(), "$FOLDER_PREFIX%")
            )
        }
    }

    fun unbindMembers(members: Collection<String>) {
        members.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
            WeDatabaseApi.execStatement(
                "UPDATE ${ConversationTable.NAME} SET ${ConversationTable.PARENT_REF}='' " +
                        "WHERE ${ConversationTable.USERNAME} IN (${placeholders(chunk.size)}) " +
                        "AND ${ConversationTable.PARENT_REF} LIKE ?",
                arrayOf(*chunk.toTypedArray(), "$FOLDER_PREFIX%")
            )
        }
    }

    fun ensureManualMemberRows(folders: List<ChatFolder>, changedMembers: Collection<String>) {
        val changed = changedMembers.toHashSet()
        folders.filter { it.type == FolderType.MANUAL }.forEach { folder ->
            folder.members.asSequence()
                .filter { it in changed && !isFolderId(it) }
                .distinct()
                .chunked(SQLITE_BIND_CHUNK_SIZE / 2)
                .forEach { chunk ->
                    val values = chunk.joinToString(",") { "(?, ?, '', '', 0, 0, 0, 0, 0, 0, '', '', 0)" }
                    val args: Array<Any> = chunk.flatMap { listOf<Any>(it, folder.id) }.toTypedArray()
                    WeDatabaseApi.execStatement(
                        """
                        INSERT OR IGNORE INTO ${ConversationTable.NAME} (
                            ${ConversationTable.USERNAME}, ${ConversationTable.PARENT_REF}, ${ConversationTable.DIGEST},
                            ${ConversationTable.DIGEST_USER}, ${ConversationTable.IS_SEND}, ${ConversationTable.STATUS},
                            ${ConversationTable.CONVERSATION_TIME}, ${ConversationTable.FLAG}, ${ConversationTable.UNREAD_COUNT},
                            ${ConversationTable.UNREAD_MUTE_COUNT}, ${ConversationTable.CONTENT},
                            ${ConversationTable.MSG_TYPE}, ${ConversationTable.CHAT_MODE}
                        ) VALUES $values
                        """.trimIndent(),
                        args
                    )
                }
        }
    }

    fun bindMembers(bindings: Map<String, String>) {
        bindings.entries.groupBy({ it.value }, { it.key }).forEach { (folderId, members) ->
            members.chunked(SQLITE_BIND_CHUNK_SIZE - 1).forEach { chunk ->
                WeDatabaseApi.execStatement(
                    "UPDATE ${ConversationTable.NAME} SET ${ConversationTable.PARENT_REF}=? " +
                            "WHERE ${ConversationTable.USERNAME} IN (${placeholders(chunk.size)})",
                    arrayOf(folderId, *chunk.toTypedArray())
                )
            }
        }
    }

    fun deleteStoredFolders(folderIds: Set<String>) {
        folderIds.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
            val where = "username IN (${placeholders(chunk.size)})"
            listOf(ConversationTable.NAME, ContactTable.NAME, "img_flag").forEach { table ->
                WeDatabaseApi.execStatement("DELETE FROM $table WHERE $where", chunk.toTypedArray())
            }
        }
    }

    fun ensureFolderConversationRow(folder: ChatFolder) {
        WeDatabaseApi.execStatement(
            """
            INSERT OR IGNORE INTO ${ConversationTable.NAME} (
                ${ConversationTable.USERNAME}, ${ConversationTable.PARENT_REF}, ${ConversationTable.FLAG},
                ${ConversationTable.CONVERSATION_TIME}, ${ConversationTable.DIGEST}, ${ConversationTable.CONTENT}
            ) VALUES (?, '', ?, 0, '', '')
            """.trimIndent(),
            arrayOf(folder.id, folder.pinFlag and FLAG_HIGH_MASK)
        )
    }

    fun writeFolderContact(folder: ChatFolder) {
        WeDatabaseApi.execStatement(
            """
            REPLACE INTO ${ContactTable.NAME} (
                ${ContactTable.USERNAME}, ${ContactTable.NICKNAME}, ${ContactTable.TYPE}, ${ContactTable.VERIFY_FLAG}
            ) VALUES (?, ?, 3, 0)
            """.trimIndent(),
            arrayOf(folder.id, folder.name)
        )
    }

    fun writeFolderAvatar(folderId: String) {
        WeDatabaseApi.execStatement(
            """
            INSERT OR IGNORE INTO img_flag (username, imgflag, lastupdatetime, reserved1, reserved2)
            VALUES (?, 3, ?, 0, ?)
            """.trimIndent(),
            arrayOf(folderId, System.currentTimeMillis() / 1000, "http://xfeng.local/avatar/$folderId")
        )
    }

    /** Updates a materialized folder row while preserving WeChat's live pin bits. */
    fun writeFolderSummaryRow(folderId: String, summary: FolderSummary) {
        WeDatabaseApi.execStatement(
            """
            UPDATE ${ConversationTable.NAME} SET
                ${ConversationTable.DIGEST}=?, ${ConversationTable.DIGEST_USER}=?,
                ${ConversationTable.IS_SEND}=?, ${ConversationTable.STATUS}=?,
                ${ConversationTable.CONVERSATION_TIME}=?,
                ${ConversationTable.FLAG}=(${ConversationTable.FLAG} & ?) | ?,
                ${ConversationTable.UNREAD_COUNT}=?, ${ConversationTable.UNREAD_MUTE_COUNT}=?,
                ${ConversationTable.CONTENT}=?, ${ConversationTable.MSG_TYPE}=?,
                ${ConversationTable.CHAT_MODE}=?, ${ConversationTable.ATTR_FLAG}=?
            WHERE ${ConversationTable.USERNAME}=?
            """.trimIndent(),
            arrayOf(
                summary.digest,
                summary.digestUser,
                summary.isSend,
                summary.status,
                summary.conversationTime,
                FLAG_HIGH_MASK,
                summary.conversationTime and FLAG_TIME_MASK,
                summary.unreadCount,
                summary.unreadMuteCount,
                summary.content,
                summary.msgType,
                summary.chatMode,
                summary.attrFlag,
                folderId
            )
        )
    }

    fun tableColumns(table: String): Set<String> {
        val columns = linkedSetOf<String>()
        val cursor = WeDatabaseApi.rawQuery("PRAGMA table_info($table)")
        cursor.use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                columns += cursor.getString(nameIndex)
            }
        }
        return columns
    }

    fun queryAutoFolderMembers(folder: ChatFolder): List<String> {
        val sql = autoFolderMembersSql(folder.type, folder.selectFields, folder.whereClause)
            ?: return folder.members
        return queryUsernames(sql)
    }

    /** 只读一列用户名的查询: 避免为每一行构造 Map (自定义 SQL 可能命中上万行)。 */
    private fun queryUsernames(sql: String, vararg args: String): List<String> {
        val result = ArrayList<String>()
        val bindArgs: Array<Any>? = if (args.isEmpty()) null else Array(args.size) { args[it] }
        WeDatabaseApi.rawQuery(sql, bindArgs).use { cursor ->
            val named = cursor.getColumnIndex("username")
            val index = if (named >= 0) named else 0
            while (cursor.moveToNext()) {
                if (cursor.isNull(index)) continue
                result += cursor.getString(index)
            }
        }
        return result
    }
}

fun Cursor.getStringOrEmpty(column: String): String {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getString(index) ?: "" else ""
}

fun Cursor.getIntOrZero(column: String): Int {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getInt(index) else 0
}

fun Cursor.getLongOrZero(column: String): Long {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getLong(index) else 0L
}
