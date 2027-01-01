package com.xiao.feng.features.items.chat

import android.content.ContentValues
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import com.xiao.feng.constants.Preferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.xiao.feng.R
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.WeDatabaseListenerApi
import com.xiao.feng.features.api.core.WeMessageApi
import com.xiao.feng.features.api.core.models.IWeContact
import com.xiao.feng.features.api.core.models.MessageType
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.features.items.chat.ai.BoundedDedupSet
import com.xiao.feng.ui.content.AlertDialogContent
import com.xiao.feng.ui.content.Button
import com.xiao.feng.ui.content.ContactsSelector
import com.xiao.feng.ui.content.DefaultColumn
import com.xiao.feng.ui.content.m3.BaseItemContainer
import com.xiao.feng.ui.content.m3.IntNumberPickerWidget
import com.xiao.feng.ui.content.m3.SwitchWidget
import com.xiao.feng.ui.utils.ListItem
import com.xiao.feng.ui.utils.showComposeDialog
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.serialization.DefaultJson
import com.xiao.feng.utils.serialization.XmlUtils
import com.xiao.feng.utils.strings.isGroupChatWxId
import com.xiao.feng.utils.strings.stripWxId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlin.random.Random

private const val AUTO_REPEAT_DEFAULT_THRESHOLD = 2
private const val AUTO_REPEAT_MIN_THRESHOLD = 2
private const val AUTO_REPEAT_MAX_THRESHOLD = 20

private const val AUTO_REPEAT_DEFAULT_INTERVAL_MINUTES = 1
private const val AUTO_REPEAT_MIN_INTERVAL_MINUTES = 0
private const val AUTO_REPEAT_MAX_INTERVAL_MINUTES = 120

private const val AUTO_REPEAT_DEFAULT_DEDUP_MINUTES = 120
private const val AUTO_REPEAT_MIN_DEDUP_MINUTES = 0
private const val AUTO_REPEAT_MAX_DEDUP_MINUTES = 1440

private const val AUTO_REPEAT_DEFAULT_DELAY_SECONDS = 1
private const val AUTO_REPEAT_MIN_DELAY_SECONDS = 0
private const val AUTO_REPEAT_MAX_DELAY_SECONDS = 10

private const val MAX_DEDUP_ENTRIES = 512

/**
 * 会话里连续出现相同的文本消息达到设定条数后, 自动发送同一句话。
 *
 * 计数按会话进行, 且不区分发送者 (群聊里不同人连续发同一句也算复读)。自己发出的消息
 * (`isSend != 0`) 完全不参与计数, 所以自动发出的复读不会反过来触发自己。
 */
object AutoRepeat : ClickableFeature(), WeDatabaseListenerApi.IInsertListener {

    override val technicalId = "自动复读"
    override val nameRes = R.string.feature_auto_repeat_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_auto_repeat_description

    private const val TAG = "AutoRepeat"
    private const val KEY_TARGETS = "auto_repeat_targets"
    private const val KEY_THRESHOLD = "auto_repeat_threshold"
    private const val KEY_THRESHOLD_MAX = "auto_repeat_threshold_max"
    private const val KEY_MUTED_GROUPS = "auto_repeat_muted_groups"
    private const val KEY_INTERVAL_MINUTES = "auto_repeat_interval_minutes"
    private const val KEY_EXCLUDE_KEYWORDS = "auto_repeat_exclude_keywords"
    private const val KEY_EXCLUDE_EXACT = "auto_repeat_exclude_exact"
    private const val KEY_EXCLUDE_ENTRIES = "auto_repeat_exclude_entries"
    private const val KEY_DEDUP_MINUTES = "auto_repeat_dedup_minutes"
    private const val KEY_DELAY_SECONDS = "auto_repeat_delay_seconds"

    private const val SEND_DELAY_MILLIS = 500L
    private const val MAX_SEEN_KEYS = 256

    /** 骰子消息没有文本内容, 用这个内部标记参与连续计数。 */
    private const val DICE_TOKEN = "\u0000dice"

    /** 群消息正文开头的 `发送者wxid:\n` 前缀。 */
    private val SENDER_PREFIX_REGEX = Regex("""^([^:\n]+):\n""")

    /** 生效会话; 为空表示所有聊天。 */
    var targets: Set<String> by prefOption(KEY_TARGETS, emptySet<String>())

