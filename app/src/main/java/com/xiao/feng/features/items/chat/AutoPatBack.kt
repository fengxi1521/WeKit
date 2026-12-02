package com.xiao.feng.features.items.chat

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Touch_app
import com.xiao.feng.R
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.featurepoints.abc.IResolveDex
import com.xiao.feng.featurepoints.dsl.dexMethod
import com.xiao.feng.features.api.core.WeApi
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.WeMessageApi
import com.xiao.feng.features.api.core.models.IWeContact
import com.xiao.feng.features.api.ui.WeChatInputBarMenuApi
import com.xiao.feng.features.api.ui.WeCurrentConversationApi
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.features.items.contacts.HideContacts
import com.xiao.feng.ui.content.AlertDialogContent
import com.xiao.feng.ui.content.Button
import com.xiao.feng.ui.content.ContactsSelector
import com.xiao.feng.ui.content.DefaultColumn
import com.xiao.feng.ui.content.m3.BaseItemContainer
import com.xiao.feng.ui.content.m3.IntNumberPickerWidget
import com.xiao.feng.ui.content.m3.SegmentedColumn
import com.xiao.feng.ui.content.m3.SwitchWidget
import com.xiao.feng.ui.utils.ListItem
import com.xiao.feng.ui.utils.showComposeDialog
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.strings.isGroupChatWxId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 别人拍我一拍时, 自动在同一个会话里拍回去, 拍几次就回几次。
 *
 * `PatMsgExtension.insertPatMsg` 是宿主拍一拍消息的唯一写入点: 第一条拍一拍会插入新消息,
 * 接连的拍一拍则被合并进已有消息。合并分支返回的 msgId 是 0, 不能拿返回值判断"是否真的收到
 * 了一次拍"。同一次拍一拍还可能被宿主重复写入 (同步重放/合并重建), 这些调用的 svrId 相同,
 * 因此按 svrId 去重: 一次拍只回一次, 不同的拍各回一次。
 *
 * 只对「别人拍我」回拍: 自己发出的拍一拍不会再触发, 天然避免死循环。
 */
object AutoPatBack : ClickableFeature(), IResolveDex {

    override val technicalId = "自动回拍"
    override val nameRes = R.string.feature_auto_pat_back_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_auto_pat_back_description

    private const val TAG = "AutoPatBack"
    private const val KEY_TARGETS = "auto_pat_back_targets"
    private const val KEY_EXCLUDED_TARGETS = "auto_pat_back_excluded_targets"
    private const val KEY_DELAY = "auto_pat_back_delay_seconds"

    /** 收到拍一拍后等待多久再回拍。 */
    var delaySeconds: Int by prefOption(KEY_DELAY, 2)

    /** 同一次拍一拍的重复写入会在这段时间内被忽略。 */
    private const val HANDLED_TTL_MILLIS = 10 * 60 * 1000L

    /** (talker|fromUser|svrId) → 首次处理时间。 */
    private val handledPatIds = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** `PatMsgExtension.insertPatMsg(talker, fromUser, pattedUser, ...)`: 拍一拍消息的唯一写入器。 */
    private val methodPatMsgInsert by dexMethod()

    /** 生效会话; 为空表示所有聊天。 */
    var targets: Set<String> by prefOption(KEY_TARGETS, emptySet<String>())

    /** 全部聊天模式下被单独关闭的会话; 只在 [targets] 为空时生效。 */
    var excludedTargets: Set<String> by prefOption(KEY_EXCLUDED_TARGETS, emptySet<String>())

    /** 本会话当前是否生效; 输入栏长按菜单里的单会话开关用它显示状态。 */
    fun isGroupEnabled(talker: String): Boolean =
        if (targets.isEmpty()) talker !in excludedTargets else talker in targets

    /** 输入栏长按: 只改当前会话的生效状态, 不影响其他聊天。 */
    fun setGroupEnabled(talker: String, enabled: Boolean) {
        if (targets.isEmpty()) {
            excludedTargets = if (enabled) excludedTargets - talker else excludedTargets + talker
        } else {
            targets = if (enabled) targets + talker else targets - talker
        }
    }

    /** 输入栏 "+" 菜单: 单击进完整配置, 长按只调总开关和当前群开关。 */
    private val menuProvider = WeChatInputBarMenuApi.IActionItemsProvider {
        val talker = WeCurrentConversationApi.value
        listOf(
            WeChatInputBarMenuApi.ActionItem(
                id = "auto_pat_back",
                icon = MaterialSymbols.Outlined.Touch_app,
                label = localizedChatString(R.string.feature_auto_pat_back_name),
                onClick = { context, _ -> showAutoPatBackDialog(context) },
                onLongClick = { context, _ -> showAutoPatBackGroupDialog(context, talker) },
            ),
        )
    }

    private var scope = newScope()

    override fun onEnable() {
        if (!scope.coroutineContext[Job]!!.isActive) scope = newScope()
        WeChatInputBarMenuApi.addProvider(menuProvider)
        if (methodPatMsgInsert.isPlaceholder) {
            WeLogger.e(TAG, "pat message writer wasn't resolved; auto pat back is skipped")
            return
        }

        methodPatMsgInsert.hookAfter {
            val talker = args[0] as String
            val fromUser = args[1] as String
            val pattedUser = args[2] as String
            val svrId = args[5] as? Long ?: 0L
            WeLogger.d(TAG, "pat insert: talker=$talker from=$fromUser patted=$pattedUser svrId=$svrId")

            // 只有「别人拍我」才回拍; 自己发出的拍一拍不处理。
            val self = WeApi.selfWxId
            if (self.isEmpty() || pattedUser != self || fromUser == self) return@hookAfter
            if (!isGroupEnabled(talker)) return@hookAfter

            // 被隐藏联系人拦截时宿主不会真的写入消息, 这时不回拍。
            if (HideContacts.isEnabled && HideContacts.isHiddenNow(fromUser)) return@hookAfter

            // 同一次拍可能被宿主写入多次; svrId 相同就只回一次。
            if (!firstTimeSeeing(talker, fromUser, svrId)) return@hookAfter

            scope.launch {
                delay(delaySeconds.coerceIn(1, 10) * 1000L)
                val sent = runCatching { WeMessageApi.sendPat(talker, fromUser) }.getOrDefault(false)
                WeLogger.i(TAG, "auto pat back: talker=$talker from=$fromUser sent=$sent")
            }
        }
    }

