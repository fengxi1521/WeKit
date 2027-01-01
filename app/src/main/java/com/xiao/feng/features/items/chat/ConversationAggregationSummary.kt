package com.xiao.feng.features.items.chat

import com.xiao.feng.features.api.core.WeConversationApi
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.items.chat.ConversationAggregationIntent.isFolderId
import com.xiao.feng.features.items.chat.ConversationAggregationMembers.reverseMemberIndex
import com.xiao.feng.features.items.chat.ConversationAggregationSql.ContactTable
import com.xiao.feng.features.items.chat.ConversationAggregationSql.ConversationTable
import com.xiao.feng.features.items.chat.ConversationAggregationSql.SQLITE_BIND_CHUNK_SIZE
import com.xiao.feng.features.items.chat.ConversationAggregationSql.placeholders

/** Folder summary models and aggregation/merging logic for [ConversationAggregation]. */
object ConversationAggregationSummary {

    // attrflag bit the conversation box uses to mark "has muted unread" so the homepage
    // badge renders a small dot instead of a number (WeChat w3.b / s2 require this bit set
    // alongside unReadMuteCount > 0 when unReadCount == 0).
    private const val ATTR_FLAG_MUTE_BIT = 2097152

    data class FolderSummary(
        val digest: String = "",
        val digestUser: String = "",
        val isSend: Int = 0,
        val status: Int = 0,
        val conversationTime: Long = System.currentTimeMillis(),
        val unreadCount: Int = 0,
        val unreadMuteCount: Int = 0,
        val content: String = "",
        val msgType: String = "",
        val chatMode: Int = 0
    ) {
        /**
         * The folder row needs a mute attrflag bit set for the homepage badge to render a
         * small dot (WeChat w3.b requires unReadCount==0 && unReadMuteCount>0 && attrflag has
         * a mute bit). We add the bit only when there's muted-but-no-normal unread, and clear
         * it otherwise so a stale dot never lingers.
         */
        val attrFlag: Int
            get() = if (unreadCount == 0 && unreadMuteCount > 0) ATTR_FLAG_MUTE_BIT else 0

        /** 除时间戳外是否有用户可见的变化; 时间戳只影响排序, 不值得重建整个会话列表。 */
        fun displayChangedFrom(other: FolderSummary): Boolean =
            digest != other.digest || digestUser != other.digestUser || isSend != other.isSend ||
                status != other.status || unreadCount != other.unreadCount ||
                unreadMuteCount != other.unreadMuteCount || content != other.content ||
                msgType != other.msgType || chatMode != other.chatMode
    }

    data class StoredFolderRow(
        val flag: Long,
        val attrFlag: Int,
        val summary: FolderSummary
    )

    private data class MemberSummaryRow(
        val digest: String,
        val digestUser: String,
        val isSend: Int,
        val status: Int,
        val conversationTime: Long,
        val content: String,
        val msgType: String,
        val chatMode: Int
    )

    private class SummaryAccumulator {
        var latest: MemberSummaryRow? = null
        var normalUnread: Int = 0
        var mutedUnread: Int = 0
    }

