package com.xiao.feng.features.items.chat

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.MenuItem
import android.view.View
import android.widget.AdapterView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tencent.mm.ui.LauncherUI
import com.tencent.mm.ui.conversation.BaseConversationUI
import com.tencent.mm.ui.conversation.ConvBoxServiceConversationUI
import com.tencent.mm.ui.conversation.MainUI
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.Modifiers
import dev.ujhhgtg.reflekt.utils.fastJavaMethod
import dev.ujhhgtg.reflekt.utils.isSubclassOf
import com.xiao.feng.R
import com.xiao.feng.featurepoints.abc.IResolveDex
import com.xiao.feng.featurepoints.dsl.dexMethod
import com.xiao.feng.features.api.core.WeConversationApi
import com.xiao.feng.features.api.core.WeContactLabelApi
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.WeDatabaseListenerApi
import com.xiao.feng.features.api.ui.WeStartActivityApi
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.features.items.chat.ConversationAggregationIntent.applyFolderContainerIntent
import com.xiao.feng.features.items.chat.ConversationAggregationIntent.isFolderId
import com.xiao.feng.features.items.chat.ConversationAggregationIntent.newFolderId
import com.xiao.feng.features.items.chat.ConversationAggregationIntent.readFolderIdFromIntent
import com.xiao.feng.features.items.chat.ConversationAggregationMembers.folderAncestors
import com.xiao.feng.features.items.chat.ConversationAggregationMembers.reverseMemberIndex
import com.xiao.feng.features.items.chat.ConversationAggregationSql.ContactTable
import com.xiao.feng.features.items.chat.ConversationAggregationSql.ConversationTable
import com.xiao.feng.features.items.chat.ConversationAggregationSql.FLAG_HIGH_MASK
import com.xiao.feng.features.items.chat.ConversationAggregationSql.FLAG_TIME_MASK
import com.xiao.feng.features.items.chat.ConversationAggregationSql.WeChatFolderPlaceholder
import com.xiao.feng.features.items.chat.ConversationAggregationSql.rewriteContainerSql
import com.xiao.feng.features.items.chat.ConversationAggregationStore.bindMembers
import com.xiao.feng.features.items.chat.ConversationAggregationStore.clearStaleFolderMappings
import com.xiao.feng.features.items.chat.ConversationAggregationStore.deleteEmptyPlaceholderRows
import com.xiao.feng.features.items.chat.ConversationAggregationStore.deleteStoredFolders
import com.xiao.feng.features.items.chat.ConversationAggregationStore.ensureFolderConversationRow
import com.xiao.feng.features.items.chat.ConversationAggregationStore.ensureFolderMembersBound
import com.xiao.feng.features.items.chat.ConversationAggregationStore.ensureManualMemberRows
import com.xiao.feng.features.items.chat.ConversationAggregationStore.findVanishedGroups
import com.xiao.feng.features.items.chat.ConversationAggregationStore.hasBoundRows
import com.xiao.feng.features.items.chat.ConversationAggregationStore.queryAutoFolderMembers
import com.xiao.feng.features.items.chat.ConversationAggregationStore.readCurrentMemberOwners
import com.xiao.feng.features.items.chat.ConversationAggregationStore.readExistingAvatarRows
import com.xiao.feng.features.items.chat.ConversationAggregationStore.readFolderContactNames
import com.xiao.feng.features.items.chat.ConversationAggregationStore.readFolderRowPinHigh
import com.xiao.feng.features.items.chat.ConversationAggregationStore.readStoredFolderIds
import com.xiao.feng.features.items.chat.ConversationAggregationStore.readStoredFolderRows
import com.xiao.feng.features.items.chat.ConversationAggregationStore.reanchorFolderMembers
import com.xiao.feng.features.items.chat.ConversationAggregationStore.tableColumns
import com.xiao.feng.features.items.chat.ConversationAggregationStore.unbindMembers
import com.xiao.feng.features.items.chat.ConversationAggregationStore.writeFolderAvatar
import com.xiao.feng.features.items.chat.ConversationAggregationStore.writeFolderContact
import com.xiao.feng.features.items.chat.ConversationAggregationStore.writeFolderSummaryRow
import com.xiao.feng.features.items.chat.ConversationAggregationSummary.FolderSummary
import com.xiao.feng.features.items.chat.ConversationAggregationSummary.readFolderSummaries
import com.xiao.feng.features.items.contacts.CustomLocalFriendAvatars
import com.xiao.feng.i18n.LocalXiaoFengLocalizedContext
import com.xiao.feng.ui.content.AlertDialogContent
import com.xiao.feng.ui.content.Button
import com.xiao.feng.ui.content.ContactsSelector
import com.xiao.feng.ui.content.DefaultColumn
import com.xiao.feng.ui.content.TextButton
import com.xiao.feng.ui.utils.EditIcon
import com.xiao.feng.ui.utils.FolderAddIcon
import com.xiao.feng.ui.utils.showComposeDialog
import com.xiao.feng.utils.HookParam
import com.xiao.feng.utils.HostInfo
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.data.structured.ConversationFolder as ChatFolder
import com.xiao.feng.data.structured.ConversationFolderType as FolderType
import com.xiao.feng.data.JsonDataMigration
import com.xiao.feng.data.XiaoFengDatabase
import kotlinx.coroutines.runBlocking
import com.xiao.feng.utils.android.showToast
import com.xiao.feng.utils.captureOriginalMethod
import com.xiao.feng.utils.reflection.BString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import java.lang.reflect.Modifier as JavaModifier

