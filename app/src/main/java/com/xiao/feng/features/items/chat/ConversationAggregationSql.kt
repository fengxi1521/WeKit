package com.xiao.feng.features.items.chat

import com.xiao.feng.data.structured.ConversationFolderType as FolderType

/**
 * Table/column constants, flag bit layouts and pure SQL text helpers for [ConversationAggregation].
 *
 * Everything here is a pure constant or string function with no database or instance state.
 */
object ConversationAggregationSql {

    // rconversation.flag packing (see WeChat xg3.b.c): high 8 bits = pin / move-up state
    // owned by WeChat (setPlacedTop / unSetPlacedTop), low 56 bits = conversationTime.
    const val FLAG_TIME_MASK = 0x00FFFFFFFFFFFFFFL
    const val FLAG_HIGH_MASK = FLAG_TIME_MASK.inv()

    const val SQLITE_BIND_CHUNK_SIZE = 900

    object ConversationTable {
        const val NAME = "rconversation"
        const val USERNAME = "username"
        const val PARENT_REF = "parentRef"
        const val DIGEST = "digest"
        const val DIGEST_USER = "digestUser"
        const val IS_SEND = "isSend"
        const val STATUS = "status"
        const val CONVERSATION_TIME = "conversationTime"
        const val FLAG = "flag"
        const val UNREAD_COUNT = "unReadCount"
        const val UNREAD_MUTE_COUNT = "unReadMuteCount"
        const val CONTENT = "content"
        const val MSG_TYPE = "msgType"
        const val CHAT_MODE = "chatmode"
        const val ATTR_FLAG = "attrflag"

        val REQUIRED_COLUMNS = setOf(
            USERNAME,
            PARENT_REF,
            DIGEST,
            DIGEST_USER,
            IS_SEND,
            STATUS,
            CONVERSATION_TIME,
            FLAG,
            UNREAD_COUNT,
            UNREAD_MUTE_COUNT,
            CONTENT,
            MSG_TYPE,
            CHAT_MODE,
            ATTR_FLAG
        )
    }

    object ContactTable {
        const val NAME = "rcontact"
        const val USERNAME = "username"
        const val NICKNAME = "nickname"
        const val CON_REMARK = "conRemark"
        const val LV_BUFF = "lvbuff"
        const val TYPE = "type"
        const val VERIFY_FLAG = "verifyFlag"

        val REQUIRED_COLUMNS = setOf(
            USERNAME,
            NICKNAME,
            TYPE,
            CON_REMARK,
            LV_BUFF,
            VERIFY_FLAG
        )
    }

    object WeChatFolderPlaceholder {
        const val CONVERSATION_BOX = "conversationboxservice"
        const val MESSAGE_FOLD = "message_fold"
    }

    fun placeholders(count: Int): String = List(count) { "?" }.joinToString(",")

    fun rewriteContainerSql(sql: String, folderId: String): String {
        if (!sql.contains(ConversationTable.NAME, ignoreCase = true) ||
            !sql.contains(ConversationTable.PARENT_REF, ignoreCase = true)
        ) {
            return sql
        }
        if (!sql.contains(WeChatFolderPlaceholder.CONVERSATION_BOX) && !sql.contains(WeChatFolderPlaceholder.MESSAGE_FOLD)) {
            return sql
        }
        return sql
            .replace(WeChatFolderPlaceholder.CONVERSATION_BOX, folderId)
            .replace(WeChatFolderPlaceholder.MESSAGE_FOLD, folderId)
    }

    /** SQL for non-manual member resolution, or null for [FolderType.MANUAL] which uses configured members. */
    fun autoFolderMembersSql(type: FolderType, selectFields: String, whereClause: String): String? = when (type) {
        FolderType.PRESET_GROUPS ->
            "SELECT r.username FROM rcontact r WHERE r.username LIKE '%@chatroom'"

        FolderType.PRESET_OFFICIALS ->
            "SELECT r.username FROM rcontact r WHERE r.username LIKE 'gh_%'"

        FolderType.SQL -> {
            val select = selectFields.ifBlank { "r.username" }
            val where = whereClause.ifBlank { "1=1" }
            "SELECT $select FROM rcontact r LEFT JOIN img_flag i ON r.username = i.username " +
                "LEFT JOIN rconversation c ON r.username = c.username WHERE $where"
        }

        FolderType.MANUAL -> null
    }
}