    fun readFolderSummaries(
        byFolder: Map<String, List<String>>,
        storedRows: Map<String, StoredFolderRow> = emptyMap()
    ): Map<String, FolderSummary> {
        // 子归拢的 id 也在成员列表里, 但它不是一个真实会话: 它的摘要由自己的成员汇总出来,
        // 这里只统计真实会话, 稍后再把子归拢摘要合并进父归拢, 否则会重复计数。
        val ownerByMember = reverseMemberIndex(byFolder.mapValues { (_, members) -> members.filterNot(::isFolderId) })
        val states = byFolder.mapValuesTo(linkedMapOf()) { SummaryAccumulator() }
        val members = ownerByMember.keys.toList()

        members.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
            WeDatabaseApi.rawQuery(
                """
                SELECT r.${ConversationTable.USERNAME}, r.${ConversationTable.DIGEST},
                       r.${ConversationTable.DIGEST_USER}, r.${ConversationTable.IS_SEND},
                       r.${ConversationTable.STATUS}, r.${ConversationTable.CONVERSATION_TIME},
                       r.${ConversationTable.UNREAD_COUNT}, r.${ConversationTable.CONTENT},
                       r.${ConversationTable.MSG_TYPE}, r.${ConversationTable.CHAT_MODE},
                       c.${ContactTable.TYPE}, c.${ContactTable.LV_BUFF},
                       c.${ContactTable.CON_REMARK}, c.${ContactTable.NICKNAME}
                FROM ${ConversationTable.NAME} r
                LEFT JOIN ${ContactTable.NAME} c
                  ON c.${ContactTable.USERNAME}=r.${ConversationTable.USERNAME}
                WHERE r.${ConversationTable.USERNAME} IN (${placeholders(chunk.size)})
                """.trimIndent(),
                chunk.toTypedArray()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val username = cursor.getStringOrEmpty(ConversationTable.USERNAME)
                    val folderId = ownerByMember[username] ?: continue
                    val state = states.getValue(folderId)
                    val unread = cursor.getIntOrZero(ConversationTable.UNREAD_COUNT).coerceAtLeast(0)
                    if (unread > 0) {
                        val muted = if (username.endsWith("@chatroom")) {
                            val index = cursor.getColumnIndex(ContactTable.LV_BUFF)
                            val lvBuff = if (index >= 0 && !cursor.isNull(index)) cursor.getBlob(index) else null
                            WeConversationApi.parseChatRoomNotify(lvBuff) == 0
                        } else {
                            cursor.getIntOrZero(ContactTable.TYPE) and 512 != 0
                        }
                        if (muted) state.mutedUnread += unread else state.normalUnread += unread
                    }

                    val time = cursor.getLongOrZero(ConversationTable.CONVERSATION_TIME)
                    if (state.latest == null || time > state.latest!!.conversationTime) {
                        val nickname = cursor.getStringOrEmpty(ContactTable.NICKNAME)
                        val remark = cursor.getStringOrEmpty(ContactTable.CON_REMARK)
                        val displayName = if (username.endsWith("@chatroom")) nickname else remark.ifBlank { nickname }
                        state.latest = MemberSummaryRow(
                            digest = prefixWithConversationName(
                                displayName.takeIf { it.isNotBlank() && it != username },
                                cursor.getStringOrEmpty(ConversationTable.DIGEST)
                            ),
                            digestUser = cursor.getStringOrEmpty(ConversationTable.DIGEST_USER),
                            isSend = cursor.getIntOrZero(ConversationTable.IS_SEND),
                            status = cursor.getIntOrZero(ConversationTable.STATUS),
                            conversationTime = time,
                            content = cursor.getStringOrEmpty(ConversationTable.CONTENT),
                            msgType = cursor.getStringOrEmpty(ConversationTable.MSG_TYPE),
                            chatMode = cursor.getIntOrZero(ConversationTable.CHAT_MODE)
                        )
                    }
                }
            }
        }

        val summaries: MutableMap<String, FolderSummary> = states.mapValuesTo(linkedMapOf()) { (folderId, state) ->
            val latest = state.latest
            if (latest == null) {
                FolderSummary(
                    conversationTime = storedRows[folderId]?.summary?.conversationTime
                        ?: System.currentTimeMillis()
                )
            } else {
                FolderSummary(
                    digest = latest.digest,
                    digestUser = latest.digestUser,
                    isSend = latest.isSend,
                    status = latest.status,
                    conversationTime = latest.conversationTime.takeIf { it > 0L }
                        ?: storedRows[folderId]?.summary?.conversationTime
                        ?: System.currentTimeMillis(),
                    unreadCount = state.normalUnread,
                    unreadMuteCount = state.mutedUnread,
                    content = latest.content,
                    msgType = latest.msgType,
                    chatMode = latest.chatMode
                )
            }
        }
        return mergeNestedFolderSummaries(byFolder, summaries, storedRows)
    }

    /**
     * 把子归拢的摘要合并进父归拢: 未读数相加, 摘要/时间取子归拢里最新的一条。
     * 按子归拢优先的顺序处理, 所以多层嵌套也能一次算到底。
     */
    private fun mergeNestedFolderSummaries(
        byFolder: Map<String, List<String>>,
        summaries: MutableMap<String, FolderSummary>,
        storedRows: Map<String, StoredFolderRow>,
    ): Map<String, FolderSummary> {
        val childIds = byFolder.values.flatten().filter(::isFolderId).toSet()
        if (childIds.isEmpty()) return summaries
        // 只刷新部分归拢时, 未参与本次计算的子归拢从自己的会话行里取上次的摘要。
        val missingChildIds = childIds.filter { it !in summaries && it !in storedRows }
        val fallbackChildRows = ConversationAggregationStore.readStoredFolderRows(missingChildIds)
        val pending = byFolder.keys.toMutableSet()
        while (pending.isNotEmpty()) {
            val ready = pending.filter { folderId -> byFolder[folderId].orEmpty().none { it in pending } }
            // 配置里存在环时永远等不到 ready, 按剩余顺序直接合并, 避免死循环。
            (ready.ifEmpty { pending.toList() }).forEach { folderId ->
                byFolder[folderId].orEmpty().filter(::isFolderId).forEach childLoop@{ childId ->
                    val child = summaries[childId]
                        ?: storedRows[childId]?.summary
                        ?: fallbackChildRows[childId]?.summary
                        ?: return@childLoop
                    summaries[folderId] = mergeFolderSummary(summaries.getValue(folderId), child)
                }
                pending.remove(folderId)
            }
        }
        return summaries
    }

    private fun mergeFolderSummary(parent: FolderSummary, child: FolderSummary): FolderSummary {
        val childIsLatest = child.digest.isNotBlank() &&
                (parent.digest.isBlank() || child.conversationTime > parent.conversationTime)
        return parent.copy(
            digest = if (childIsLatest) child.digest else parent.digest,
            digestUser = if (childIsLatest) child.digestUser else parent.digestUser,
            isSend = if (childIsLatest) child.isSend else parent.isSend,
            status = if (childIsLatest) child.status else parent.status,
            conversationTime = if (childIsLatest) child.conversationTime else parent.conversationTime,
            unreadCount = parent.unreadCount + child.unreadCount,
            unreadMuteCount = parent.unreadMuteCount + child.unreadMuteCount,
            content = if (childIsLatest) child.content else parent.content,
            msgType = if (childIsLatest) child.msgType else parent.msgType,
            chatMode = if (childIsLatest) child.chatMode else parent.chatMode,
        )
    }

    /**
     * Prefixes the folder digest with the originating conversation's display name, so the
     * homepage folder row reads like "群聊名: 最新一条消息" instead of a bare message whose
     * source is ambiguous once several chats are aggregated. Returns the digest untouched
     * when it is blank or the name can't be resolved, to avoid a dangling "name: " prefix.
     */
    private fun prefixWithConversationName(displayName: String?, digest: String): String {
        if (digest.isBlank() || displayName.isNullOrBlank()) return digest
        return "$displayName: $digest"
    }
}