object ConversationAggregation : ClickableFeature(),
    WeDatabaseListenerApi.IQueryListener,
    WeDatabaseListenerApi.IInsertListener,
    WeDatabaseListenerApi.IUpdateListener,
    WeDatabaseListenerApi.IDeleteListener,
    WeStartActivityApi.IStartActivityListener,
    IResolveDex {

    override val technicalId = "对话归拢"
    override val nameRes = R.string.feature_conversation_aggregation_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_conversation_aggregation_description

    private const val TAG = "AggregateChats"
    const val FOLDER_PREFIX = "xfeng_folder_"
    private const val FOLDER_CONFIG_MENU_ID = 0x0721C0DE
    private const val FOLDER_CREATE_MENU_ID = 0x0721C0DF
    private const val REMOVE_FROM_FOLDER_MENU_ID = 777020
    private const val PIN_CHILD_FOLDER_MENU_ID = 777021
    private const val MOVE_TO_FOLDER_MENU_ID = 777022
    private const val PIN_PRIORITY_MENU_ID = 777023

    // Order pushes our item to the end of the container's context menu (its own items use 0).
    private const val REMOVE_FROM_FOLDER_MENU_ORDER = 1000

    private val methodConversationStorageQueryByParent by dexMethod()

    // SelectConversationUI#doClickUser(username) — the single entry point for all conversation
    // taps in the "share to conversation" picker. WeChat only intercepts known virtual usernames
    // ("conversationboxservice", "opencustomerservicemsg") before forwarding to its share logic.
    // Our folder rows (xfeng_folder_XXX) pass those guards and reach the share machinery, which
    // tries to open a chat thread for a non-existent contact → crash.
    private val methodSelectConversationDoClickUser by dexMethod()

    // The MVVM "select contact" picker (com.tencent.mm.ui.mvvm.MvvmContactListUI) used for in-app
    // forwarding routes every row tap through its list item-click listener cj5.g2#g(View, item, int)
    // (interface in5.u). A tap on a normal conversation dispatches wi5.c0(listOf(username)) to the
    // state center, which sets the "Select_Conv_User" result extra and finishes. Our folder rows
    // (xfeng_folder_XXX) reach that same path with a non-existent username → crash downstream.
    // We match the two concrete listeners (main list + search results) by their unique log tags.
    private val methodMvvmMainListItemClick by dexMethod()
    private val methodMvvmSearchItemClick by dexMethod()

    // com.tencent.mm.storage.m4 (ConversationStorage)#b0(username) — "updateUnreadByTalker".
    // The folder container (ConvBoxServiceConversationUI) sets its superUsername to our folder id
    // (via the Contact_User extra we inject). WeChat's ConvBoxServiceConversationFmUI.onPause()
    // then calls b0(superUsername), which zeroes unReadCount / unReadMuteCount and clears the mute
    // attrflag bit on that exact row — wiping our folder's badge just for opening and leaving the
    // folder without touching any member. We no-op it for folder ids so the aggregate row keeps
    // reflecting its members' (still-unread) state.
    // com.tencent.mm.ui.widget.menu.MMPopupMenu#showMenu(view, pos, id, onCreateListener, selectCb, x, y)
    // The shared long-press popup used by both the homepage list and the folder container. We hook
    // it (gated on activeFolderId) to inject a "remove from folder" item only inside our folders.
    private val methodShowPopupMenu by dexMethod()

    @Volatile
    private var activeFolderId: String? = null

    @Volatile
    private var folderSchemaReady: Boolean? = null

    private val storageScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val folderMembersCache = ConcurrentHashMap<String, List<String>>()

    @Volatile
    private var membersByFolder: Map<String, List<String>> = emptyMap()

    @Volatile
    private var folderByMember: Map<String, String> = emptyMap()

    // 成员索引 (folderByMember) 是否已由一次完整收敛建立。首次收敛前所有会话都"不在归拢里",
    // 此时不能按成员归属丢弃刷新请求。
    @Volatile
    private var memberIndexReady = false

    private val suppressQueryRewrite = ThreadLocal.withInitial { false }

    // Reactive refresh: WeChat updates member conversation rows (new message / read state)
    // through the ContentValues insert/update path, but our materialized folder rows are
    // written via raw execSQL and never recomputed until MainUI.onResume. We listen for
    // member-row writes and debounce a lightweight summary recompute so the homepage folder
    // row tracks its members in real time.
    private const val REFRESH_DEBOUNCE_MS = 250L

    // 归拢行变化通知列表重建的最小间隔: 连发消息时把多次刷新合并成一次。
    private const val RELOAD_NOTIFY_INTERVAL_MS = 600L

    // Discovering new members of an auto/SQL folder requires a full reconcile (scans rcontact and
    // rconversation, rebuilds every folder summary). Conversation writes arrive continuously while
    // chatting, so cap how often a message-driven reconcile may run and keep updating the already
    // indexed folders cheaply in between.
    private const val REACTIVE_RECONCILE_INTERVAL_MS = 60_000L

    // PRESET_GROUPS 的 LIKE '%@chatroom' 和 SQL 归拢的三表 JOIN 都是全表扫描, 单次要几十到几百
    // 毫秒。成员列表在短时间内几乎不会变, 所以按归拢缓存解析结果, 避免每条消息都重扫。
    private const val AUTO_MEMBERS_CACHE_MS = 60_000L
    private val REFRESH_TASK_TOKEN = Any()
    private val RECONCILE_TASK_TOKEN = Any()
    private val RELOAD_TASK_TOKEN = Any()

    @Volatile
    private var lastReloadNotifiedAt = 0L
    private val pendingRefreshMembers = ConcurrentHashMap.newKeySet<String>()
    private val pendingRefreshLock = Any()
    private val refreshAllFolders = AtomicBoolean(false)

    private data class CachedMembers(val signature: String, val members: List<String>, val at: Long)

    private val autoMembersCache = ConcurrentHashMap<String, CachedMembers>()

    @Volatile
    private var lastReconcileAt = 0L

    // The folder row borrows the avatar of its most recently active member. Resolving that runs a
    // query on every avatar bind (a UI-thread hot path), so remember the answer until the folder
    // membership or the member summaries change.
    private val fallbackAvatarCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var refreshThread: HandlerThread? = null

    @Volatile
    private var refreshHandler: Handler? = null

    override fun onEnable() {
        autoMembersCache.clear()
        loadFolders()
        WeDatabaseListenerApi.addInsertListener(this, setOf(ConversationTable.NAME))
        WeDatabaseListenerApi.addUpdateListener(this, setOf(ConversationTable.NAME))
        WeDatabaseListenerApi.addDeleteListener(this, setOf(ContactTable.NAME, "chatroom"))
        WeDatabaseListenerApi.addQueryListener(this)
        WeStartActivityApi.addListener(this)

        startRefreshThread()

        hookMainUiRefresh()
        hookOpenFolder()
        hookConversationPages()
        hookFolderContextMenu()
        hookSelectConversationUi()
        hookMvvmContactListItemClick()
        hookSqliteWrapperQuery()
        hookConversationStorageParentQuery()
        hookConversationStorageUpdateUnread()

        CustomLocalFriendAvatars.fallbackUsernameProvider = { folderId ->
            if (isFolderId(folderId) && !CustomLocalFriendAvatars.hasCustomAvatar(folderId)) {
                getFallbackAvatarMember(folderId)
            } else {
                null
            }
        }

        // Restore the materialized folder rows when re-enabled at runtime (DB already up), since
        // onDisable released them. On cold startup the DB isn't ready yet and this is a no-op —
        // MainUI.onResume (hookMainUiRefresh) runs the first sync once WeChat is up.
        if (WeDatabaseApi.isReady) {
            syncFoldersToDatabase()
        }
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeInsertListener(this)
        WeDatabaseListenerApi.removeUpdateListener(this)
        WeDatabaseListenerApi.removeDeleteListener(this)
        WeDatabaseListenerApi.removeQueryListener(this)
        WeStartActivityApi.removeListener(this)
        CustomLocalFriendAvatars.fallbackUsernameProvider = null
        stopRefreshThread()

        // Release every folder back to the homepage — unmap members and delete all xfeng_folder_*
        // rows — so disabling doesn't leave ghost aggregate conversations behind, exactly as if the
        // user had deleted every folder. The saved config is left untouched so onEnable can restore.
        releaseAllFolders()
    }

    /**
     * Reverses [syncFoldersToDatabase]: returns every folder member to the root homepage list and
     * removes all folder rows (rconversation / rcontact / img_flag). Mirrors deleting every folder
     * by hand, but keeps the on-disk config so the folders come back on the next onEnable.
     */
    private fun releaseAllFolders() {
        if (!WeDatabaseApi.isReady) return
        runCatching {
            withQueryRewriteSuppressed {
                if (!isFolderSchemaReady()) return@withQueryRewriteSuppressed
                val folders = loadFolders()
                persistChangedPinFlags(folders, readStoredFolderRows().mapValues { it.value.flag })
                WeDatabaseApi.transaction { clearStaleFolderMappings() }
                membersByFolder = emptyMap()
                folderByMember = emptyMap()
                memberIndexReady = false
                folderMembersCache.clear()
                fallbackAvatarCache.clear()
            }
            WeConversationApi.reloadConversations()
            WeLogger.i(TAG, "released all folders on disable")
        }.onFailure {
            WeLogger.e(TAG, "failed to release folders on disable", it)
        }
    }

    override fun onClick(context: ComponentActivity) {
        if (!JsonDataMigration.isCompleted("chat", "folders")) {
            showToast(context, context.localizedChatString(R.string.structured_storage_unavailable))
            return
        }
        showManagerDialog(context)
    }

    /** Whether [username] is one of our materialized folder rows (vs. a real conversation). */
    fun isAggregationFolderId(username: String): Boolean = isFolderId(username)

    /** A folder choice exposed to other features (e.g. the "add to folder" conversation menu). */
    data class FolderChoice(val id: String, val name: String, val isAuto: Boolean)

    /** Public member snapshot used by contact pickers that need to filter by folder. */
    fun folderMembers(folderId: String): List<String> =
        folderById(folderId)?.let(::getFolderMembers).orEmpty()

    /** Public snapshot of the configured folders, for features that let the user pick one. */
    fun aggregationFolders(): List<FolderChoice> =
        loadFolders().map { FolderChoice(it.id, it.name, it.type != FolderType.MANUAL) }

    /**
     * Adds [talker] to the manual folder [folderId] and opens the existing edit dialog so the
     * user can review and save. Returns false without acting when the folder is missing or in an
     * auto mode (members are computed, not hand-picked); callers surface that to the user.
     */
    fun showAddToFolderDialog(context: Context, folderId: String, talker: String): Boolean {
        val folder = folderById(folderId) ?: return false
        if (folder.type != FolderType.MANUAL) return false
        val updated = folder.copy(members = (folder.members + talker).distinct().sorted())
        showEditFolderDialog(
            context = context,
            folder = updated,
            onFolderUpdated = {
                syncFoldersToDatabase()
            },
            onFolderDeleted = {
                syncFoldersToDatabase()
            }
        )
        return true
    }

    /**
     * Adds [talker] to the manual folder [folderId] and persists immediately (no dialog),
     * rebuilding the index so the row appears in the folder. Returns false without acting when the
     * folder is missing or in an auto mode (members are computed, not hand-picked).
     */
    suspend fun addToFolder(folderId: String, talker: String): Boolean {
        val folder = folderById(folderId) ?: return false
        if (folder.type != FolderType.MANUAL) return false
        if (talker !in folder.members) {
            try {
                XiaoFengDatabase.instance.conversationCollectionDao().appendFolderMember(folderId, talker)
            } finally {
                invalidateFolders()
            }
            syncFoldersToDatabase()
        }
        return true
    }

    /**
     * Full folder snapshot for the standalone 归拢 import/export backup.
     */
    fun folderBackup(): List<ChatFolder> = loadFolders()

    /**
     * Restores folders decoded from a 归拢 backup, upserting by id and rebuilding the index.
     * Invalid entries (wrong id prefix or blank name) are skipped. Returns applied/skipped counts.
     */
    suspend fun restoreFolderBackup(folders: List<ChatFolder>): Pair<Int, Int> {
        val sanitized = ConversationAggregationMembers.sanitizeRestoredFolders(folders)
        if (sanitized.isNotEmpty()) {
            try {
                XiaoFengDatabase.instance.conversationCollectionDao().importFolders(sanitized)
            } finally {
                invalidateFolders()
            }
            syncFoldersToDatabase()
        }
        return sanitized.size to (folders.size - sanitized.size)
    }

    /**
     * Drops [talker] from every manual folder silently (no toast) and rebuilds the index. Used when
     * a group membership ends and its folder row would otherwise become stale. Returns the number
     * of folders that actually contained it.
     */
    suspend fun removeFromAllManualFolders(talker: String): Int {
        val affected = loadFolders().filter { it.type == FolderType.MANUAL && talker in it.members }
        if (affected.isEmpty()) return 0
        try {
            affected.forEach { folder ->
                XiaoFengDatabase.instance.conversationCollectionDao().removeFolderMember(folder.id, talker)
            }
        } finally {
            invalidateFolders()
        }
        syncFoldersToDatabase()
        return affected.size
    }

    /**
     * 进入归拢容器前摘掉已经退出/解散的群。宿主的删除路径不一定走 [onDelete] 监听 (有些写法用
     * execSQL), 光靠收敛兜底要等到回首页, 这期间归拢里会一直留着一行打不开、也删不掉的空会话。
     */
    private fun pruneVanishedGroups(folderId: String) {
        val folder = folderById(folderId) ?: return
        if (folder.type != FolderType.MANUAL) return
        val vanished = findVanishedGroups(listOf(folder))
        if (vanished.isEmpty()) return
        WeLogger.i(TAG, "pruning vanished groups from folder ${folder.id}: $vanished")
        runCatching {
            runBlocking(Dispatchers.IO) {
                vanished.forEach {
                    XiaoFengDatabase.instance.conversationCollectionDao().removeFolderMember(folder.id, it)
                }
            }
            // 容器紧接着就会查会话列表, 所以这里必须同步把这些成员的行摘干净,
            // 交给下面的异步收敛就太晚了 —— 这次进入归拢仍然会看到那一行空会话。
            if (isFolderSchemaReady()) {
                withQueryRewriteSuppressed {
                    WeDatabaseApi.transaction {
                        deleteEmptyPlaceholderRows(vanished)
                        unbindMembers(vanished)
                    }
                }
            }
        }.onFailure { WeLogger.w(TAG, "failed to prune vanished folder members", it) }
        invalidateFolders()
        // 不能在这里做全表重建 (reloadConversations): 归拢容器刚恢复就被重建, 很容易直接
        // finish 掉退到首页。只通知父归拢这一行, 容器下次进入时成员自然已经少了。
        WeConversationApi.refreshConversation(folder.id)
    }

    /**
     * Removes [talker] from the manual folder [folderId], persists, and rebuilds the index so the
     * row disappears from the folder immediately. No-op for missing / auto folders, or when the
     * talker isn't actually a member.
     */
    private fun removeMemberFromFolder(folderId: String, talker: String) {
        val folder = folderById(folderId) ?: return
        if (folder.type != FolderType.MANUAL || talker !in folder.members) {
            showToast(localizedChatString(R.string.chat_aggregation_not_in_manual_folder))
            return
        }
        storageScope.launch {
            try {
                try {
                    XiaoFengDatabase.instance.conversationCollectionDao().removeFolderMember(folderId, talker)
                } finally {
                    invalidateFolders()
                }
                syncFoldersToDatabase()
                showToast(localizedChatString(R.string.chat_aggregation_removed_from_folder, folder.name))
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                WeLogger.e(TAG, "Failed to remove folder member", error)
                showToast(localizedChatString(R.string.logs_save_failed))
            }
        }
    }

    private fun isFolderRowPinned(folderId: String): Boolean = readFolderRowPinHigh(folderId) != 0L

    /**
     * 在父归拢里置顶/取消置顶子归拢。复用微信自己的 setPlacedTop: 它只改 rconversation.flag
     * 的高位, 而会话列表(包括归拢容器)就是按 flag 倒序排的, 所以置顶行会排到最上面。
     */
    private fun toggleChildFolderPin(folderId: String) {
        val pinned = isFolderRowPinned(folderId)
        storageScope.launch {
            try {
                WeConversationApi.setPinned(folderId, !pinned)
                val high = readFolderRowPinHigh(folderId)
                try {
                    XiaoFengDatabase.instance.conversationCollectionDao().putFolderPinFlag(folderId, high)
                } finally {
                    invalidateFolders()
                }
                WeConversationApi.reloadConversations()
                showToast(
                    localizedChatString(
                        if (pinned) R.string.chat_aggregation_child_folder_unpinned
                        else R.string.chat_aggregation_child_folder_pinned
                    )
                )
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                WeLogger.e(TAG, "Failed to toggle child folder pin", error)
                showToast(localizedChatString(R.string.logs_save_failed))
            }
        }
    }

    // Called by WeDatabaseListenerApi when WeChat inserts a conversation row
    override fun onInsert(table: String, values: ContentValues) {
        if (table != ConversationTable.NAME) return
        val username = values.getAsString(ConversationTable.USERNAME) ?: return
        if (isFolderId(username)) return  // skip our own folder row writes
        scheduleRefresh(username)
    }

    // Called by WeDatabaseListenerApi when WeChat updates conversation rows
    override fun onUpdate(
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
        conflictAlgorithm: Int
    ) {
        if (table != ConversationTable.NAME) return
        // Skip updates that target only folder rows
        val targetUsername = values.getAsString(ConversationTable.USERNAME)
            ?: whereArgs?.singleOrNull()?.takeIf {
                whereClause?.contains(ConversationTable.USERNAME, ignoreCase = true) == true
            }
        if (targetUsername != null && isFolderId(targetUsername)) return
        scheduleRefresh(targetUsername)
    }

    /**
     * 自己退出群聊 (或被踢、群解散) 时微信会删掉 rcontact / chatroom 里的群记录, 但手动归拢的成员
     * 列表还留着这个群: 收敛会按成员列表给它补一条空会话行, 于是群里已经没有这个人, 归拢里却残留
     * 一行打不开、删不掉的空会话。这里在群记录被删的那一刻就把该群从所有归拢里摘掉。
     */
    override fun onDelete(table: String, whereClause: String?, whereArgs: Array<String>?) {
        if (table != ContactTable.NAME && table != "chatroom") return
        val goneRooms = whereArgs.orEmpty().filter { it.endsWith("@chatroom") }
        if (goneRooms.isEmpty()) return
        // 只有归拢里确实有这个群才需要收敛, 否则每次联系人删除都会触发一次全表重建。
        val tracked = goneRooms.filter { room -> membersByFolder.values.any { room in it } }
        if (tracked.isEmpty()) return
        WeLogger.i(TAG, "groups gone from host, removing from folders: $tracked")
        storageScope.launch {
            tracked.forEach { removeFromAllManualFolders(it) }
        }
    }

    /**
     * 归拢行的未读/摘要在连发消息时会短时间内连续变化, 合并成一次会话列表重建,
     * 避免每条消息都让微信重建整个列表。
     */
    private fun notifyFolderRowsChanged() {
        val handler = refreshHandler ?: return
        val now = SystemClock.uptimeMillis()
        val wait = lastReloadNotifiedAt + RELOAD_NOTIFY_INTERVAL_MS - now
        handler.removeCallbacksAndMessages(RELOAD_TASK_TOKEN)
        if (wait <= 0L) {
            lastReloadNotifiedAt = now
            WeConversationApi.reloadConversations()
            return
        }
        handler.postAtTime({
            lastReloadNotifiedAt = SystemClock.uptimeMillis()
            WeConversationApi.reloadConversations()
        }, RELOAD_TASK_TOKEN, now + wait)
    }

    private fun scheduleRefresh(username: String?) {
        val handler = refreshHandler ?: return
        // Never block WeChat's database thread on our Room-backed folder config. An unloaded cache
        // means the first reconcile hasn't run yet; there is nothing to refresh in that state.
        val folders = foldersCache ?: return
        if (folders.isEmpty()) return
        // 不属于任何归拢的会话写入改不了归拢摘要: 免费聊天时每条消息/已读状态都会走到这里, 直接丢弃。
        // 自动/SQL 归拢随时可能新增成员, 它们仍需要按成员变化触发定期收敛, 所以只在这种归拢为空时短路。
        if (memberIndexReady && username != null && username !in folderByMember &&
            folders.none { it.type != FolderType.MANUAL }
        ) {
            return
        }
        if (username == null) {
            refreshAllFolders.set(true)
        } else {
            synchronized(pendingRefreshLock) { pendingRefreshMembers += username }
        }
        handler.removeCallbacksAndMessages(REFRESH_TASK_TOKEN)
        handler.postAtTime(
            ::doRefreshFolderSummaries,
            REFRESH_TASK_TOKEN,
            SystemClock.uptimeMillis() + REFRESH_DEBOUNCE_MS
        )
    }

    private fun doRefreshFolderSummaries() {
        if (!WeDatabaseApi.isReady) return
        val folders = loadFolders()
        if (folders.isEmpty()) return
        val changedMembers = synchronized(pendingRefreshLock) {
            pendingRefreshMembers.toSet().also { pendingRefreshMembers.clear() }
        }
        val refreshAll = refreshAllFolders.getAndSet(false)

        // A custom SQL rule may depend on any rconversation column, and an auto folder may have
        // gained a member. Both need a full reconcile, which is expensive; rate-limit it and fall
        // back to the cheap summary refresh for members that are already indexed meanwhile.
        val hasAutoFolder = folders.any { it.type != FolderType.MANUAL }
        val needsReconcile = hasAutoFolder && (
                folders.any { it.type == FolderType.SQL } ||
                        changedMembers.any { it !in folderByMember }
                )
        if (needsReconcile && shouldReconcileNow()) {
            reconcileFolders(folders)
            return
        }

        val affectedFolderIds = if (refreshAll) {
            membersByFolder.keys
        } else {
            changedMembers.mapNotNullTo(linkedSetOf()) { folderByMember[it] }
        }
        if (affectedFolderIds.isEmpty()) return
        // 子归拢里的消息变化也要往上传, 否则父归拢的摘要和无角标会一直停在旧值。
        val affectedWithAncestors = affectedFolderIds.flatMapTo(linkedSetOf()) { folderId ->
            listOf(folderId) + ancestorFolderIds(folderId)
        }

        runCatching {
            val startedAt = SystemClock.elapsedRealtime()
            var changed = false
            var displayChanged = false
            val timeOnlyFolders = linkedSetOf<String>()
            withQueryRewriteSuppressed {
                if (!isFolderSchemaReady()) return@withQueryRewriteSuppressed
                val affectedMembers = membersByFolder.filterKeys { it in affectedWithAncestors }
                WeDatabaseApi.transaction {
                    affectedMembers.forEach { (folderId, members) ->
                        // Only a row WeChat itself rewrote can have lost its parentRef.
                        val touched = if (refreshAll) members else members.filter { it in changedMembers }
                        reanchorFolderMembers(folderId, touched)
                    }
                    val storedRows = readStoredFolderRows(affectedWithAncestors)
                    val summaries = readFolderSummaries(affectedMembers, storedRows)
                    affectedWithAncestors.forEach { folderId ->
                        val summary = summaries[folderId] ?: return@forEach
                        val stored = storedRows[folderId]
                        if (stored == null ||
                            stored.summary != summary ||
                            stored.attrFlag != summary.attrFlag ||
                            stored.flag and FLAG_TIME_MASK != summary.conversationTime and FLAG_TIME_MASK
                        ) {
                            writeFolderSummaryRow(folderId, summary)
                            changed = true
                            // 只有排序时间变了不需要重建列表; 未读/摘要变化才通知。
                            if (stored == null || stored.attrFlag != summary.attrFlag ||
                                summary.displayChangedFrom(stored.summary)
                            ) {
                                displayChanged = true
                            } else {
                                timeOnlyFolders += folderId
                            }
                        }
                    }
                }
            }
            // Reloading the conversation list rebinds every visible row; skip it when the folder
            // rows did not actually change (the common case for an active member's own messages).
            if (changed) {
                affectedWithAncestors.forEach { fallbackAvatarCache.remove(it) }
            }
            // 时间戳变化只影响排序, 逐行通知就够; 未读/摘要变化才需要（合并后）重建列表。
            timeOnlyFolders.forEach(WeConversationApi::refreshConversation)
            if (displayChanged) notifyFolderRowsChanged()
            // 没有实际变化时不写日志: 这条路径每个消息批次都会跑, 高频日志本身也是开销。
            if (changed) {
                WeLogger.d(
                    TAG,
                    "refreshed ${affectedWithAncestors.size} folders for ${changedMembers.size} members in " +
                            "${SystemClock.elapsedRealtime() - startedAt}ms"
                )
            }
        }.onFailure {
            WeLogger.e(TAG, "failed to refresh folder summaries", it)
        }
    }

    /**
     * Re-binds a folder's members right before its container opens.
     *
     * WeChat rewrites conversation rows on incoming messages — while the app is in the background
     * that happens in the `:push` process, where this feature is not loaded, so the rows come back
     * with `parentRef` reset to '' and the folder loses its members. The homepage reconcile repairs
     * this asynchronously on resume, but a user who opens the folder before that reconcile finishes
     * queries zero rows and sees a blank "暂无聊天" screen. Binding here, before the container reads
     * its list, closes that race.
     *
     * The common case (rows still bound) costs a single indexed `LIMIT 1` probe; the full repair
     * only runs when the folder actually came up empty.
     */
    private fun ensureFolderRowsBound(folderId: String) {
        if (!WeDatabaseApi.isReady) return
        val folder = folderById(folderId) ?: return
        runCatching {
            withQueryRewriteSuppressed {
                if (hasBoundRows(folderId)) return@withQueryRewriteSuppressed
                // 子归拢行同样靠 parentRef 挂进父归拢, 所以这里不把归拢 id 过滤掉;
                // 还不存在的归拢行会被 UPDATE 自然跳过。
                val members = getFolderMembers(folder).distinct()
                if (members.isEmpty()) return@withQueryRewriteSuppressed
                ensureFolderMembersBound(folder, members)
                WeLogger.i(TAG, "re-bound ${members.size} rows of folder $folderId before opening it")
            }
        }.onFailure {
            WeLogger.w(TAG, "failed to re-bind folder $folderId before opening", it)
        }
    }

    private fun startRefreshThread() {
        // 重复进入时先结束旧线程, 避免异常重入后遗留后台线程持续跑查询。
        stopRefreshThread()
        val thread = HandlerThread("xfeng-folder-refresh").also {
            it.start()
            refreshThread = it
        }
        refreshHandler = Handler(thread.looper)
    }

    private fun stopRefreshThread() {
        refreshHandler?.removeCallbacksAndMessages(null)
        refreshHandler = null
        refreshThread?.quitSafely()
        refreshThread = null
        synchronized(pendingRefreshLock) { pendingRefreshMembers.clear() }
        refreshAllFolders.set(false)
    }

    override fun onQuery(sql: String): String? {
        if (suppressQueryRewrite.get()!!) return null

        val folderId = activeFolderId ?: return null
        return rewriteContainerSql(sql, folderId).takeIf { it != sql }
    }

    override fun onStartActivity(param: HookParam, intent: Intent) {
        val folderId = readFolderIdFromIntent(intent) ?: return
        if (!ConversationAggregationIntent.isContainerIntent(intent)) {
            activeFolderId = folderId
            intent.setClassName(
                param.thisObject as Context,
                ConversationAggregationIntent.CONTAINER_UI_NAME,
            )
        }
        ensureFolderRowsBound(folderId)
        applyFolderContainerIntent(intent, folderId)
    }

    private fun hookMainUiRefresh() {
        MainUI::onResume.fastJavaMethod!!.hookAfter {
            // Nothing to reconcile when no folder exists. Explicit create/delete paths invalidate
            // the cache first, so they still reconcile normally.
            if (foldersCache?.isEmpty() == true) return@hookAfter
            // 每次从聊天返回首页都全量对齐一次代价很高(群多时是整表扫描), 按与响应式更新相同的
            // 间隔节流; 首次进入 lastReconcileAt 为 0, 仍会正常执行。
            if (!shouldReconcileNow()) return@hookAfter
            syncFoldersToDatabase()
        }
    }

    private fun hookOpenFolder() {
        LauncherUI::startChatting.fastJavaMethod!!.hookBefore {
            interceptFolderChatOpen(args.firstOrNull() as? String, thisObject) {
                result = null
            }
        }

        BaseConversationUI::startChatting.fastJavaMethod!!.hookBefore {
            interceptFolderChatOpen(args.firstOrNull() as? String, thisObject) {
                result = null
            }
        }
    }

    private inline fun interceptFolderChatOpen(
        username: String?,
        source: Any?,
        cancelOriginal: () -> Unit
    ) {
        if (username == null || !isFolderId(username)) return
        activeFolderId = username
        ensureFolderRowsBound(username)
        launchFolderContainer(source, username)
        cancelOriginal()
    }

    private fun hookConversationPages() {
        ConvBoxServiceConversationUI::class.hookBeforeOnCreate {
            val activity = thisObject as? Activity ?: return@hookBeforeOnCreate
            val fromIntent = readFolderIdFromIntent(activity.intent)
            activeFolderId = fromIntent ?: activeFolderId
            // Last chance before the container reads its list: WeChat may have reset the members'
            // parentRef (the :push process rewrites conversation rows for background messages and
            // drops our folder id), which would make the folder open completely blank.
            fromIntent?.let { ensureFolderRowsBound(it) }
        }

        BaseConversationUI::class.reflekt().apply {
            // 归拢套归拢: 从子归拢返回父归拢时, 列表查询发生在 super.onResume() 里面, hookAfter
            // 已经太晚 —— 那时 activeFolderId 还是子归拢或被清空, 父归拢会按微信自己的会话盒子
            // 占位符去查, 结果是「暂无聊天」。所以必须在 onResume 之前就切回当前 Activity 的归拢。
            firstMethod("onResume").hookBefore {
                val activity = thisObject as? BaseConversationUI ?: return@hookBefore
                val folderId = readFolderIdFromIntent(activity.intent) ?: return@hookBefore
                activeFolderId = folderId
                // 后台消息可能把成员的 parentRef 冲掉, 在列表查询前再兜一次底。
                ensureFolderRowsBound(folderId)
            }
            // 退群清理必须放在容器自己加载完列表之后: 放在 onResume 之前会让它查到空列表,
            // 于是直接 finish 掉归拢、退回首页。
            firstMethod("onResume").hookAfter {
                val activity = thisObject as? BaseConversationUI ?: return@hookAfter
                val folderId = readFolderIdFromIntent(activity.intent) ?: return@hookAfter
                pruneVanishedGroups(folderId)
            }

            firstMethod("onResume").hookAfter {
                val activity = thisObject as? BaseConversationUI ?: return@hookAfter
                configureFolderActivity(activity)
            }

            firstMethod("onPause").hookAfter {
                val activity = thisObject as BaseConversationUI
                // Android resumes the homepage before destroying the finishing folder activity.
                // Stop rewriting homepage queries before that first resume, but keep the folder
                // active when onPause is only caused by opening one of its chats.
                val folderId = readFolderIdFromIntent(activity.intent)
                if (activity.isFinishing && folderId != null && folderId == activeFolderId) {
                    // 子归拢收起后要把父归拢重新设为当前归拢, 否则父归拢恢复时列表是空的。
                    activeFolderId = parentFolderId(folderId)
                }
            }

            firstMethod("onDestroy").hookAfter {
                val activity = thisObject as BaseConversationUI
                // 只在销毁的正是当前归拢时回退, 否则父归拢恢复后会被误清空(子归拢的
                // onDestroy 发生在父归拢 onResume 之后)。
                val folderId = readFolderIdFromIntent(activity.intent) ?: return@hookAfter
                if (folderId == activeFolderId) {
                    activeFolderId = parentFolderId(folderId)
                }
            }
        }
    }

    /** 归拢直接挂在哪个父归拢里, 没有则返回 null。 */
    private fun parentFolderId(folderId: String): String? =
        loadFolders().firstOrNull { folderId in it.members }?.id

    // The folder container (ConvBoxServiceConversationUI) does NOT use the homepage's
    // ConversationLongClickListener that WeConversationContextMenuApi hooks; it builds its long-press
    // menu through the shared MMPopupMenu.showMenu(...). We hook that chokepoint, gated on
    // activeFolderId (null on the homepage, so that path is untouched), and inject a "remove from
    // folder" item by wrapping the menu-create listener and the (obfuscated) select callback.
    private fun hookFolderContextMenu() {
        if (methodShowPopupMenu.isPlaceholder) return

        // The 5th parameter's declared type is the obfuscated select-callback interface (db5.t4,
        // with the single method onMMMenuItemSelected). We proxy it to intercept our own item.
        val selectCallbackInterface = methodShowPopupMenu.method.parameterTypes[4]

        methodShowPopupMenu.hookBefore {
            val folderId = activeFolderId ?: return@hookBefore
            val folder = folderById(folderId) ?: return@hookBefore
            if (folder.type != FolderType.MANUAL) return@hookBefore

            val createListener = args[3] as? View.OnCreateContextMenuListener ?: return@hookBefore
            val originalSelect = args[4] ?: return@hookBefore
            val position = args[1] as? Int ?: return@hookBefore
            val anchor = args[0] as? View ?: return@hookBefore

            val talker = runCatching { extractFolderTalker(createListener, position) }
                .onFailure { WeLogger.w(TAG, "failed to resolve long-pressed conversation", it) }
                .getOrNull() ?: return@hookBefore

            // Only offer our items on a row that is actually a member of this manual folder.
            if (talker !in folder.members) return@hookBefore

            // 归拢套归拢: 子归拢在父归拢里就是一行普通会话, 额外给它一个置顶开关。
            val childFolder = isFolderId(talker)
            val childPinned = childFolder && isFolderRowPinned(talker)

            args[3] = View.OnCreateContextMenuListener { menu, view, menuInfo ->
                createListener.onCreateContextMenu(menu, view, menuInfo)
                runCatching {
                    if (childFolder) {
                        menu.add(
                            0,
                            PIN_CHILD_FOLDER_MENU_ID,
                            REMOVE_FROM_FOLDER_MENU_ORDER,
                            localizedChatString(
                                if (childPinned) R.string.chat_aggregation_unpin_child_folder
                                else R.string.chat_aggregation_pin_child_folder
                            ),
                        )
                    }
                    // 归拢内的普通对话直接置顶 (走宿主自己的 rconversation flag): 优先级排序只在
                    // 首页 MVVM 列表生效, 归拢容器按 flag 排, 靠优先级会被新消息顶下去。
                    if (!childFolder) {
                        menu.add(
                            0,
                            PIN_PRIORITY_MENU_ID,
                            REMOVE_FROM_FOLDER_MENU_ORDER,
                            localizedChatString(
                                if (WeConversationApi.isPinned(talker)) R.string.chat_conversation_unpin
                                else R.string.chat_conversation_pin
                            ),
                        )
                    }
                    menu.add(
                        0,
                        MOVE_TO_FOLDER_MENU_ID,
                        REMOVE_FROM_FOLDER_MENU_ORDER,
                        localizedChatString(R.string.chat_aggregation_move_to_folder),
                    )
                    menu.add(
                        0,
                        REMOVE_FROM_FOLDER_MENU_ID,
                        REMOVE_FROM_FOLDER_MENU_ORDER,
                        localizedChatString(R.string.chat_aggregation_remove_from_folder),
                    )
                }.onFailure { WeLogger.e(TAG, "failed to add folder menu item", it) }
            }

            args[4] = Proxy.newProxyInstance(
                selectCallbackInterface.classLoader,
                arrayOf(selectCallbackInterface)
            ) { _, method, methodArgs ->
                val params = methodArgs ?: emptyArray()
                if (method.name == "onMMMenuItemSelected") {
                    val menuItem = params.getOrNull(0) as? MenuItem
                    if (menuItem?.itemId == PIN_CHILD_FOLDER_MENU_ID) {
                        runCatching { toggleChildFolderPin(talker) }
                            .onFailure { WeLogger.e(TAG, "failed to pin child folder", it) }
                        return@newProxyInstance null
                    }
                    if (menuItem?.itemId == PIN_PRIORITY_MENU_ID) {
                        runCatching {
                            val pinned = WeConversationApi.isPinned(talker)
                            WeConversationApi.setPinned(talker, !pinned)
                            WeConversationApi.reloadConversations()
                            WeLogger.i(TAG, "folder conversation ${if (pinned) "unpinned" else "pinned"}: $talker")
                        }.onFailure { WeLogger.e(TAG, "failed to toggle pin in folder", it) }
                        return@newProxyInstance null
                    }
                    if (menuItem?.itemId == MOVE_TO_FOLDER_MENU_ID) {
                        runCatching { showMoveMemberToFolder(anchor.context, folderId, talker) }
                            .onFailure { WeLogger.e(TAG, "failed to move member to another folder", it) }
                        return@newProxyInstance null
                    }
                    if (menuItem?.itemId == REMOVE_FROM_FOLDER_MENU_ID) {
                        runCatching { removeMemberFromFolder(folderId, talker) }
                            .onFailure { WeLogger.e(TAG, "failed to remove from folder", it) }
                        return@newProxyInstance null
                    }
                }
                method.invoke(originalSelect, *params)
            }
        }
    }

    // Intercepts the "share to conversation" picker (SelectConversationUI) before WeChat's share
    // machinery runs. Our folder rows appear in that list because their parentRef is '' (root-level),
    // but they have no real chat thread — forwarding to one crashes. We cancel the call, show a
    // multi-select picker scoped to that folder's members, then re-invoke doClickUser for every
    // chosen member so WeChat's native picker checks them all and the user sends natively.
    private fun hookSelectConversationUi() {
        if (methodSelectConversationDoClickUser.isPlaceholder) return
        methodSelectConversationDoClickUser.hookBefore {
            val username = args.firstOrNull() as? String ?: return@hookBefore
            if (!isFolderId(username)) return@hookBefore

            val folder = folderById(username) ?: return@hookBefore
            val context = thisObject as? Context ?: return@hookBefore
            val originalMethod = captureOriginalMethod()

            // Cancel forwarding to the folder row itself — it has no real chat thread.
            result = null

            showFolderMemberPicker(context, folder) { selectedWxIds ->
                runCatching {
                    selectedWxIds.forEach { selectedWxId -> originalMethod(arrayOf(selectedWxId)) }
                }.onFailure {
                    WeLogger.e(TAG, "failed to forward share to members $selectedWxIds", it)
                }
            }
        }
    }

    // Same folder-row problem as SelectConversationUI, but for the MVVM contact picker
    // (com.tencent.mm.ui.mvvm.MvvmContactListUI) used by in-app forwarding. Every row tap goes
    // through a list item-click listener (cj5.g2#g for the main list, cj5.e4#g for search) whose
    // 2nd arg is the tapped item model (ri5.j). A normal conversation is forwarded by dispatching
    // wi5.c0(listOf(username)); our folder rows reach that path with a non-existent username →
    // crash. We cancel the tap and re-run the ORIGINAL listener with the model's username rewritten
    // to the chosen member so WeChat's own forward flow proceeds.
    private fun hookMvvmContactListItemClick() {
        listOf(
            methodMvvmMainListItemClick,
            methodMvvmSearchItemClick
        ).forEach { method ->
            if (method.isPlaceholder) return@forEach
            method.hookBefore { handleMvvmFolderTap(this) }
        }
    }

    private fun handleMvvmFolderTap(param: HookParam) {
        val itemView = param.args[0] as View
        val data = param.args[1]!!

        val folderField = data.reflekt().fields {
            type = BString
            modifiers(Modifiers.FINAL)
        }[1]
        val folderId = folderField.get()!! as String

        val folder = folderById(folderId) ?: return
        val originalMethod = param.captureOriginalMethod()

        // Cancel the tap on the folder row itself — it has no real chat thread.
        param.result = null

        showFolderMemberPicker(itemView.context, folder) { selectedWxIds ->
            runCatching {
                try {
                    // 依次把每个成员写进模型并重放原生点击, 让微信自己把它们都加入转发列表。
                    selectedWxIds.forEach { selectedWxId ->
                        folderField.set(selectedWxId)
                        originalMethod()
                    }
                } finally {
                    folderField.set(folderId)
                }
            }.onFailure {
                WeLogger.e(TAG, "failed to forward folder tap to members $selectedWxIds", it)
            }
        }
    }

    // 展示归拢文件夹内的成员多选列表, 确认后回传全部选中的成员 wxid。
    // SelectConversationUI 与 MvvmContactListUI 两处拦截共用。
    private fun showFolderMemberPicker(
        context: Context,
        folder: ChatFolder,
        onMembersSelected: (List<String>) -> Unit
    ) {
        val members = getFolderMembers(folder).filterNot(::isFolderId).distinct()
        if (members.isEmpty()) {
            showToast(localizedChatString(R.string.chat_aggregation_folder_empty))
            return
        }

        val membersSet = members.toHashSet()
        val contacts = runCatching {
            withQueryRewriteSuppressed {
                WeDatabaseApi.getContacts().filter { it.wxId in membersSet }
            }
        }.getOrDefault(emptyList())
        if (contacts.isEmpty()) {
            showToast(localizedChatString(R.string.chat_aggregation_folder_empty))
            return
        }

        showComposeDialog(context) {
            ContactsSelector(
                title = stringResource(R.string.chat_aggregation_select_forward_target),
                contacts = contacts,
                initialSelectedWxIds = emptySet(),
                onDismiss = onDismiss,
                onConfirm = { selected ->
                    if (selected.isNotEmpty()) {
                        onDismiss()
                        onMembersSelected(selected.toList())
                    }
                }
            )
        }
    }

    /**
     * 归拢里的长按快捷操作: 把这个成员(会话或子归拢)直接移动到另一个手动归拢,
     * 一步完成「加入目标归拢 + 从当前归拢移出」。
     */
    private fun showMoveMemberToFolder(context: Context, fromFolderId: String, talker: String) {
        val targets = aggregationFolders().filter { it.id != fromFolderId && !it.isAuto }
        if (targets.isEmpty()) {
            showToast(localizedChatString(R.string.chat_aggregation_move_no_target))
            return
        }
        showComposeDialog(context) {
            var saving by remember { mutableStateOf(false) }
            var failed by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            androidx.compose.runtime.SideEffect { dialog.setCancelable(!saving) }
            AlertDialogContent(
                modifier = Modifier.fillMaxWidth(),
                title = { Text(stringResource(R.string.chat_aggregation_move_to_folder)) },
                text = {
                    Column {
                        if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (failed) {
                            Text(
                                stringResource(R.string.logs_save_failed),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        LazyColumn(
                            modifier = Modifier.heightIn(max = 420.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(targets, key = { it.id }) { target ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !saving) {
                                            saving = true
                                            failed = false
                                            scope.launch {
                                                try {
                                                    if (!moveMember(fromFolderId, target.id, talker)) {
                                                        failed = true
                                                    } else {
                                                        showToast(
                                                            localizedChatString(
                                                                R.string.chat_aggregation_moved_to_folder,
                                                                target.name,
                                                            )
                                                        )
                                                        onDismiss()
                                                    }
                                                } catch (error: Exception) {
                                                    if (error is kotlinx.coroutines.CancellationException) throw error
                                                    WeLogger.e(TAG, "Failed to move member to folder", error)
                                                    failed = true
                                                } finally {
                                                    saving = false
                                                }
                                            }
                                        }
                                        .padding(vertical = 8.dp)
                                ) {
                                    Text(target.name)
                                }
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onDismiss, enabled = !saving) { Text(stringResource(R.string.dialog_cancel)) }
                }
            )
        }
    }

    private suspend fun moveMember(fromFolderId: String, toFolderId: String, talker: String): Boolean {
        val from = folderById(fromFolderId) ?: return false
        val to = folderById(toFolderId) ?: return false
        if (from.type != FolderType.MANUAL || to.type != FolderType.MANUAL) return false
        if (from.id == to.id) return false
        try {
            val dao = XiaoFengDatabase.instance.conversationCollectionDao()
            dao.appendFolderMember(toFolderId, talker)
            dao.removeFolderMember(fromFolderId, talker)
        } finally {
            invalidateFolders()
        }
        syncFoldersToDatabase()
        return true
    }

    // Resolves the long-pressed conversation's username from the menu-create listener WeChat passes
    // into MMPopupMenu.showMenu. Chain: createListener -> its OnItemLongClickListener -> the
    // container fragment -> its list adapter -> adapter.getItem(position) (an rconversation row) ->
    // its field_username (kept unobfuscated by WeChat's auto-DB ORM).
    private fun extractFolderTalker(createListener: Any, position: Int): String? {
        val longClickListener = createListener.reflekt()
            .firstFieldOrNull { type { it isSubclassOf AdapterView.OnItemLongClickListener::class } }
            ?.get() ?: return null

        val fragment = longClickListener.reflekt()
            .firstFieldOrNull { type { it.name.endsWith("ConvBoxServiceConversationFmUI") } }
            ?.get() ?: return null

        val adapter = fragment.reflekt()
            .firstFieldOrNull { type { it isSubclassOf android.widget.Adapter::class } }
            ?.get() as? android.widget.Adapter ?: return null

        if (position < 0 || position >= adapter.count) return null
        val conversation = adapter.getItem(position) ?: return null

        return conversation.reflekt()
            .firstFieldOrNull { name = "field_username"; superclass() }
            ?.get() as? String
    }

    private fun hookSqliteWrapperQuery() {
        if (WeDatabaseApi.methodSqliteWrapperRawQuery.isPlaceholder) return
        WeDatabaseApi.methodSqliteWrapperRawQuery.hookBefore {
            if (suppressQueryRewrite.get()!!) return@hookBefore
            val sql = args.firstOrNull() as? String ?: return@hookBefore
            onQuery(sql)?.let { args[0] = it }
        }
    }

    private fun hookConversationStorageParentQuery() {
        if (methodConversationStorageQueryByParent.isPlaceholder) return
        methodConversationStorageQueryByParent.hookBefore {
            val folderId = activeFolderId ?: return@hookBefore
            val parentRef = args.getOrNull(2) as? String ?: return@hookBefore
            if (parentRef == WeChatFolderPlaceholder.CONVERSATION_BOX ||
                parentRef == WeChatFolderPlaceholder.MESSAGE_FOLD
            ) {
                args[2] = folderId
            }
        }
    }

    // See methodConversationStorageUpdateUnreadByTalker: cancel the "mark box read on leave" that
    // WeChat's folder container fires against our folder id, so exiting a folder without opening any
    // member never clears the aggregate row's unread badge.
    private fun hookConversationStorageUpdateUnread() {
        WeConversationApi.methodUpdateUnreadByTalker.hookBefore {
            val username = args.firstOrNull() as? String ?: return@hookBefore
            if (isFolderId(username)) result = true
        }
    }

    private fun launchFolderContainer(source: Any?, folderId: String) {
        val context = source as? Context ?: return
        context.startActivity(ConversationAggregationIntent.createContainerIntent(context, folderId))
    }

    private fun configureFolderActivity(activity: BaseConversationUI) {
        val folder = folderById(activeFolderId ?: return) ?: return
        activity.setTitle(folder.name)

        val fragment = activity.conversationFm

        // onResume may fire repeatedly; drop any previous entry before re-adding
        fragment.removeOptionMenu(FOLDER_CONFIG_MENU_ID)

        val listener = MenuItem.OnMenuItemClickListener {
            showEditFolderDialog(
                context = activity,
                folder = folder,
                onFolderUpdated = {
                    syncFoldersToDatabase()
                    configureFolderActivity(activity)
                },
                onFolderDeleted = {
                    syncFoldersToDatabase()
                    activity.finish()
                }
            )
            true
        }

        fragment.addIconOptionMenu(
            FOLDER_CONFIG_MENU_ID,
            localizedChatString(R.string.chat_aggregation_configure),
            EditIcon,
            listener,
        )

        // 归拢里的右上角加号: 直接新建一个归拢, 手动归拢时顺手把它挂到当前归拢里面。
        fragment.removeOptionMenu(FOLDER_CREATE_MENU_ID)
        val createFolderListener = MenuItem.OnMenuItemClickListener {
            showCreateFolderDialog(
                context = activity,
                parentFolderId = folder.id,
                onFolderCreated = {
                    syncFoldersToDatabase()
                    configureFolderActivity(activity)
                }
            )
            true
        }
        fragment.addIconOptionMenu(
            FOLDER_CREATE_MENU_ID,
            localizedChatString(R.string.chat_aggregation_create),
            FolderAddIcon,
            createFolderListener,
        )
    }

    private fun syncFoldersToDatabase() {
        val handler = refreshHandler ?: return
        handler.removeCallbacksAndMessages(RECONCILE_TASK_TOKEN)
        handler.postAtTime(
            ::reconcileFromCache,
            RECONCILE_TASK_TOKEN,
            SystemClock.uptimeMillis()
        )
    }

    private fun reconcileFromCache() {
        val folders = runCatching { loadFolders() }
            .onFailure { WeLogger.w(TAG, "skip folder reconcile: folder config unavailable", it) }
            .getOrNull() ?: return
        reconcileFolders(folders)
    }

    private fun shouldReconcileNow(): Boolean =
        SystemClock.uptimeMillis() - lastReconcileAt >= REACTIVE_RECONCILE_INTERVAL_MS

    private fun reconcileFolders(folders: List<ChatFolder>) {
        if (!WeDatabaseApi.isReady) return
        lastReconcileAt = SystemClock.uptimeMillis()
        val startedAt = SystemClock.elapsedRealtime()
        var listStructureChanged = false
        var changedSummaryIds = emptySet<String>()
        var changedRowIds = emptySet<String>()
        runCatching {
            withQueryRewriteSuppressed {
                if (!isFolderSchemaReady()) return@withQueryRewriteSuppressed
                // 已经退出/解散的群在 rcontact 里已经没有记录, 手动归拢的成员列表却还留着它
                // (删除监听可能被宿主的其它写法绕过), 这里再兜一层, 避免归拢里留下打不开的空会话。
                val vanishedGroups = findVanishedGroups(folders)
                val desiredMembers = ConversationAggregationMembers.resolveOwnedMembers(
                    folders,
                    ::resolveFolderMembers,
                    vanishedGroups,
                )
                val resolvedAt = SystemClock.elapsedRealtime()
                val desiredOwners = reverseMemberIndex(desiredMembers)
                val currentOwners = readCurrentMemberOwners()
                val storedRows = readStoredFolderRows()
                val liveFlags = storedRows.mapValues { it.value.flag }
                persistChangedPinFlags(folders, liveFlags)

                val desiredFolderIds = folders.mapTo(linkedSetOf()) { it.id }
                val storedFolderIds = readStoredFolderIds()
                val removedFolderIds = storedFolderIds - desiredFolderIds
                val changedOwnerMembers = currentOwners.filter { (member, owner) ->
                    desiredOwners[member] != owner
                }.keys
                val removedMembers = changedOwnerMembers.filterTo(linkedSetOf()) { it !in desiredOwners }
                val changedBindings = desiredOwners.filter { (member, owner) ->
                    currentOwners[member] != owner
                }
                val existingContacts = readFolderContactNames(desiredFolderIds)
                val existingAvatarRows = readExistingAvatarRows(desiredFolderIds)
                val summaries = readFolderSummaries(desiredMembers, storedRows)
                val readAt = SystemClock.elapsedRealtime()
                val changedSummaries = folders.mapNotNull { folder ->
                    val summary = summaries[folder.id] ?: FolderSummary()
                    val stored = storedRows[folder.id]
                    if (stored == null ||
                        stored.summary != summary ||
                        stored.attrFlag != summary.attrFlag ||
                        stored.flag and FLAG_TIME_MASK != summary.conversationTime and FLAG_TIME_MASK
                    ) {
                        folder.id to summary
                    } else {
                        null
                    }
                }
                changedSummaryIds = changedSummaries.mapTo(linkedSetOf()) { it.first }
                // WeChat periodically drops img_flag avatar rows and rewrites rcontact nicknames even
                // for untouched folders. Repairing those only affects that single row, so it must not
                // escalate into a full-list reload: reloadConversations() clears and rebuilds every
                // row, which is what produced the intermittent white flash on every homepage resume
                // (every chat exit / return from background runs MainUI.onResume -> this reconcile).
                val repairedRowIds = folders.mapNotNull { folder ->
                    if (folder.id in storedRows &&
                        (existingContacts[folder.id] != folder.name || folder.id !in existingAvatarRows)
                    ) {
                        folder.id
                    } else {
                        null
                    }
                }.toSet()
                // Only genuine membership / row-set changes need the whole list rebuilt.
                listStructureChanged = changedBindings.isNotEmpty() ||
                        removedMembers.isNotEmpty() || removedFolderIds.isNotEmpty() ||
                        folders.any { it.id !in storedRows }
                changedRowIds = changedSummaryIds + repairedRowIds
                val databaseChanged = listStructureChanged || changedRowIds.isNotEmpty()

                if (databaseChanged) {
                    WeDatabaseApi.transaction {
                        deleteEmptyPlaceholderRows(removedMembers.filterNot(::isFolderId))
                        unbindMembers(removedMembers)
                        ensureManualMemberRows(folders, changedBindings.keys)

                        // 归拢行要先落库, 子归拢才能在下一步被绑到父归拢的 parentRef 上;
                        // 顺序反过来时新插入的子归拢行会以根会话身份留在首页。
                        folders.forEach { folder ->
                            if (folder.id !in storedRows) {
                                ensureFolderConversationRow(folder)
                            }
                            if (existingContacts[folder.id] != folder.name) {
                                writeFolderContact(folder)
                            }
                            if (folder.id !in existingAvatarRows) {
                                writeFolderAvatar(folder.id)
                            }
                        }

                        bindMembers(changedBindings)
                        deleteStoredFolders(removedFolderIds)

                        changedSummaries.forEach { (folderId, summary) ->
                            writeFolderSummaryRow(folderId, summary)
                        }
                    }
                }

                membersByFolder = desiredMembers
                folderByMember = desiredOwners
                memberIndexReady = true
                fallbackAvatarCache.clear()
                desiredMembers.forEach { (folderId, members) ->
                    folderMembersCache[folderId] = members
                    // 成员变化后同步微信标签: 新增成员打标签, 移出的成员摘标签。
                    FolderLabelSync.sync(folderId, members)
                }

                WeLogger.i(
                    TAG,
                    "reconciled ${folders.size} folders: bindings=${changedBindings.size}, " +
                    "unbound=${removedMembers.size}, removed=${removedFolderIds.size}, " +
                            "resolve=${resolvedAt - startedAt}ms, read=${readAt - resolvedAt}ms, " +
                            "total=${SystemClock.elapsedRealtime() - startedAt}ms"
                )
            }
            if (listStructureChanged) {
                WeConversationApi.reloadConversations()
            } else {
                changedRowIds.forEach(WeConversationApi::refreshConversation)
            }
        }.onFailure {
            WeLogger.e(TAG, "failed to sync folders", it)
        }
    }

    /** [folderId] 的所有祖先归拢 id, 用于把成员变化一路向上传播。 */
    private fun ancestorFolderIds(folderId: String): Set<String> {
        val result = linkedSetOf<String>()
        var cursor = folderByMember[folderId]
        while (cursor != null && result.add(cursor)) cursor = folderByMember[cursor]
        return result
    }

    private fun persistChangedPinFlags(folders: List<ChatFolder>, liveFlags: Map<String, Long>) {
        val changed = folders.mapNotNull { folder ->
            val liveHigh = liveFlags[folder.id]?.and(FLAG_HIGH_MASK)
            if (liveHigh == null || liveHigh == folder.pinFlag) null else folder.id to liveHigh
        }.toMap()
        if (changed.isEmpty()) return
        storageScope.launch {
            try {
                try {
                    XiaoFengDatabase.instance.conversationCollectionDao().putFolderPinFlags(changed)
                } finally {
                    invalidateFolders()
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                WeLogger.e(TAG, "Failed to persist folder pin flags", error)
                showToast(localizedChatString(R.string.logs_save_failed))
            }
        }
    }

    private fun isFolderSchemaReady(): Boolean {
        folderSchemaReady?.let { return it }
        val result = runCatching {
            val conversationColumns = tableColumns(ConversationTable.NAME)
            val contactColumns = tableColumns(ContactTable.NAME)
            val missingConversationColumns = ConversationTable.REQUIRED_COLUMNS - conversationColumns
            val missingContactColumns = ContactTable.REQUIRED_COLUMNS - contactColumns
            if (missingConversationColumns.isNotEmpty() || missingContactColumns.isNotEmpty()) {
                WeLogger.w(
                    TAG,
                    "skip folders sync, schema mismatch: " +
                            "rconversation missing=${missingConversationColumns.joinToString()}, " +
                            "rcontact missing=${missingContactColumns.joinToString()}"
                )
                false
            } else {
                true
            }
        }.onFailure {
            WeLogger.w(TAG, "skip folders sync, failed to inspect WeChat database schema", it)
        }.getOrNull()
        // Only latch the outcome when the check actually completed. A transient failure (the
        // database being briefly locked or closing right after WeDatabaseApi.isReady flips)
        // must not permanently disable folder sync for the rest of the process — leave the
        // cached value unset so the next call retries.
        if (result != null) {
            folderSchemaReady = result
        }
        return result == true
    }

    private inline fun <T> withQueryRewriteSuppressed(action: () -> T): T {
        val oldValue = suppressQueryRewrite.get()
        suppressQueryRewrite.set(true)
        return try {
            action()
        } finally {
            suppressQueryRewrite.set(oldValue)
        }
    }

    private fun showManagerDialog(context: Context) {
        showComposeDialog(context) {
            val localizedContext = LocalXiaoFengLocalizedContext.current
            var folders by remember { mutableStateOf(loadFolders()) }

            AlertDialogContent(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(),
                title = { Text(stringResource(R.string.chat_aggregation_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = {
                                onDismiss()
                                AggregationFolderTransfer.exportBackup(context, localizedContext)
                            }) { Text(stringResource(R.string.chat_aggregation_transfer_export)) }
                            TextButton(onClick = {
                                onDismiss()
                                AggregationFolderTransfer.importBackup(context, localizedContext)
                            }) { Text(stringResource(R.string.chat_aggregation_transfer_import)) }
                        }
                        LazyColumn(
                            modifier = Modifier.heightIn(max = 420.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (folders.isEmpty()) {
                                item {
                                    Text(stringResource(R.string.chat_aggregation_no_folders))
                                }
                            }
                            items(folders, key = { it.id }) { folder ->
                                FolderRow(folder) {
                                    showEditFolderDialog(
                                        context = context,
                                        folder = folder,
                                        onFolderUpdated = { folders = loadFolders() },
                                        onFolderDeleted = { folders = loadFolders() }
                                    )
                                }
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        syncFoldersToDatabase()
                        showToast(localizedChatString(R.string.chat_aggregation_index_rebuilt))
                    }) { Text(stringResource(R.string.chat_aggregation_reload)) }
                    TextButton(onClick = {
                        showCreateFolderDialog(context) {
                            folders = loadFolders()
                        }
                    }) { Text(stringResource(R.string.chat_aggregation_create)) }
                },
                confirmButton = {
                    Button(onClick = {
                        onDismiss()
                    }) { Text(stringResource(R.string.dialog_close)) }
                }
            )
        }
    }

    private fun showCreateFolderDialog(
        context: Context,
        parentFolderId: String? = null,
        onFolderCreated: () -> Unit
    ) {
        showComposeDialog(context) {
            FolderEditorDialog(
                title = stringResource(R.string.chat_aggregation_create_folder),
                folder = null,
                onDismiss = onDismiss,
                onSavingChanged = { dialog.setCancelable(!it) },
                onSave = { folder, label ->
                    FolderLabelSync.setLabel(folder.id, label)
                    upsertFolder(folder)
                    parentFolderId?.let { attachChildFolder(it, folder.id) }
                    onFolderCreated()
                    onDismiss()
                }
            )
        }
    }

    /** 在归拢里新建归拢时, 把它挂到当前归拢(手动模式)的成员列表里。 */
    private suspend fun attachChildFolder(parentFolderId: String, childFolderId: String) {
        val parent = folderById(parentFolderId) ?: return
        if (parent.type != FolderType.MANUAL || childFolderId in parent.members) return
        upsertFolder(parent.copy(members = (parent.members + childFolderId).distinct().sorted()))
    }

    private fun showEditFolderDialog(
        context: Context,
        folder: ChatFolder,
        onFolderUpdated: () -> Unit,
        onFolderDeleted: () -> Unit
    ) {
        showComposeDialog(context) {
            FolderEditorDialog(
                title = stringResource(R.string.chat_aggregation_edit_folder),
                folder = folder,
                onDismiss = onDismiss,
                onDelete = {
                    deleteFolder(folder.id)
                    onFolderDeleted()
                    onDismiss()
                },
                onSavingChanged = { dialog.setCancelable(!it) },
                onSave = { updatedFolder, label ->
                    FolderLabelSync.setLabel(updatedFolder.id, label)
                    upsertFolder(updatedFolder)
                    onFolderUpdated()
                    onDismiss()
                }
            )
        }
    }

    @Composable
    private fun folderTypeLabel(type: FolderType): String = when (type) {
        FolderType.MANUAL -> stringResource(R.string.chat_aggregation_mode_manual)
        FolderType.PRESET_GROUPS -> stringResource(R.string.chat_aggregation_mode_all_groups)
        FolderType.PRESET_OFFICIALS -> stringResource(R.string.chat_aggregation_mode_all_officials)
        FolderType.SQL -> stringResource(R.string.chat_aggregation_mode_sql)
    }

    @Composable
    private fun FolderRow(folder: ChatFolder, onClick: () -> Unit) {
        val members = remember(folder) { getFolderMembers(folder) }
        val count = members.count { !isFolderId(it) }
        val childCount = members.count(::isFolderId)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(vertical = 8.dp)
        ) {
            Text(folder.name)
            val desc = when (folder.type) {
                FolderType.MANUAL -> pluralStringResource(
                    R.plurals.chat_aggregation_manual_conversation_count,
                    count,
                    count,
                )
                FolderType.PRESET_GROUPS -> pluralStringResource(
                    R.plurals.chat_aggregation_groups_conversation_count,
                    count,
                    count,
                )
                FolderType.PRESET_OFFICIALS -> pluralStringResource(
                    R.plurals.chat_aggregation_officials_conversation_count,
                    count,
                    count,
                )
                FolderType.SQL -> pluralStringResource(
                    R.plurals.chat_aggregation_sql_conversation_count,
                    count,
                    count,
                )
            }
            Text(desc)
            if (childCount > 0) {
                Text(stringResource(R.string.chat_aggregation_child_folder_count, childCount))
            }
        }
    }

    @Composable
    private fun FolderEditorDialog(
        title: String,
        folder: ChatFolder?,
        onDismiss: () -> Unit,
        onDelete: (suspend () -> Unit)? = null,
        onSavingChanged: (Boolean) -> Unit,
        onSave: suspend (ChatFolder, String) -> Unit
    ) {
        val scope = rememberCoroutineScope()
        var saving by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        fun submit(action: suspend () -> Unit) {
            saving = true
            onSavingChanged(true)
            failed = false
            scope.launch {
                try {
                    action()
                    showToast(localizedChatString(R.string.chat_aggregation_saved))
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    WeLogger.e(TAG, "Failed to save folder", error)
                    failed = true
                } finally {
                    saving = false
                    onSavingChanged(false)
                }
            }
        }
        val folderId = remember(folder) { folder?.id ?: newFolderId() }
        var name by remember(folder) { mutableStateOf(folder?.name ?: "") }
        // 归拢套归拢: 成员里混着真实会话和子归拢 id, 两个选择器分开编辑、保存时再合并。
        var members by remember(folder) {
            mutableStateOf(folder?.members?.filterNot(::isFolderId)?.toSet().orEmpty())
        }
        var childFolders by remember(folder) {
            mutableStateOf(folder?.members?.filter(::isFolderId)?.toSet().orEmpty())
        }
        var labelName by remember(folder) { mutableStateOf(FolderLabelSync.labelFor(folderId)) }

        var type by remember(folder) { mutableStateOf(folder?.type ?: FolderType.MANUAL) }
        var selectFields by remember(folder) { mutableStateOf(folder?.selectFields ?: "r.username") }
        var whereClause by remember(folder) { mutableStateOf(folder?.whereClause ?: "") }

        // 可挂进来的子归拢: 不能是自己, 也不能是自己的祖先(否则形成环)。
        val selectableChildFolders = remember(folderId) {
            val all = loadFolders()
            val ancestors = folderAncestors(all, folderId)
            all.filter { it.id != folderId && it.id !in ancestors }
        }

        val matchedCount = remember(type, members, selectFields, whereClause) {
            val tempFolder = ChatFolder(
                id = folderId,
                name = name,
                members = members.toList(),
                type = type,
                selectFields = selectFields,
                whereClause = whereClause
            )
            // Resolve directly instead of going through getFolderMembers: that cache is keyed
            // by folder id, and this preview folder reuses the id of the folder being edited,
            // so the cached (stale) member list would freeze the count at the first result.
            resolveFolderMembers(tempFolder).count { !isFolderId(it) }
        }

        var hasAvatar by remember(folderId) {
            mutableStateOf(CustomLocalFriendAvatars.hasCustomAvatar(folderId))
        }

        AlertDialogContent(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(),
            title = {
                Column {
                    Text(title)
                    if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (failed) Text(stringResource(R.string.logs_save_failed), color = MaterialTheme.colorScheme.error)
                }
            },
            text = {
                DefaultColumn {
                    OutlinedTextField(
                        enabled = !saving,
                        value = name,
                        onValueChange = { name = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.chat_aggregation_folder_name)) },
                        singleLine = true
                    )

                    if (type == FolderType.MANUAL || type == FolderType.SQL) {
                        OutlinedTextField(
                            enabled = !saving,
                            value = labelName,
                            onValueChange = { labelName = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.chat_aggregation_label)) },
                            supportingText = { Text(stringResource(R.string.chat_aggregation_label_hint)) },
                            singleLine = true
                        )
                        // 已有微信标签可以直接选, 不用手打名字。
                        val existingLabels = remember {
                            if (WeDatabaseApi.isReady) {
                                WeContactLabelApi.getAllLabels().map { it.labelName }
                            } else {
                                emptyList()
                            }
                        }
                        if (existingLabels.isNotEmpty()) {
                            val labelPickerContext = LocalContext.current
                            TextButton(
                                enabled = !saving,
                                onClick = {
                                    showComposeDialog(labelPickerContext) {
                                        LabelPickerDialog(
                                            labels = existingLabels,
                                            onDismiss = this.onDismiss,
                                            onSelect = {
                                                labelName = it
                                                this.onDismiss()
                                            },
                                        )
                                    }
                                }
                            ) {
                                Text(stringResource(R.string.chat_aggregation_label_pick))
                            }
                        }
                    }

                    var typeExpanded by remember { mutableStateOf(false) }
                    Column {
                        Text(
                            stringResource(R.string.chat_aggregation_mode),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !saving) { typeExpanded = true }
                                .padding(vertical = 8.dp)
                        ) {
                            Text(
                                text = folderTypeLabel(type),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                        DropdownMenu(
                            expanded = typeExpanded,
                            onDismissRequest = { typeExpanded = false }
                        ) {
                            DropdownMenuItem(
                                enabled = !saving,
                                text = { Text(stringResource(R.string.chat_aggregation_mode_manual)) },
                                onClick = {
                                    type = FolderType.MANUAL
                                    typeExpanded = false
                                }
                            )
                            DropdownMenuItem(
                                enabled = !saving,
                                text = { Text(stringResource(R.string.chat_aggregation_mode_all_groups)) },
                                onClick = {
                                    type = FolderType.PRESET_GROUPS
                                    typeExpanded = false
                                }
                            )
                            DropdownMenuItem(
                                enabled = !saving,
                                text = { Text(stringResource(R.string.chat_aggregation_mode_all_officials)) },
                                onClick = {
                                    type = FolderType.PRESET_OFFICIALS
                                    typeExpanded = false
                                }
                            )
                            DropdownMenuItem(
                                enabled = !saving,
                                text = { Text(stringResource(R.string.chat_aggregation_mode_sql)) },
                                onClick = {
                                    type = FolderType.SQL
                                    typeExpanded = false
                                }
                            )
                        }
                    }

                    when (type) {
                        FolderType.MANUAL -> {
                            Text(
                                pluralStringResource(
                                    R.plurals.chat_aggregation_selected_count,
                                    matchedCount,
                                    matchedCount,
                                ),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val context = LocalContext.current
                                val localizedContext = LocalXiaoFengLocalizedContext.current
                                Button(
                                    enabled = !saving,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        showComposeDialog(context) {
                                            ContactsSelector(
                                                title = localizedContext.getString(
                                                    R.string.chat_aggregation_choose_conversations,
                                                ),
                                                contacts = remember { WeDatabaseApi.getContacts() },
                                                initialSelectedWxIds = members,
                                                onDismiss = this.onDismiss,
                                                onConfirm = {
                                                    members = it
                                                    this.onDismiss()
                                                }
                                            )
                                        }
                                    }
                                ) {
                                    Text(stringResource(R.string.chat_aggregation_choose_conversations))
                                }

                                if (hasAvatar) {
                                    Button(enabled = !saving, onClick = {
                                        CustomLocalFriendAvatars.removeAvatar(folderId)
                                        hasAvatar = false
                                    }) {
                                        Text(stringResource(R.string.chat_aggregation_clear_avatar))
                                    }
                                }
                                Button(enabled = !saving, onClick = {
                                    if (!CustomLocalFriendAvatars.isEnabled) {
                                        showToast(
                                            localizedChatString(R.string.chat_aggregation_enable_custom_avatar),
                                        )
                                    }

                                    CustomLocalFriendAvatars.selectAvatarImage(HostInfo.application, folderId)
                                }) {
                                    Text(
                                        stringResource(
                                            if (hasAvatar) {
                                                R.string.chat_aggregation_change_avatar
                                            } else {
                                                R.string.chat_aggregation_set_avatar
                                            },
                                        ),
                                    )
                                }
                            }

                            // 归拢套归拢: 把其它归拢挂进这个归拢, 打开本归拢时它们就是一行
                            // 子归拢, 长按还能置顶。
                            val childPickerContext = LocalContext.current
                            Text(
                                stringResource(R.string.chat_aggregation_child_folders),
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Text(
                                text = if (childFolders.isEmpty()) {
                                    stringResource(R.string.chat_aggregation_child_folders_hint)
                                } else {
                                    stringResource(
                                        R.string.chat_aggregation_child_folder_selected,
                                        childFolders.size,
                                    )
                                },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    enabled = !saving && selectableChildFolders.isNotEmpty(),
                                    onClick = {
                                        showComposeDialog(childPickerContext) {
                                            ChildFolderPickerDialog(
                                                folders = selectableChildFolders,
                                                initialSelected = childFolders,
                                                onDismiss = this.onDismiss,
                                                onConfirm = {
                                                    childFolders = it
                                                    this.onDismiss()
                                                },
                                            )
                                        }
                                    }
                                ) {
                                    Text(stringResource(R.string.chat_aggregation_choose_child_folders))
                                }
                            }
                        }

                        FolderType.PRESET_GROUPS -> {
                            Text(
                                pluralStringResource(
                                    R.plurals.chat_aggregation_auto_groups_count,
                                    matchedCount,
                                    matchedCount,
                                ),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (hasAvatar) {
                                    Button(enabled = !saving, onClick = {
                                        CustomLocalFriendAvatars.removeAvatar(folderId)
                                        hasAvatar = false
                                    }) {
                                        Text(stringResource(R.string.chat_aggregation_clear_avatar))
                                    }
                                }
                                Button(
                                    enabled = !saving,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        CustomLocalFriendAvatars.selectAvatarImage(HostInfo.application, folderId)
                                    }
                                ) {
                                    Text(
                                        stringResource(
                                            if (hasAvatar) R.string.chat_aggregation_change_avatar
                                            else R.string.chat_aggregation_set_avatar,
                                        ),
                                    )
                                }
                            }
                        }

                        FolderType.PRESET_OFFICIALS -> {
                            Text(
                                pluralStringResource(
                                    R.plurals.chat_aggregation_auto_officials_count,
                                    matchedCount,
                                    matchedCount,
                                ),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (hasAvatar) {
                                    Button(enabled = !saving, onClick = {
                                        CustomLocalFriendAvatars.removeAvatar(folderId)
                                        hasAvatar = false
                                    }) {
                                        Text(stringResource(R.string.chat_aggregation_clear_avatar))
                                    }
                                }
                                Button(
                                    enabled = !saving,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        CustomLocalFriendAvatars.selectAvatarImage(HostInfo.application, folderId)
                                    }
                                ) {
                                    Text(
                                        stringResource(
                                            if (hasAvatar) R.string.chat_aggregation_change_avatar
                                            else R.string.chat_aggregation_set_avatar,
                                        ),
                                    )
                                }
                            }
                        }

                        FolderType.SQL -> {
                            OutlinedTextField(
                                enabled = !saving,
                                value = selectFields,
                                onValueChange = { selectFields = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text(stringResource(R.string.chat_aggregation_select_fields)) },
                                singleLine = true
                            )
                            OutlinedTextField(
                                enabled = !saving,
                                value = whereClause,
                                onValueChange = { whereClause = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text(stringResource(R.string.chat_aggregation_where_clause)) },
                                singleLine = false,
                                maxLines = 4
                            )
                            Text(
                                text = pluralStringResource(
                                    R.plurals.chat_aggregation_current_match_count,
                                    matchedCount,
                                    matchedCount,
                                ),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                text = stringResource(R.string.chat_aggregation_sql_help),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (hasAvatar) {
                                    Button(enabled = !saving, onClick = {
                                        CustomLocalFriendAvatars.removeAvatar(folderId)
                                        hasAvatar = false
                                    }) {
                                        Text(stringResource(R.string.chat_aggregation_clear_avatar))
                                    }
                                }
                                Button(
                                    enabled = !saving,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        CustomLocalFriendAvatars.selectAvatarImage(HostInfo.application, folderId)
                                    }
                                ) {
                                    Text(
                                        stringResource(
                                            if (hasAvatar) R.string.chat_aggregation_change_avatar
                                            else R.string.chat_aggregation_set_avatar,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = {
                if (onDelete != null) {
                    TextButton(onClick = { submit { onDelete() } }, enabled = !saving) { Text(stringResource(R.string.action_delete)) }
                }
                TextButton(onDismiss, enabled = !saving) { Text(stringResource(R.string.dialog_cancel)) }
            },
            confirmButton = {
                Button(
                    enabled = !saving && name.isNotBlank(),
                    onClick = {
                        val next = ChatFolder(
                            id = folderId,
                            name = name.trim(),
                            members = (members + childFolders).sorted(),
                            type = type,
                            selectFields = selectFields.trim(),
                            whereClause = whereClause.trim(),
                            // Carry the pin state forward — editing a folder must not reset its pin.
                            pinFlag = folder?.pinFlag ?: 0L
                        )
                        submit { onSave(next, labelName) }
                    }
                ) { Text(stringResource(R.string.dialog_confirm)) }
            }
        )
    }

    @Composable
    private fun ChildFolderPickerDialog(
        folders: List<ChatFolder>,
        initialSelected: Set<String>,
        onDismiss: () -> Unit,
        onConfirm: (Set<String>) -> Unit
    ) {
        var selected by remember { mutableStateOf(initialSelected) }
        AlertDialogContent(
            modifier = Modifier.fillMaxWidth(),
            title = { Text(stringResource(R.string.chat_aggregation_choose_child_folders)) },
            text = {
                if (folders.isEmpty()) {
                    Text(stringResource(R.string.chat_aggregation_no_child_folders))
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(folders, key = { it.id }) { child ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selected = if (child.id in selected) {
                                            selected - child.id
                                        } else {
                                            selected + child.id
                                        }
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(checked = child.id in selected, onCheckedChange = null)
                                Spacer(Modifier.width(12.dp))
                                Text(child.name)
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
            },
            confirmButton = {
                Button(onClick = { onConfirm(selected) }) { Text(stringResource(R.string.dialog_confirm)) }
            }
        )
    }

    /** 从微信已有的联系人标签里挑一个, 也可以选「不使用标签」。 */
    @Composable
    private fun LabelPickerDialog(
        labels: List<String>,
        onDismiss: () -> Unit,
        onSelect: (String) -> Unit
    ) {
        AlertDialogContent(
            modifier = Modifier.fillMaxWidth(),
            title = { Text(stringResource(R.string.chat_aggregation_label_pick)) },
            text = {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    item {
                        Text(
                            text = stringResource(R.string.chat_aggregation_label_none),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect("") }
                                .padding(vertical = 8.dp)
                        )
                    }
                    items(labels, key = { it }) { label ->
                        Text(
                            text = label,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(label) }
                                .padding(vertical = 8.dp)
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
            }
        )
    }

    private fun resolveFolderMembers(folder: ChatFolder): List<String> {
        return when (folder.type) {
            FolderType.MANUAL -> folder.members
            else -> {
                // 自动归拢的成员解析是 reconcile 里最贵的一步 (PRESET_GROUPS 的 LIKE '%@chatroom'
                // 是全表扫描, 自定义 SQL 是 rcontact/img_flag/rconversation 三表 JOIN), 而成员列表
                // 短时间内几乎不变, 所以按归拢缓存, 配置一变 (selectFields/whereClause) 立即失效。
                val signature = "${folder.type.name}|${folder.selectFields}|${folder.whereClause}"
                val now = SystemClock.uptimeMillis()
                val cached = autoMembersCache[folder.id]
                if (cached != null && cached.signature == signature &&
                    now - cached.at < AUTO_MEMBERS_CACHE_MS
                ) {
                    return cached.members
                }
                val resolved = runCatching { queryAutoFolderMembers(folder) }
                    .onFailure {
                        WeLogger.e(TAG, "failed to resolve members of folder ${folder.id}", it)
                    }
                if (resolved.isSuccess) {
                    autoMembersCache[folder.id] =
                        CachedMembers(signature, resolved.getOrDefault(emptyList()), now)
                }
                resolved.getOrDefault(emptyList())
            }
        }
    }

    private fun getFolderMembers(folder: ChatFolder): List<String> {
        if (folder.type == FolderType.MANUAL) {
            return folder.members
        }
        folderMembersCache[folder.id]?.let { return it }
        if (!WeDatabaseApi.isReady) {
            return emptyList()
        }
        // Cache empty results too: re-running an "all groups" scan for a folder that currently
        // matches nothing would otherwise hit the database on every avatar bind.
        return resolveFolderMembers(folder).also { folderMembersCache[folder.id] = it }
    }

    private fun getFallbackAvatarMember(folderId: String): String? {
        fallbackAvatarCache[folderId]?.let { return it }
        val folder = folderById(folderId) ?: return null
        val members = getFolderMembers(folder).filterNot(::isFolderId).distinct()
        if (members.isEmpty()) return null
        // Prefer the member whose conversation most recently saw activity: WeChat bumps
        // rconversation.conversationTime on every sent or received message, so the folder
        // borrows the avatar of the chat that last lit up rather than an arbitrary first
        // member. Falls back to the first member when none of them has any message yet.
        return (latestActiveMember(folderId) ?: members.firstOrNull())
            ?.also { fallbackAvatarCache[folderId] = it }
    }

    /**
     * Member with the newest conversationTime (latest sent/received message), or null.
     *
     * Queries the materialized [ConversationTable.PARENT_REF] instead of binding every member id:
     * an "all groups" folder can exceed SQLite's bound-parameter limit, and this runs on the UI
     * thread for every bind of the folder's avatar.
     */
    private fun latestActiveMember(folderId: String): String? {
        if (!WeDatabaseApi.isReady) return null
        return runCatching {
            withQueryRewriteSuppressed {
                WeDatabaseApi.rawQuery(
                    "SELECT ${ConversationTable.USERNAME} FROM ${ConversationTable.NAME} " +
                            "WHERE ${ConversationTable.PARENT_REF}=? AND ${ConversationTable.CONVERSATION_TIME} > 0 " +
                            "AND ${ConversationTable.USERNAME} NOT LIKE ? " +
                            "ORDER BY ${ConversationTable.CONVERSATION_TIME} DESC LIMIT 1",
                    arrayOf(folderId, "$FOLDER_PREFIX%")
                ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
            }
        }.onFailure {
            WeLogger.w(TAG, "failed to resolve latest active member", it)
        }.getOrNull()
    }

    @Volatile
    private var foldersCache: List<ChatFolder>? = null

    private fun loadFolders(): List<ChatFolder> {
        foldersCache?.let { return it }
        return runBlocking(Dispatchers.IO) {
            JsonDataMigration.requireCompleted("chat", "folders")
            XiaoFengDatabase.instance.conversationCollectionDao().getFolders()
        }.also { foldersCache = it }
    }

    private fun invalidateFolders() {
        foldersCache = null
        folderMembersCache.clear()
        autoMembersCache.clear()
        fallbackAvatarCache.clear()
    }

    private suspend fun upsertFolder(folder: ChatFolder) {
        try {
            XiaoFengDatabase.instance.conversationCollectionDao().putFolder(folder)
        } finally {
            invalidateFolders()
        }
        syncFoldersToDatabase()
    }

    private suspend fun deleteFolder(id: String) {
        try {
            XiaoFengDatabase.instance.conversationCollectionDao().removeFolder(id)
        } finally {
            invalidateFolders()
        }
        FolderLabelSync.forget(id)
        syncFoldersToDatabase()
    }

    private fun folderById(folderId: String): ChatFolder? {
        return loadFolders().firstOrNull { it.id == folderId }
    }
}
