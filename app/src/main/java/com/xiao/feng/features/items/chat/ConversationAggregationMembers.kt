package com.xiao.feng.features.items.chat

import com.xiao.feng.data.structured.ConversationFolder as ChatFolder
import com.xiao.feng.data.structured.ConversationFolderType as FolderType
import com.xiao.feng.features.items.chat.ConversationAggregationIntent.isFolderId

/**
 * Pure folder membership graph and backup sanitization helpers for [ConversationAggregation].
 * All member resolution is delegated to [resolveMembers] so no feature caches are exposed here.
 */
object ConversationAggregationMembers {

    fun resolveOwnedMembers(
        folders: List<ChatFolder>,
        resolveMembers: (ChatFolder) -> List<String>,
        vanishedGroups: Set<String> = emptySet(),
    ): Map<String, List<String>> {
        // 归拢套归拢: 父归拢的成员列表里可以直接放子归拢的虚拟会话 id, 子归拢行随后会和普通
        // 成员一样绑定 parentRef, 于是父归拢的容器里就能看到并点进子归拢。
        val knownFolderIds = folders.mapTo(hashSetOf()) { it.id }
        val candidates = linkedMapOf<String, List<String>>()
        val ownerByMember = linkedMapOf<String, String>()
        folders.forEach { folder ->
            val resolved = resolveMembers(folder).filter { !isFolderId(it) || it in knownFolderIds }
            val members = if (folder.type == FolderType.MANUAL) {
                resolved.distinct().filterNot { it in vanishedGroups }
            } else {
                resolved.filterNot(::isFolderId)
            }
            candidates[folder.id] = members
            members.forEach { ownerByMember[it] = folder.id }
        }
        return candidates.mapValues { (folderId, members) ->
            members.filter { member ->
                ownerByMember[member] == folderId && !isFolderNestingCycle(member, folderId, ownerByMember)
            }
        }
    }

    /** [member](子归拢) 是 [folderId] 或它的祖先时, 挂进 [folderId] 会形成环。 */
    private fun isFolderNestingCycle(
        member: String,
        folderId: String,
        ownerByMember: Map<String, String>,
    ): Boolean {
        var cursor: String? = folderId
        val visited = linkedSetOf<String>()
        while (cursor != null && visited.add(cursor)) {
            if (cursor == member) return true
            cursor = ownerByMember[cursor]
        }
        return false
    }

    fun reverseMemberIndex(byFolder: Map<String, List<String>>): Map<String, String> =
        buildMap { byFolder.forEach { (folderId, members) -> members.forEach { put(it, folderId) } } }

    /** [folderId] 的祖先归拢 id: 沿着「谁把我放进成员列表」一路往上走。 */
    fun folderAncestors(folders: List<ChatFolder>, folderId: String): Set<String> {
        val result = linkedSetOf<String>()
        var cursor = folders.firstOrNull { folderId in it.members }?.id
        while (cursor != null && result.add(cursor)) {
            val parentId = cursor
            cursor = folders.firstOrNull { parentId in it.members }?.id
        }
        return result
    }

    /**
     * Filters invalid folders (wrong id prefix or blank name) and drops child-folder member
     * references that point to unknown folders or to the folder itself.
     */
    fun sanitizeRestoredFolders(folders: List<ChatFolder>): List<ChatFolder> {
        val valid = folders.filter { isFolderId(it.id) && it.name.isNotBlank() }
        // 备份里的子归拢引用可能指向不存在的归拢或自己, 直接丢掉, 剩下的嵌套关系保留。
        val knownIds = valid.mapTo(hashSetOf()) { it.id }
        return valid.map { folder ->
            folder.copy(
                members = folder.members.filter { !isFolderId(it) || (it != folder.id && it in knownIds) }
            )
        }
    }
}