    /** 单独关闭自动复读的群; 由输入栏「+」菜单长按切换。 */
    var mutedGroups: Set<String> by prefOption(KEY_MUTED_GROUPS, emptySet<String>())

    /** 连续相同消息达到该条数后自动复读。 */
    var repeatThreshold: Int by prefOption(KEY_THRESHOLD, AUTO_REPEAT_DEFAULT_THRESHOLD)

    /**
     * 随机上限: 每轮连续相同消息在 [repeatThreshold, repeatThresholdMax] 之间随机取一个条数,
     * 达到后再复读; 等于 [repeatThreshold] 时行为固定。
     */
    var repeatThresholdMax: Int by prefOption(KEY_THRESHOLD_MAX, AUTO_REPEAT_DEFAULT_THRESHOLD)

    /** 两次自动复读之间的最小间隔(分钟), 避免短时间内连续复读; 0 表示不限制。 */
    var repeatIntervalMinutes: Int by prefOption(
        KEY_INTERVAL_MINUTES,
        AUTO_REPEAT_DEFAULT_INTERVAL_MINUTES,
    )

    /** 旧版不复读关键词 (逗号/空格分隔) 与全局匹配模式; 仅用于迁移成逐条配置。 */
    private var legacyExcludeKeywords: String by prefOption(KEY_EXCLUDE_KEYWORDS, "")
    private var legacyExcludeExact: Boolean by prefOption(KEY_EXCLUDE_EXACT, false)

    private var excludeEntriesRaw: String by prefOption(KEY_EXCLUDE_ENTRIES, "")

    /** 一条「不复读关键词」及其匹配模式。 */
    @Serializable
    data class ExcludeKeyword(val text: String, val exact: Boolean = false)

