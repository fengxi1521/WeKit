package com.xiao.feng.features.items.chat

import com.xiao.feng.data.KvStore
import com.xiao.feng.features.api.core.WeContactLabelApi
import com.xiao.feng.utils.WeLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 归拢文件夹与微信联系人标签的自动同步。
 *
 * 每个归拢可以配置一个自定义标签: 文件夹成员自动获得该标签, 成员被移出时自动摘掉。
 * 标签配置和「上次同步快照」都放在 KvStore, 不占用 Room 表结构, 老数据无需迁移。
 */
object FolderLabelSync {
    private const val TAG = "FolderLabelSync"

    private const val LABEL_KEY_PREFIX = "folder_label_name_"
    private const val SYNCED_LABEL_KEY_PREFIX = "folder_label_synced_name_"
    private const val SYNCED_MEMBERS_KEY_PREFIX = "folder_label_synced_members_"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    /** 当前归拢配置的标签名; 空字符串表示不做标签同步。 */
    fun labelFor(folderId: String): String = KvStore.getStringOrDef(LABEL_KEY_PREFIX + folderId, "")

    /**
     * 只保存配置, 不立即同步。成员同步由随后的 [sync] 触发, 避免一次编辑产生两轮标签写请求。
     */
    fun setLabel(folderId: String, label: String) {
        val key = LABEL_KEY_PREFIX + folderId
        val trimmed = label.trim()
        if (trimmed.isEmpty()) KvStore.remove(key) else KvStore.putString(key, trimmed)
    }

    /** 归拢删除后调用: 清掉配置, 并把标签从上次同步过的成员身上摘掉。 */
    fun forget(folderId: String) {
        KvStore.remove(LABEL_KEY_PREFIX + folderId)
        enqueue { applySync(folderId, emptyList()) }
    }

    /** 把归拢当前成员同步到标签; 由 [ConversationAggregation] 的 reconcile 调用。 */
    fun sync(folderId: String, members: Collection<String>) {
        enqueue { applySync(folderId, members) }
    }

    private fun enqueue(block: suspend () -> Unit) {
        scope.launch {
            mutex.withLock {
                runCatching { block() }
                    .onFailure { WeLogger.e(TAG, "folder label sync failed", it) }
            }
        }
    }

    private suspend fun applySync(folderId: String, members: Collection<String>) {
        val targetLabel = labelFor(folderId)
        val syncedLabelKey = SYNCED_LABEL_KEY_PREFIX + folderId
        val syncedMembersKey = SYNCED_MEMBERS_KEY_PREFIX + folderId
        val lastLabel = KvStore.getStringOrDef(syncedLabelKey, "")
        val lastMembers = KvStore.getStringSetOrDef(syncedMembersKey, emptySet())
        val currentMembers = members.filter { it.canCarryLabel() }.toSet()

        if (targetLabel == lastLabel && currentMembers == lastMembers) return
        if (targetLabel.isBlank() && lastLabel.isBlank()) {
            // 从来没打过标签, 只需要清掉可能残留的快照。
            if (lastMembers.isNotEmpty()) KvStore.remove(syncedMembersKey)
            return
        }

        val labelsByName = WeContactLabelApi.getAllLabels().associate { it.labelName to it.labelId }
        val targetId = if (targetLabel.isBlank()) {
            null
        } else {
            labelsByName[targetLabel] ?: WeContactLabelApi.createLabel(targetLabel)
        }
        if (targetLabel.isNotBlank() && targetId == null) {
            WeLogger.w(TAG, "label '$targetLabel' unavailable, skip sync for $folderId")
            return
        }
        // 旧标签被微信删掉时拿不到 id, 此时无需再摘, 按「没打过」处理。
        val lastId = if (lastLabel.isBlank()) null else labelsByName[lastLabel]
        // 另一个归拢还在用同一个标签时, 不能把人身上的旧标签摘掉。
        val otherFoldersWithLastLabel by lazy {
            if (lastId == null) {
                emptyList()
            } else {
                ConversationAggregation.aggregationFolders().filter {
                    it.id != folderId && labelFor(it.id) == lastLabel
                }
            }
        }

        val removedMembers = lastMembers - currentMembers
        val unresolved = mutableSetOf<String>()
        val operations = mutableListOf<Pair<String, List<Int>>>()
        (currentMembers + removedMembers).forEach { wxId ->
            val current = WeContactLabelApi.getLabelIdsForContact(wxId)
            if (current == null) {
                // 读不到当前标签时不能乱写, 下次同步再补。
                unresolved += wxId
                return@forEach
            }
            val wasSynced = wxId in lastMembers
            val keepOldLabel = lastId != null && otherFoldersWithLastLabel.any {
                wxId in ConversationAggregation.folderMembers(it.id)
            }
            val desired = buildSet {
                addAll(current)
                if (lastId != null && wasSynced && lastId != targetId && !keepOldLabel) remove(lastId)
                if (targetId != null) add(targetId)
            }
            if (desired == current.toSet()) return@forEach
            operations += wxId to desired.toList()
        }

        if (operations.isNotEmpty()) {
            if (!WeContactLabelApi.modifyLabelIds(operations)) {
                WeLogger.w(TAG, "label netscene not dispatched, keep snapshot for $folderId")
                return
            }
            WeLogger.i(TAG, "folder $folderId label '$targetLabel': ${operations.size} contact(s) updated")
        }

        // 快照 = 已确认同步过的成员。读不到标签的人留在快照里, 下次 reconcile 会重试。
        val syncedMembers = (currentMembers - unresolved) + unresolved.filter { it in removedMembers }
        if (targetLabel.isBlank()) {
            KvStore.remove(syncedLabelKey)
        } else {
            KvStore.putString(syncedLabelKey, targetLabel)
        }
        if (syncedMembers.isEmpty()) {
            KvStore.remove(syncedMembersKey)
        } else {
            KvStore.putStringSet(syncedMembersKey, syncedMembers)
        }
    }

    /**
     * 微信标签只对好友有效: 群聊、公众号、企业微信和归拢自己生成的虚拟会话都跳过。
     */
    private fun String.canCarryLabel(): Boolean =
        isNotBlank() &&
            !startsWith(ConversationAggregation.FOLDER_PREFIX) &&
            !startsWith("gh_") &&
            !contains('@') &&
            !contains(':')
}