    override fun onDisable() {
        WeChatInputBarMenuApi.removeProvider(menuProvider)
        scope.cancel()
    }

    /**
     * 同一次拍一拍被宿主重复写入时 svrId 相同, 返回 false。
     * svrId 为 0 (本地写入/老版本) 时无法区分, 按新的一次处理。
     */
    private fun firstTimeSeeing(talker: String, fromUser: String, svrId: Long): Boolean {
        if (svrId == 0L) return true
        val now = System.currentTimeMillis()
        if (handledPatIds.size > 256) {
            handledPatIds.entries.removeIf { now - it.value > HANDLED_TTL_MILLIS }
        }
        return handledPatIds.putIfAbsent("$talker|$fromUser|$svrId", now) == null
    }

    override fun onClick(context: ComponentActivity) = showAutoPatBackDialog(context)

    /** 「进群自动启用」入口: 把新群加入生效集合。 */
    fun addToGroup(groupId: String) = setGroupEnabled(groupId, true)

    /** 「退群清理」入口: 从生效集合移除。 */
    fun removeFromGroup(groupId: String) = setGroupEnabled(groupId, false)

    private fun newScope() = CoroutineScope(Dispatchers.IO + SupervisorJob())
}

private fun showAutoPatBackDialog(context: Context) {
    showComposeDialog(context) {
        var targets by remember { mutableStateOf(AutoPatBack.targets) }
        var delaySeconds by remember { mutableIntStateOf(AutoPatBack.delaySeconds) }
        var contacts by remember { mutableStateOf<List<IWeContact>>(emptyList()) }
        LaunchedEffect(Unit) {
            contacts = withContext(Dispatchers.IO) {
                if (!WeDatabaseApi.isReady) return@withContext emptyList<IWeContact>()
                runCatching {
                    buildList {
                        addAll(WeDatabaseApi.getFriends())
                        addAll(WeDatabaseApi.getGroups())
                    }
                }.getOrDefault(emptyList())
            }
        }

        AlertDialogContent(
            modifier = Modifier.fillMaxWidth(),
            title = { Text(stringResource(R.string.feature_auto_pat_back_name)) },
            text = {
                DefaultColumn {
                    Text(
                        stringResource(R.string.feature_auto_pat_back_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    ListItem(
                        modifier = Modifier.clickable {
                            showComposeDialog(context) {
                                ContactsSelector(
                                    title = stringResource(R.string.keyword_auto_reply_targets_select),
                                    contacts = contacts,
                                    initialSelectedWxIds = targets,
                                    onDismiss = this.onDismiss,
                                    onConfirm = { selected ->
                                        targets = selected
                                        AutoPatBack.targets = selected
                                        this.onDismiss()
                                    },
                                )
                            }
                        },
                        content = { Text(stringResource(R.string.keyword_auto_reply_targets_title)) },
                        supportingContent = {
                            Text(
                                if (targets.isEmpty()) {
                                    stringResource(R.string.keyword_auto_reply_targets_empty)
                                } else {
                                    stringResource(R.string.keyword_auto_reply_targets_count, targets.size)
                                }
                            )
                        },
                    )

                    BaseItemContainer {
                        IntNumberPickerWidget(
                            title = stringResource(R.string.auto_pat_back_delay_title),
                            description = stringResource(R.string.auto_pat_back_delay_description),
                            value = delaySeconds,
                            startInt = 1,
                            endInt = 10,
                            stepSize = 1,
                            valueSuffix = "s",
                            onValueChange = {
                                delaySeconds = it
                                AutoPatBack.delaySeconds = it
                            },
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = onDismiss) {
                    Text(stringResource(R.string.dialog_close))
                }
            },
        )
    }
}

/** 长按 "+" 菜单: 总开关 + 当前群聊开关 (只在群聊里显示)。 */
private fun showAutoPatBackGroupDialog(context: Context, talker: String) {
    showComposeDialog(context) {
        var enabled by remember { mutableStateOf(AutoPatBack.isEnabled) }
        var groupEnabled by remember { mutableStateOf(AutoPatBack.isGroupEnabled(talker)) }

        AlertDialogContent(
            title = { Text(stringResource(R.string.feature_auto_pat_back_name)) },
            text = {
                SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                    item {
                        SwitchWidget(
                            title = stringResource(R.string.feature_auto_pat_back_name),
                            description = stringResource(R.string.feature_auto_pat_back_description),
                            checked = enabled,
                            onCheckedChange = {
                                enabled = it
                                AutoPatBack.applyToggle(it)
                            },
                        )
                    }
                    if (talker.isGroupChatWxId) {
                        item {
                            SwitchWidget(
                                title = stringResource(R.string.auto_pat_back_current_chat_title),
                                description = stringResource(R.string.auto_pat_back_current_chat_description),
                                checked = enabled && groupEnabled,
                                onCheckedChange = {
                                    groupEnabled = it
                                    AutoPatBack.setGroupEnabled(talker, it)
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = onDismiss) {
                    Text(stringResource(R.string.action_done))
                }
            },
        )
    }
}
