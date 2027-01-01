package com.xiao.feng.features.items.chat

import com.xiao.feng.data.structured.ConversationFolder as ChatFolder
import com.xiao.feng.data.structured.ConversationFolderType as FolderType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ConversationAggregationMembersTest {

    private fun folder(
        id: String,
        members: List<String> = emptyList(),
        type: FolderType = FolderType.MANUAL,
        name: String = id,
    ) = ChatFolder(id = id, name = name, members = members, type = type)

    @Test
    fun `later folder wins shared member and vanished groups are removed`() {
        val f1 = folder("xfeng_folder_1", listOf("group_example_1", "group_example_2"))
        val f2 = folder("xfeng_folder_2", listOf("group_example_2", "group_example_3"))

        val result = ConversationAggregationMembers.resolveOwnedMembers(
            folders = listOf(f1, f2),
            resolveMembers = { it.members },
            vanishedGroups = setOf("group_example_1"),
        )

        // group_example_2 同时被 f1/f2 声明, 归属后出现的 f2; f1 剩下的 group_example_1 又因已解散被剔除。
        assertEquals(emptyList<String>(), result["xfeng_folder_1"])
        assertEquals(listOf("group_example_2", "group_example_3"), result["xfeng_folder_2"])
    }

    @Test
    fun `manual deduplicates and keeps known child folders while non manual drops child refs`() {
        val child = folder("xfeng_folder_child", listOf("member_example_inner"))
        val manual = folder(
            "xfeng_folder_manual",
            listOf("group_example", "group_example", "xfeng_folder_unknown", "xfeng_folder_child"),
        )
        val sql = folder(
            "xfeng_folder_sql",
            listOf("xfeng_folder_child", "group_example_2"),
            type = FolderType.SQL,
        )

        val result = ConversationAggregationMembers.resolveOwnedMembers(
            folders = listOf(child, manual, sql),
            resolveMembers = { it.members },
        )

        // 不存在的子归拢 id 被过滤, 重复的 group_example 去重保序, 已知子归拢 id 保留在手动归拢里。
        assertEquals(listOf("group_example", "xfeng_folder_child"), result["xfeng_folder_manual"])
        // 非手动归拢只收普通会话成员, 子归拢引用由父手动/显式关系处理。
        assertEquals(listOf("group_example_2"), result["xfeng_folder_sql"])
        assertEquals(listOf("member_example_inner"), result["xfeng_folder_child"])
    }

    @Test
    fun `mutual and three way nesting cycles terminate and drop cycle forming links`() {
        val a = folder("xfeng_folder_a", listOf("xfeng_folder_b"))
        val b = folder("xfeng_folder_b", listOf("xfeng_folder_c"))
        val c = folder("xfeng_folder_c", listOf("xfeng_folder_a"))

        val result = ConversationAggregationMembers.resolveOwnedMembers(
            folders = listOf(a, b, c),
            resolveMembers = { it.members },
        )

        assertEquals(emptyList<String>(), result["xfeng_folder_a"])
        assertEquals(emptyList<String>(), result["xfeng_folder_b"])
        assertEquals(emptyList<String>(), result["xfeng_folder_c"])
    }

    @Test
    fun `non cyclic parent keeps child folder entry and ancestors resolve direct parent`() {
        val parent = folder("xfeng_folder_parent", listOf("xfeng_folder_child", "member_example_top"))
        val child = folder("xfeng_folder_child", listOf("member_example_inner"))
        val folders = listOf(parent, child)

        val result = ConversationAggregationMembers.resolveOwnedMembers(
            folders = folders,
            resolveMembers = { it.members },
        )
        assertEquals(listOf("xfeng_folder_child", "member_example_top"), result["xfeng_folder_parent"])
        assertEquals(listOf("member_example_inner"), result["xfeng_folder_child"])

        assertEquals(setOf("xfeng_folder_parent"), ConversationAggregationMembers.folderAncestors(folders, "xfeng_folder_child"))
        assertEquals(emptySet<String>(), ConversationAggregationMembers.folderAncestors(folders, "xfeng_folder_parent"))
    }

    @Test
    fun `folderAncestors terminates on self referencing folder`() {
        val selfRef = folder("xfeng_folder_self", listOf("xfeng_folder_self"))
        assertEquals(
            setOf("xfeng_folder_self"),
            ConversationAggregationMembers.folderAncestors(listOf(selfRef), "xfeng_folder_self"),
        )
    }

    @Test
    fun `sanitizeRestoredFolders drops invalid folders and dangling child references`() {
        val child = folder("xfeng_folder_child", name = "子")
        val parent = folder(
            id = "xfeng_folder_parent",
            name = "父",
            members = listOf("xfeng_folder_parent", "xfeng_folder_missing", "xfeng_folder_child", "member_example_keep"),
        )
        val badPrefix = folder("plain_chatroom", name = "非法id")
        val blankName = folder("xfeng_folder_blank", name = "   ")

        val sanitized = ConversationAggregationMembers.sanitizeRestoredFolders(
            listOf(badPrefix, blankName, child, parent),
        )

        assertEquals(listOf("xfeng_folder_child", "xfeng_folder_parent"), sanitized.map { it.id })
        assertEquals(listOf("xfeng_folder_child", "member_example_keep"), sanitized[1].members)
    }
}