    /** 不复读关键词; 每条可以单独选「完全匹配」或「不完全匹配(包含)」。 */
    var excludeKeywordEntries: List<ExcludeKeyword>
        get() {
            val raw = excludeEntriesRaw
            if (raw.isNotBlank()) {
                return runCatching { DefaultJson.decodeFromString<List<ExcludeKeyword>>(raw) }
                    .getOrDefault(emptyList())
            }
            // 旧版只有一个全局开关, 迁移时把它的模式套用到每一条上。
            return legacyExcludeKeywords.split(',', '，', '、', ' ', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .map { ExcludeKeyword(it, legacyExcludeExact) }
        }
        set(value) {
            excludeEntriesRaw = DefaultJson.encodeToString(value)
        }

    /** 同一会话里同一句话在该时间内不再复读; 0 表示不限制。 */
    var dedupWindowMinutes: Int by prefOption(KEY_DEDUP_MINUTES, AUTO_REPEAT_DEFAULT_DEDUP_MINUTES)

    /** 触发后延迟多久再发送(秒)。 */
    var repeatDelaySeconds: Int by prefOption(KEY_DELAY_SECONDS, AUTO_REPEAT_DEFAULT_DELAY_SECONDS)

    private class ConversationState(
        var lastToken: String = "",
        var lastSender: String = "",
        var count: Int = 0,
        /** 本轮随机选定的触发条数。 */
        var targetCount: Int = 0,
        var lastSentAt: Long = 0L,
    )

    private val lock = Any()
    private val states = HashMap<String, ConversationState>()
    private val seenKeys = BoundedDedupSet<String>(MAX_SEEN_KEYS)

    /** `会话|内容` -> 最近一次自动复读的时间, 用于冷却窗口内不重复同一句。 */
    private val lastRepeatedAt = LinkedHashMap<String, Long>()

    private var scope = newScope()

    override fun onEnable() {
        if (!scope.coroutineContext[Job]!!.isActive) scope = newScope()
        WeDatabaseListenerApi.addInsertListener(this, setOf("message"))
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeInsertListener(this)
        scope.cancel()
        synchronized(lock) {
            states.clear()
            seenKeys.clear()
            lastRepeatedAt.clear()
        }
    }

    override fun onInsert(table: String, values: ContentValues) {
        if (table != "message") return
        if ((values.getAsInteger("isSend") ?: 0) != 0) return
        val type = values.getAsInteger("type") ?: return
        if (type != MessageType.TEXT.code && type != MessageType.STICKER.code) return

        val talker = values.getAsString("talker") ?: return
        if (targets.isNotEmpty() && talker !in targets) return
        if (talker in mutedGroups) return

        val rawContent = values.getAsString("content") ?: return
        val sender = if (talker.isGroupChatWxId) {
            SENDER_PREFIX_REGEX.find(rawContent)?.groupValues?.get(1) ?: talker
        } else {
            talker
        }
        val token = if (type == MessageType.STICKER.code) {
            val md5 = XmlUtils.extractXmlAttr(rawContent, "md5")
                .ifEmpty { XmlUtils.extractXmlTag(rawContent, "md5") }
            if (!md5.equals(EmojiGameControl.MD5_DICE, ignoreCase = true)) return
            DICE_TOKEN
        } else {
            (if (talker.isGroupChatWxId) rawContent.stripWxId() else rawContent).trim()
        }
        if (token.isEmpty()) return

        val threshold = repeatThreshold.coerceIn(AUTO_REPEAT_MIN_THRESHOLD, AUTO_REPEAT_MAX_THRESHOLD)
        val thresholdMax = repeatThresholdMax.coerceIn(threshold, AUTO_REPEAT_MAX_THRESHOLD)
        val cooldownMillis =
            repeatIntervalMinutes.coerceIn(
                AUTO_REPEAT_MIN_INTERVAL_MINUTES,
                AUTO_REPEAT_MAX_INTERVAL_MINUTES,
            ) * 60_000L
        val sendDelayMillis = maxOf(
            SEND_DELAY_MILLIS,
            repeatDelaySeconds.coerceIn(AUTO_REPEAT_MIN_DELAY_SECONDS, AUTO_REPEAT_MAX_DELAY_SECONDS) * 1000L,
        )
        val excludeEntries = excludeKeywordEntries
        val dedupWindowMillis = dedupWindowMinutes
            .coerceIn(AUTO_REPEAT_MIN_DEDUP_MINUTES, AUTO_REPEAT_MAX_DEDUP_MINUTES) * 60_000L
        val now = System.currentTimeMillis()
        val shouldRepeat = synchronized(lock) {
            // 宿主可能重复插入同一行, 先按消息标识去重, 避免把一条消息算成两条。
            // 不能只用 createTime/msgSvrId: 收到的新消息在插入阶段可能还没有这两个字段,
            // 那样同一个会话里所有消息会得到相同的 key, 只有第一条能计数, 永远触发不了复读。
            // 骰子的内容固定, 用同样方式去重会把连续骰子全当成同一条, 所以骰子不做去重。
            if (token != DICE_TOKEN) {
                val dedupKey = "$talker|$token|${values.get("createTime")}|${values.get("msgSvrId")}"
                if (!seenKeys.add(dedupKey)) return@synchronized false
            }

            val state = states.getOrPut(talker) { ConversationState() }
            if (token == state.lastToken) {
                // 同一个人连续刷同一句不算复读, 只有换了人发送才继续累计。
                if (sender == state.lastSender) return@synchronized false
                state.count++
                state.lastSender = sender
            } else {
                state.lastToken = token
                state.lastSender = sender
                state.count = 1
            }
            // 每轮开始时随机挑选本轮需要的条数, 让复读不是每次都固定条数。
            if (state.targetCount !in threshold..thresholdMax) {
                state.targetCount = pickTargetCount(threshold, thresholdMax)
            }

            // 命中「不复读关键词」: 按普通消息重置连续计数, 但绝不发出复读。
            if (isExcluded(token, excludeEntries)) return@synchronized false

            if (state.count >= state.targetCount && now - state.lastSentAt >= cooldownMillis) {
                state.count = 0
                state.targetCount = pickTargetCount(threshold, thresholdMax)
                // 冷却窗口内已经复读过的同一句不再重复发送。
                val lastAt = lastRepeatedAt["$talker|$token"]
                if (dedupWindowMillis > 0 && lastAt != null && now - lastAt < dedupWindowMillis) {
                    return@synchronized false
                }
                state.lastSentAt = now
                if (dedupWindowMillis > 0) rememberRepeated(talker, token, now)
                true
            } else {
                false
            }
        }
        if (!shouldRepeat) return

        scope.launch {
            delay(sendDelayMillis)
            val sent = if (token == DICE_TOKEN) {
                runCatching { WeMessageApi.sendEmojiByMd5(talker, EmojiGameControl.MD5_DICE) }
                    .getOrDefault(false)
            } else {
                runCatching { WeMessageApi.sendText(talker, token) }.getOrDefault(false)
            }
            if (Preferences.verboseLog) {
                WeLogger.i(TAG, "auto repeat: talker=$talker threshold=$threshold-$thresholdMax dice=${token == DICE_TOKEN} sent=$sent")
            } else {
                WeLogger.i(TAG, "auto repeat: threshold=$threshold-$thresholdMax dice=${token == DICE_TOKEN} sent=$sent")
            }
        }
    }

    override fun onClick(context: ComponentActivity) = showAutoRepeatDialog(context)

    /** 「进群自动启用」入口: 把新群加入生效集合。 */
    fun addToGroup(groupId: String) {
        if (targets.isEmpty()) return  // 全部模式, 无需追加
        if (groupId in targets) return
        targets = targets + groupId
    }

    /** 「退群清理」入口: 从生效集合移除。 */
    fun removeFromGroup(groupId: String) {
        if (groupId in targets) targets = targets - groupId
        if (groupId in mutedGroups) mutedGroups = mutedGroups - groupId
    }

    fun isGroupEnabled(groupId: String): Boolean = groupId !in mutedGroups

    fun setGroupEnabled(groupId: String, enabled: Boolean) {
        mutedGroups = if (enabled) mutedGroups - groupId else mutedGroups + groupId
    }

    private fun isExcluded(token: String, entries: List<ExcludeKeyword>): Boolean =
        entries.any { entry -> if (entry.exact) token == entry.text else entry.text in token }

    private fun pickTargetCount(min: Int, max: Int): Int =
        if (min >= max) min else Random.nextInt(min, max + 1)

    /** 记录本次复读并限制缓存大小, 避免长期运行后无限增长。 */
    private fun rememberRepeated(talker: String, token: String, now: Long) {
        val key = "$talker|$token"
        lastRepeatedAt.remove(key)
        lastRepeatedAt[key] = now
        while (lastRepeatedAt.size > MAX_DEDUP_ENTRIES) {
            lastRepeatedAt.remove(lastRepeatedAt.keys.first())
        }
    }

    private fun newScope() = CoroutineScope(Dispatchers.IO + SupervisorJob())
}

fun showAutoRepeatDialog(context: Context) {
    showComposeDialog(context) {
        var enabled by remember { mutableStateOf(AutoRepeat.isEnabled) }
        var targets by remember { mutableStateOf(AutoRepeat.targets) }
        var threshold by remember {
            mutableIntStateOf(
                AutoRepeat.repeatThreshold.coerceIn(AUTO_REPEAT_MIN_THRESHOLD, AUTO_REPEAT_MAX_THRESHOLD)
            )
        }
        var thresholdMax by remember {
            mutableIntStateOf(
                AutoRepeat.repeatThresholdMax.coerceIn(
                    AutoRepeat.repeatThreshold.coerceIn(
                        AUTO_REPEAT_MIN_THRESHOLD,
                        AUTO_REPEAT_MAX_THRESHOLD,
                    ),
                    AUTO_REPEAT_MAX_THRESHOLD,
                )
            )
        }
        var interval by remember {
            mutableIntStateOf(
                AutoRepeat.repeatIntervalMinutes.coerceIn(
                    AUTO_REPEAT_MIN_INTERVAL_MINUTES,
                    AUTO_REPEAT_MAX_INTERVAL_MINUTES,
                )
            )
        }
        var delaySeconds by remember {
            mutableIntStateOf(
                AutoRepeat.repeatDelaySeconds.coerceIn(
                    AUTO_REPEAT_MIN_DELAY_SECONDS,
                    AUTO_REPEAT_MAX_DELAY_SECONDS,
                )
            )
        }
        var excludeEntries by remember { mutableStateOf(AutoRepeat.excludeKeywordEntries) }
        var dedupMinutes by remember {
            mutableIntStateOf(
                AutoRepeat.dedupWindowMinutes.coerceIn(
                    AUTO_REPEAT_MIN_DEDUP_MINUTES,
                    AUTO_REPEAT_MAX_DEDUP_MINUTES,
                )
            )
        }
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
            title = { Text(stringResource(R.string.feature_auto_repeat_name)) },
            text = {
                DefaultColumn(Modifier.verticalScroll(rememberScrollState())) {
                    BaseItemContainer {
                        SwitchWidget(
                            title = stringResource(R.string.feature_auto_repeat_name),
                            description = stringResource(R.string.feature_auto_repeat_description),
                            checked = enabled,
                            onCheckedChange = { checked ->
                                enabled = checked
                                AutoRepeat.applyToggle(checked)
                            },
                        )
                    }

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
                                        AutoRepeat.targets = selected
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
                            title = stringResource(R.string.auto_repeat_threshold_title),
                            description = stringResource(R.string.auto_repeat_threshold_description),
                            value = threshold,
                            startInt = AUTO_REPEAT_MIN_THRESHOLD,
                            endInt = AUTO_REPEAT_MAX_THRESHOLD,
                            stepSize = 1,
                            valueSuffix = stringResource(R.string.auto_repeat_threshold_suffix),
                            onValueChange = { value ->
                                threshold = value
                                AutoRepeat.repeatThreshold = value
                                if (thresholdMax < value) {
                                    thresholdMax = value
                                    AutoRepeat.repeatThresholdMax = value
                                }
                            },
                        )
                    }

                    BaseItemContainer {
                        IntNumberPickerWidget(
                            title = stringResource(R.string.auto_repeat_threshold_max_title),
                            description = stringResource(R.string.auto_repeat_threshold_max_description),
                            value = thresholdMax.coerceAtLeast(threshold),
                            startInt = threshold,
                            endInt = AUTO_REPEAT_MAX_THRESHOLD,
                            stepSize = 1,
                            valueSuffix = stringResource(R.string.auto_repeat_threshold_suffix),
                            onValueChange = { value ->
                                thresholdMax = value
                                AutoRepeat.repeatThresholdMax = value
                            },
                        )
                    }

                    BaseItemContainer {
                        IntNumberPickerWidget(
                            title = stringResource(R.string.auto_repeat_interval_title),
                            description = stringResource(R.string.auto_repeat_interval_description),
                            value = interval,
                            startInt = AUTO_REPEAT_MIN_INTERVAL_MINUTES,
                            endInt = AUTO_REPEAT_MAX_INTERVAL_MINUTES,
                            stepSize = 1,
                            valueSuffix = stringResource(R.string.auto_repeat_interval_suffix),
                            onValueChange = { value ->
                                interval = value
                                AutoRepeat.repeatIntervalMinutes = value
                            },
                        )
                    }

                    BaseItemContainer {
                        IntNumberPickerWidget(
                            title = stringResource(R.string.auto_repeat_delay_title),
                            description = stringResource(R.string.auto_repeat_delay_description),
                            value = delaySeconds,
                            startInt = AUTO_REPEAT_MIN_DELAY_SECONDS,
                            endInt = AUTO_REPEAT_MAX_DELAY_SECONDS,
                            stepSize = 1,
                            valueSuffix = stringResource(R.string.auto_repeat_delay_suffix),
                            onValueChange = { value ->
                                delaySeconds = value
                                AutoRepeat.repeatDelaySeconds = value
                            },
                        )
                    }

                    ListItem(
                        modifier = Modifier.clickable {
                            showComposeDialog(context) {
                                ExcludeKeywordDialog(
                                    entries = excludeEntries,
                                    onChange = { updated ->
                                        excludeEntries = updated
                                        AutoRepeat.excludeKeywordEntries = updated
                                    },
                                    onDismiss = this.onDismiss,
                                )
                            }
                        },
                        content = { Text(stringResource(R.string.auto_repeat_exclude_title)) },
                        supportingContent = {
                            Text(
                                if (excludeEntries.isEmpty()) {
                                    stringResource(R.string.auto_repeat_exclude_empty)
                                } else {
                                    stringResource(
                                        R.string.auto_repeat_exclude_count,
                                        excludeEntries.size,
                                    )
                                }
                            )
                        },
                    )

                    BaseItemContainer {
                        IntNumberPickerWidget(
                            title = stringResource(R.string.auto_repeat_dedup_title),
                            description = stringResource(R.string.auto_repeat_dedup_description),
                            value = dedupMinutes,
                            startInt = AUTO_REPEAT_MIN_DEDUP_MINUTES,
                            endInt = AUTO_REPEAT_MAX_DEDUP_MINUTES,
                            stepSize = 1,
                            valueSuffix = stringResource(R.string.auto_repeat_dedup_suffix),
                            onValueChange = { value ->
                                dedupMinutes = value
                                AutoRepeat.dedupWindowMinutes = value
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

/** 聊天菜单长按入口: 只调整当前群的自动复读, 不进完整设置。 */
fun showAutoRepeatGroupDialog(context: Context, talker: String) {
    if (!talker.isGroupChatWxId) {
        showAutoRepeatDialog(context)
        return
    }

    showComposeDialog(context) {
        var enabled by remember { mutableStateOf(AutoRepeat.isEnabled) }
        var groupEnabled by remember { mutableStateOf(AutoRepeat.isGroupEnabled(talker)) }
        // 「生效会话」选了具体聊天时, 本群可能不在其中; 这种情况下也是实际关闭的。
        var inScope by remember {
            mutableStateOf(AutoRepeat.targets.isEmpty() || talker in AutoRepeat.targets)
        }

        AlertDialogContent(
            modifier = Modifier.fillMaxWidth(),
            title = { Text(stringResource(R.string.auto_repeat_group_switch_title)) },
            text = {
                DefaultColumn {
                    BaseItemContainer {
                        SwitchWidget(
                            title = stringResource(R.string.feature_auto_repeat_name),
                            description = stringResource(R.string.feature_auto_repeat_description),
                            checked = enabled,
                            onCheckedChange = {
                                enabled = it
                                AutoRepeat.applyToggle(it)
                            },
                        )
                    }
                    BaseItemContainer {
                        SwitchWidget(
                            title = stringResource(R.string.auto_repeat_group_switch_title),
                            description = stringResource(R.string.auto_repeat_group_switch_description),
                            checked = enabled && groupEnabled && inScope,
                            onCheckedChange = { checked ->
                                groupEnabled = checked
                                AutoRepeat.setGroupEnabled(talker, checked)
                                if (checked) {
                                    // 显示开启就必须真的生效: 补进生效会话并打开总开关。
                                    AutoRepeat.addToGroup(talker)
                                    inScope = true
                                    if (!enabled) {
                                        enabled = true
                                        AutoRepeat.applyToggle(true)
                                    }
                                }
                            },
                        )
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

/** 「不复读关键词」管理: 每条可以单独在「包含」和「完全匹配」之间切换。 */
@Composable
private fun ExcludeKeywordDialog(
    entries: List<AutoRepeat.ExcludeKeyword>,
    onChange: (List<AutoRepeat.ExcludeKeyword>) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }

    fun addDraft() {
        val text = draft.trim()
        if (text.isEmpty()) return
        if (entries.any { it.text == text }) {
            draft = ""
            return
        }
        onChange(entries + AutoRepeat.ExcludeKeyword(text, exact = false))
        draft = ""
    }

    AlertDialogContent(
        title = { Text(stringResource(R.string.auto_repeat_exclude_title)) },
        text = {
            DefaultColumn {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text(stringResource(R.string.auto_repeat_exclude_hint)) },
                        singleLine = true,
                    )
                    TextButton(onClick = { addDraft() }) {
                        Text(stringResource(R.string.auto_repeat_exclude_add))
                    }
                }
                if (entries.isEmpty()) {
                    Text(stringResource(R.string.auto_repeat_exclude_empty))
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(entries, key = { it.text }) { entry ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(entry.text, modifier = Modifier.weight(1f))
                                // 两个选项都摆出来, 高亮的那个才是当前生效的模式。
                                listOf(false, true).forEach { exact ->
                                    FilterChip(
                                        selected = entry.exact == exact,
                                        onClick = {
                                            onChange(
                                                entries.map {
                                                    if (it.text == entry.text) {
                                                        it.copy(exact = exact)
                                                    } else {
                                                        it
                                                    }
                                                }
                                            )
                                        },
                                        label = {
                                            Text(
                                                stringResource(
                                                    if (exact) R.string.auto_repeat_exclude_mode_exact
                                                    else R.string.auto_repeat_exclude_mode_contains
                                                )
                                            )
                                        },
                                    )
                                }
                                TextButton(onClick = { onChange(entries.filterNot { it.text == entry.text }) }) {
                                    Text(stringResource(R.string.auto_repeat_exclude_delete))
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_close)) }
        },
    )
}
