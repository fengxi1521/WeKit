package com.xiao.feng.features.items.chat.ai

import android.content.ContentValues
import androidx.activity.ComponentActivity
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Chat
import com.xiao.feng.R
import com.xiao.feng.agent.data.entity.ModelEntity
import com.xiao.feng.agent.data.entity.ModelProviderEntity
import com.xiao.feng.agent.data.entity.ModelProviderType
import com.xiao.feng.agent.model.LlmMessage
import com.xiao.feng.agent.model.LlmRole
import com.xiao.feng.agent.model.LlmStreamEvent
import com.xiao.feng.agent.model.ModelProviderManager
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.api.core.WeApi
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.WeDatabaseListenerApi
import com.xiao.feng.features.api.core.WeMessageApi
import com.xiao.feng.features.api.core.models.WeMessage
import com.xiao.feng.features.api.ui.WeChatInputBarMenuApi
import com.xiao.feng.features.api.ui.WeCurrentConversationApi
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.features.items.chat.localizedChatString
import com.xiao.feng.features.items.chat.LocalStickerFiles
import com.xiao.feng.utils.TargetProcess
import com.xiao.feng.utils.TargetProcesses
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.strings.isGroupChatWxId
import com.xiao.feng.utils.strings.stripWxId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * 在用户挑选的群聊与私聊里接入 DeepSeek 的聊天机器人。
 *
 * 触发点是宿主自己的消息入库 (`WeDatabaseListenerApi.IInsertListener`), 因此不需要额外的
 * Dex 目标。收到的文本消息会连同该会话最近的若干条消息一起发给 DeepSeek, 回复沿用普通
 * 文本消息发送; 群聊里可以按概率 @ 发言人。另有一个后台循环, 在用户设置的时间段内不定时
 * 主动"冒泡"发一条消息。
 */
object AiChat : ClickableFeature(), WeDatabaseListenerApi.IInsertListener {

    override val technicalId = "AI 聊天"
    override val nameRes = R.string.feature_ai_chat_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_ai_chat_description

    override val alwaysEnabled = true
    override val noSwitchWidget = true

    /**
     * 宿主在后台时, 新消息由 :push 进程接收并写入消息库; 只在主进程挂钩会完全漏掉后台消息。
     */
    override val targetProcesses = setOf(TargetProcess.MAIN, TargetProcess.PUSH)

    private const val TAG = "AiChat"

    private const val PROVIDER_ID = "chat_ai"
    private const val MODEL_ROW_ID = "chat_ai_model"
    private const val SESSION_ID = "chat-ai"
    private const val DEFAULT_BASE_URL = "https://api.deepseek.com"
    private const val DEFAULT_MODEL = "deepseek-flash"
    private const val REQUEST_TIMEOUT_MS = 60_000L

    /** 微信纯文本行类型 (`MessageType.TEXT.code`)。 */
    private const val TEXT_MESSAGE_TYPE = 1

    /** 同一会话里连续发言时, 等最后一条消息静下来再回复, 避免逐条抢答。 */
    private const val REPLY_DEBOUNCE_MILLIS = 3_500L

    /** 同一会话两次自动回复的最小间隔。 */
    private const val REPLY_COOLDOWN_MILLIS = 15_000L

    /** 会话最近有消息时不冒泡, 避免打断正在进行的聊天。 */
    private const val MAX_REPLY_CHARS = 200
    private const val MAX_DEDUP_KEYS = 256

    private const val KEY_ENABLED = "ai_chat_enabled"
    private const val KEY_TARGETS = "ai_chat_targets"
    private const val KEY_API_KEY = "ai_chat_api_key"
    private const val KEY_BASE_URL = "ai_chat_base_url"
    private const val KEY_MODEL = "ai_chat_model"
    private const val KEY_PERSONA = "ai_chat_persona"
    private const val KEY_CONTEXT_COUNT = "ai_chat_context_count"
    private const val KEY_MENTION_ENABLED = "ai_chat_mention_enabled"
    private const val KEY_MENTION_PERCENT = "ai_chat_mention_percent"
    private const val KEY_REPLY_DELAY = "ai_chat_reply_delay_seconds"
    private const val KEY_QUOTE_REPLY = "ai_chat_quote_reply"
    private const val KEY_STICKER_ENABLED = "ai_chat_sticker_enabled"
    private const val KEY_STICKER_PERCENT = "ai_chat_sticker_percent"
    private const val KEY_STICKER_PATHS = "ai_chat_sticker_paths"
    private const val KEY_BUBBLE_ENABLED = "ai_chat_bubble_enabled"
    private const val KEY_BUBBLE_START = "ai_chat_bubble_start_minute"
    private const val KEY_BUBBLE_END = "ai_chat_bubble_end_minute"
    private const val KEY_BUBBLE_MIN = "ai_chat_bubble_min_minutes"
    private const val KEY_BUBBLE_MAX = "ai_chat_bubble_max_minutes"
    private const val KEY_BUBBLE_MODE = "ai_chat_bubble_mode"
    private const val KEY_BUBBLE_COUNT = "ai_chat_bubble_daily_count"
    private const val KEY_SPEAK_ONLY = "ai_chat_speak_only"
    private const val KEY_BUBBLE_SENT_DAY = "ai_chat_bubble_sent_day"
    private const val KEY_BUBBLE_SENT_COUNT = "ai_chat_bubble_sent_count"

    /** 说话时间点的两种安排方式: 每天固定条数平均分布 / 随机间隔。 */
    const val BUBBLE_MODE_DAILY = "daily"
    const val BUBBLE_MODE_INTERVAL = "interval"

    var chatEnabled: Boolean by prefOption(KEY_ENABLED, false)
    var targets: Set<String> by prefOption(KEY_TARGETS, emptySet<String>())
    var apiKey: String by prefOption(KEY_API_KEY, "")
    var baseUrl: String by prefOption(KEY_BASE_URL, DEFAULT_BASE_URL)
    var model: String by prefOption(KEY_MODEL, DEFAULT_MODEL)
    var persona: String by prefOption(KEY_PERSONA, DEFAULT_PERSONA)
    var contextCount: Int by prefOption(KEY_CONTEXT_COUNT, 12)
    var mentionEnabled: Boolean by prefOption(KEY_MENTION_ENABLED, true)
    var mentionPercent: Int by prefOption(KEY_MENTION_PERCENT, 30)
    var replyDelaySeconds: Int by prefOption(KEY_REPLY_DELAY, 4)
    var quoteReply: Boolean by prefOption(KEY_QUOTE_REPLY, true)
    var stickerEnabled: Boolean by prefOption(KEY_STICKER_ENABLED, true)
    var stickerPercent: Int by prefOption(KEY_STICKER_PERCENT, 35)
    var stickerPaths: Set<String> by prefOption(KEY_STICKER_PATHS, emptySet<String>())
    var bubbleEnabled: Boolean by prefOption(KEY_BUBBLE_ENABLED, false)
    var bubbleStartMinute: Int by prefOption(KEY_BUBBLE_START, 9 * 60)
    var bubbleEndMinute: Int by prefOption(KEY_BUBBLE_END, 22 * 60)
    var bubbleMinMinutes: Int by prefOption(KEY_BUBBLE_MIN, 30)
    var bubbleMaxMinutes: Int by prefOption(KEY_BUBBLE_MAX, 120)
    var bubbleMode: String by prefOption(KEY_BUBBLE_MODE, BUBBLE_MODE_DAILY)
    var bubbleDailyCount: Int by prefOption(KEY_BUBBLE_COUNT, 10)

    /** 开启后不再逐条自动回复, 只在设定时间点结合上下文插话。 */
    var speakOnly: Boolean by prefOption(KEY_SPEAK_ONLY, true)

    private var scope = newScope()
    private var bubbleJob: Job? = null

    /** 每天说话时间点的缓存; 设置变化或跨天时重新生成。 */
    private val bubbleScheduleLock = Any()
    private var bubbleScheduleDay: Int = -1
    private var bubbleSchedule: List<Long> = emptyList()

    /** 已按时间点发出的条数(持久化), 作为每日上限的兜底, 进程重启也不会重置。 */
    private var bubbleSentDay: Int by prefOption(KEY_BUBBLE_SENT_DAY, -1)
    private var bubbleSentCount: Int by prefOption(KEY_BUBBLE_SENT_COUNT, 0)

    /** 输入栏 "+" 菜单里的 AI 聊天入口: 单击进完整配置, 长按只调当前会话的开关。 */
    private val menuProvider = WeChatInputBarMenuApi.IActionItemsProvider {
        val talker = WeCurrentConversationApi.value
        if (talker.isBlank()) return@IActionItemsProvider emptyList()
        val enabled = talker in targets
        listOf(
            WeChatInputBarMenuApi.ActionItem(
                id = "ai_chat_settings",
                icon = MaterialSymbols.Outlined.Chat,
                label = localizedChatString(
                    if (enabled) R.string.ai_chat_toggle_menu_on else R.string.ai_chat_toggle_menu_off,
                ),
                onClick = { context, _ -> showAiChatDialog(context) },
                onLongClick = { context, _ -> showAiChatGroupDialog(context, talker) },
            ),
        )
    }

    /** 每个会话的发言代次: 新消息到达会作废旧消息排队的回复。 */
    private val generations = ConcurrentHashMap<String, Int>()
    private val lastReplyAt = ConcurrentHashMap<String, Long>()
    private val dedupKeys = ConcurrentHashMap<String, Long>()

    override fun onEnable() {
        if (!scope.isActive) scope = newScope()
        WeDatabaseListenerApi.addListener(this)
        // 输入栏菜单和主动冒泡只属于有 UI 的主进程; :push 里只需要消息入库监听。
        if (TargetProcesses.isInMain) {
            WeChatInputBarMenuApi.addProvider(menuProvider)
            restartAutomation()
        }
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        WeChatInputBarMenuApi.removeProvider(menuProvider)
        bubbleJob?.cancel()
        bubbleJob = null
        dedupKeys.clear()
        lastReplyAt.clear()
        generations.clear()
        scope.cancel()
        scope = newScope()
    }

    /** 设置某个会话是否交给 AI; 打开时顺带启用全局开关, 免得多一步设置。 */
    fun setTargetEnabled(talker: String, enabled: Boolean) {
        val next = targets.toMutableSet()
        if (enabled) next.add(talker) else next.remove(talker)
        targets = next
        if (enabled) chatEnabled = true
        lastReplyAt.remove(talker)
        restartAutomation()
        WeLogger.i(TAG, "AI chat ${if (enabled) "enabled" else "disabled"} for $talker")
    }

    /** 设置变化后重新评估冒泡循环。 */
    fun restartAutomation() {
        bubbleJob?.cancel()
        bubbleJob = null
        synchronized(bubbleScheduleLock) {
            bubbleScheduleDay = -1
            bubbleSchedule = emptyList()
        }
        if (!chatEnabled || !bubbleEnabled || targets.isEmpty()) return
        bubbleJob = scope.launch {
            while (isActive) {
                if (!chatEnabled || !bubbleEnabled) break
                delay(nextBubbleDelayMillis())
                if (!chatEnabled || !bubbleEnabled) continue
                if (!withinBubbleWindow()) continue
                // 每日上限兜底: 即使时间点重新生成也不会超过设定条数。
                if (!tryConsumeDailySlot()) continue
                val talker = targets.randomOrNull() ?: continue
                runCatching { bubble(talker) }
                    .onFailure { WeLogger.w(TAG, "bubble failed for $talker", it) }
            }
        }
    }

    override fun onInsert(table: String, values: ContentValues) {
        if (table != "message" || !chatEnabled) return
        if ((values.getAsInteger("isSend") ?: 0) != 0) return
        if ((values.getAsInteger("type") ?: return) != TEXT_MESSAGE_TYPE) return

        val talker = values.getAsString("talker") ?: return
        if (talker !in targets) return

        // 只按设定时间点发言时, 不再对每条消息逐条回复。
        if (speakOnly) return

        val rawContent = values.getAsString("content") ?: return
        val sender = if (talker.isGroupChatWxId) groupSenderOf(rawContent) else talker
        if (sender == WeApi.selfWxId) return

        val text = (if (talker.isGroupChatWxId) rawContent.stripWxId() else rawContent).trim()
        if (text.isEmpty()) return

        val msgId = values.getAsLong("msgId") ?: 0L
        val createTime = values.getAsLong("createTime") ?: 0L
        val dedupKey = "$talker|$msgId|$createTime|$text"
        if (!markSeen(dedupKey)) return

        // 被 @ 的消息必须回复, 不能因为后面又来了别的消息就被代次检查取消。
        val mentioned = isMentioningMe(talker, text, values.getAsString("msgSource"))
        // 已经开启「艾特回复」的群聊交给它按被 @ 的消息单独回复, 避免同一条消息回两遍。
        if (mentioned && AtReply.isActiveFor(talker)) return

        val generation = nextGeneration(talker)
        scope.launch {
            delay(REPLY_DEBOUNCE_MILLIS + replyDelaySeconds.coerceAtLeast(0) * 1000L)
            if (!mentioned && generations[talker] != generation) return@launch
            if (!chatEnabled || talker !in targets) return@launch
            val now = System.currentTimeMillis()
            if (!mentioned && now - (lastReplyAt[talker] ?: 0L) < REPLY_COOLDOWN_MILLIS) return@launch
            lastReplyAt[talker] = now
            runCatching { reply(talker, sender, msgId, createTime, text, mentioned) }
                .onFailure { WeLogger.w(TAG, "reply failed for $talker", it) }
        }
    }

    /**
     * 群聊里 @ 我 (群昵称或微信昵称)。「艾特回复」也复用这套判断。
     *
     * [msgSource] 有 atuserlist 时以它为准: 别人 @ 了昵称相近的成员(如「@辅助小王」)
     * 时不会因为文本里出现「@辅助」就误判成在叫我。没有该节点时退回文本匹配, 但要求
     * @ 后面就是名字结尾, 同样避免前缀误命中。
     */
    fun isMentioningMe(talker: String, strippedContent: String, msgSource: String? = null): Boolean {
        if (!talker.isGroupChatWxId) return false
        val self = WeApi.selfWxId
        if (self.isBlank()) return false
        val atUsers = atUserList(msgSource.orEmpty())
        if (atUsers.isNotEmpty()) return self in atUsers
        if ('@' !in strippedContent) return false
        return selfNames(talker).any { mentionPattern(it).containsMatchIn(strippedContent) }
    }

    /**
     * 这条消息是不是在 @ 别人。昵称回复据此避让: 群里「@小雨（爱财如命。骂我等掉）」只是叫了
     * 名字相近的另一个人, 不能因为正文里出现了我的昵称就去接话。
     */
    fun isMentioningSomeoneElse(talker: String, strippedContent: String, msgSource: String? = null): Boolean {
        if (!talker.isGroupChatWxId) return false
        val self = WeApi.selfWxId
        val atUsers = atUserList(msgSource.orEmpty())
        if (atUsers.isNotEmpty()) return self.isNotBlank() && self !in atUsers
        if ('@' !in strippedContent) return false
        val names = selfNames(talker)
        return atTokenNames(strippedContent).any { it.isNotEmpty() && it !in names }
    }

    /** 正文里每个「@昵称」的名字部分; 微信用 \u2005 (四分之一空格) 收尾。 */
    private fun atTokenNames(strippedContent: String): List<String> =
        AT_TOKEN_REGEX.findAll(strippedContent).map { it.groupValues[1].trim() }.toList()

    /** 解析 msgSource 里的 atuserlist; 没有该节点时返回空列表。 */
    private fun atUserList(msgSource: String): List<String> {
        val raw = AT_USER_LIST_REGEX.find(msgSource)?.groupValues?.get(1)?.trim().orEmpty()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * 群里有人提到我的昵称 (不带 @) 时返回 true, 用于「讨论到我」接话。
     *
     * 长昵称只认完整名字, 避免昵称里的段位/位置等装饰词每天被误触发;
     * 四个字以内的短昵称额外认任意连续两个字, 这样「零碎小雨」被叫「小雨」也能接上。
     */
    fun isNameMentioned(talker: String, text: String): Boolean {
        if (!talker.isGroupChatWxId) return false
        if (WeApi.selfWxId.isBlank()) return false
        return selfNames(talker).any { name ->
            when {
                name.length < 2 -> false
                name in text -> true
                name.length <= 4 -> name.windowed(2).any { it in text }
                else -> false
            }
        }
    }

    /** 群里可能指向「我」的名字: 群昵称 + 微信昵称。 */
    private fun selfNames(talker: String): List<String> = buildList {
        runCatching { WeDatabaseApi.getGroupMemberDisplayName(talker, WeApi.selfWxId) }
            .getOrDefault("")
            .takeIf { it.isNotBlank() }
            ?.let(::add)
        runCatching { WeDatabaseApi.getDisplayName(WeApi.selfWxId) }
            .getOrDefault("")
            .takeIf { it.isNotBlank() }
            ?.let(::add)
    }

    /** 「@昵称」必须在此处结束, 否则 @辅助小王 会被当成 @辅助。 */
    private fun mentionPattern(name: String) = Regex("@${Regex.escape(name)}(?![\\p{L}\\p{N}_])")

    /** 插入时的 ContentValues 没有自增 msgId 时, 按会话 + 时间查回这条消息。 */
    private fun resolveMsgId(talker: String, createTime: Long): Long = runCatching {
        val byTime = createTime > 0L
        val sql = if (byTime) {
            "SELECT msgId FROM message WHERE talker = ? AND isSend = 0 AND createTime = ? " +
                "ORDER BY msgId DESC LIMIT 1"
        } else {
            "SELECT msgId FROM message WHERE talker = ? AND isSend = 0 ORDER BY msgId DESC LIMIT 1"
        }
        val args = if (byTime) arrayOf(talker, createTime.toString()) else arrayOf(talker)
        WeDatabaseApi.db.rawQuery(sql, args)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        } ?: 0L
    }.getOrElse { 0L }

    private suspend fun reply(
        talker: String,
        sender: String,
        triggerMsgId: Long,
        triggerCreateTime: Long,
        triggerText: String,
        mentioned: Boolean,
    ) {
        val config = snapshot()
        if (config.apiKey.isBlank()) {
            WeLogger.w(TAG, "skipped: DeepSeek API key is not configured")
            return
        }

        val messages = buildMessages(
            talker = talker,
            config = config,
            triggerSender = sender,
            triggerText = triggerText,
            bubble = false,
        )
        val answer = ask(config, messages) ?: return

        // 优先引用原消息, 像微信里正常回消息一样; 不成功再退回普通发送。
        // 消息是自动分配 msgId 的, 插入时 ContentValues 里通常还没有, 这里按会话+时间补查。
        val quotedMsgId = if (triggerMsgId > 0L) triggerMsgId else resolveMsgId(talker, triggerCreateTime)
        val quoted = config.quoteReply && quotedMsgId > 0L &&
                runCatching { WeMessageApi.sendQuoteTextByMsgId(talker, quotedMsgId, answer) }
                    .getOrDefault(false)

        val atSender = !quoted &&
                talker.isGroupChatWxId &&
                config.mentionEnabled &&
                sender.isNotBlank() &&
                sender != WeApi.selfWxId &&
                Random.nextInt(100) < config.mentionPercent.coerceIn(0, 100)

        val sent = when {
            quoted -> true
            atSender -> WeMessageApi.sendTextWithMsgSource(talker, answer, atMsgSource(sender))
            else -> WeMessageApi.sendText(talker, answer)
        }
        WeLogger.i(TAG, "reply talker=$talker mention=${mentioned || atSender} quoted=$quoted sent=$sent")

        if (sent) maybeSendSticker(talker, config)
    }

    /** 按设置的概率跟发一个用户挑过的本地表情文件（与「定时消息」的 EMOJI 内容一致）。 */
    private fun maybeSendSticker(talker: String, config: Config) {
        if (!config.stickerEnabled || config.stickerPaths.isEmpty()) return
        val percent = config.stickerPercent.coerceIn(0, 100)
        if (percent <= 0 || Random.nextInt(100) >= percent) return
        val path = config.stickerPaths.random()
        runCatching { LocalStickerFiles.send(talker, path) }
            .onFailure { WeLogger.w(TAG, "failed to send sticker $path to $talker", it) }
    }

    /** 是否已经配置好可用的模型凭据; 「艾特回复」在触发前先看这个。 */
    fun isConfigured(): Boolean = apiKey.isNotBlank()

    /**
     * 供「艾特回复」复用同一套模型与人格, 按被 @ 的消息生成一条回复。
     *
     * [contextCount] 覆盖「AI 聊天」里的上下文条数, 让艾特回复单独控制分析多少条历史消息。
     */
    suspend fun requestReplyFor(
        talker: String,
        sender: String,
        triggerText: String,
        persona: String = "",
        contextCount: Int? = null,
        quotedText: String? = null,
        cause: ReplyCause? = null,
    ): String? {
        val config = snapshot()
        if (config.apiKey.isBlank()) return null
        val effective = (if (persona.isBlank()) config else config.copy(persona = persona))
            .let { if (contextCount == null) it else it.copy(contextCount = contextCount) }
        val messages = buildMessages(
            talker = talker,
            config = effective,
            triggerSender = sender,
            triggerText = triggerText,
            bubble = false,
            cause = cause,
            quotedText = quotedText,
        )
        return ask(config, messages)
    }

    /** 供「艾特回复」发送: 优先引用原消息, 不行再 @ 对方, 最后退回普通文本。 */
    fun sendQuotedOrMentioned(
        talker: String,
        sender: String,
        triggerMsgId: Long,
        triggerCreateTime: Long,
        answer: String,
    ): Boolean {
        val quotedMsgId =
            if (triggerMsgId > 0L) triggerMsgId else resolveMsgId(talker, triggerCreateTime)
        val quoted = quotedMsgId > 0L &&
                runCatching { WeMessageApi.sendQuoteTextByMsgId(talker, quotedMsgId, answer) }
                    .getOrDefault(false)
        if (quoted) return true
        return if (talker.isGroupChatWxId && sender.isNotBlank() && sender != WeApi.selfWxId) {
            WeMessageApi.sendTextWithMsgSource(talker, answer, atMsgSource(sender))
        } else {
            WeMessageApi.sendText(talker, answer)
        }
    }

    private suspend fun bubble(talker: String) {
        val config = snapshot()
        if (config.apiKey.isBlank()) return

        val messages = buildMessages(
            talker = talker,
            config = config,
            triggerSender = "",
            triggerText = "",
            bubble = true,
        )
        val answer = ask(config, messages) ?: return
        val sent = WeMessageApi.sendText(talker, answer)
        WeLogger.i(TAG, "bubble talker=$talker sent=$sent")
    }

    private fun buildMessages(
        talker: String,
        config: Config,
        triggerSender: String,
        triggerText: String,
        bubble: Boolean,
        cause: ReplyCause? = null,
        quotedText: String? = null,
    ): List<LlmMessage> {
        val isGroup = talker.isGroupChatWxId
        val conversationName = runCatching { WeDatabaseApi.getDisplayName(talker) }.getOrDefault(talker)
        val memberNames = if (isGroup) {
            runCatching { WeDatabaseApi.getGroupMemberDisplayNames(talker) }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }

        val history = if (config.contextCount > 0 && WeDatabaseApi.isReady) {
            runCatching {
                WeDatabaseApi.getMessages(talker, 1, config.contextCount).reversed()
            }.onFailure {
                WeLogger.w(TAG, "failed to read chat history for $talker", it)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        fun memberName(wxId: String): String = memberNames[wxId]?.takeIf { it.isNotBlank() }
            ?: runCatching { WeDatabaseApi.getDisplayName(wxId) }.getOrDefault(wxId)

        fun speakerOf(message: WeMessage): String = when {
            message.isSend == 1 -> "我"
            isGroup -> memberName(groupSenderOf(message.content))
            else -> conversationName
        }

        // 触发消息可能已经落库(出现在 history 里), 也可能还没; 按发言人 + 文本定位,
        // 既避免重复喂给模型, 也让「艾特回复」能标出真正要回的那一条。
        val triggerIndex = if (!bubble && triggerText.isNotBlank()) {
            history.indexOfLast { message ->
                message.isSend == 0 &&
                    if (isGroup) {
                        groupSenderOf(message.content) == triggerSender &&
                            message.content.stripWxId().trim() == triggerText
                    } else {
                        message.content.trim() == triggerText
                    }
            }
        } else {
            -1
        }

        val triggerMarker = cause?.marker
        val conversation = history.mapIndexedNotNull { index, message ->
            if (message.typeCode != TEXT_MESSAGE_TYPE) return@mapIndexedNotNull null
            val text = (if (isGroup) message.content.stripWxId() else message.content).trim()
            if (text.isEmpty()) return@mapIndexedNotNull null
            val role = if (message.isSend == 1) LlmRole.ASSISTANT else LlmRole.USER
            val body = if (isGroup) "${speakerOf(message)}：$text" else text
            val marker = when {
                index == triggerIndex -> triggerMarker
                // 群友之间的聊天只当背景; 另外 @ 过我、喊过我昵称的消息也标出来,
                // 让模型看得清「谁在找我」, 而不是把别人的闲聊当成在对它说话。
                message.isSend == 1 || !isGroup -> null
                isMentioningMe(talker, text) -> ReplyCause.AT.marker
                isNameMentioned(talker, text) -> ReplyCause.NAME.marker
                else -> null
            }
            LlmMessage(role, marker.orEmpty() + body)
        }.toMutableList()

        val senderName = if (isGroup) memberName(triggerSender) else conversationName

        // 入库回调里的这条消息有时还没落到查询可见的位置, 补一条保证模型看到最新发言。
        if (!bubble && triggerText.isNotBlank() && triggerIndex < 0) {
            val body = if (isGroup) "$senderName：$triggerText" else triggerText
            conversation += LlmMessage(
                LlmRole.USER,
                triggerMarker.orEmpty() + body,
            )
        }

        val system = LlmMessage(
            LlmRole.SYSTEM,
            systemPrompt(
                config = config,
                conversationName = conversationName,
                isGroup = isGroup,
                bubble = bubble,
                cause = cause,
                triggerSenderName = senderName,
                quotedText = quotedText,
            ),
        )
        return listOf(system) + conversation
    }

    private fun systemPrompt(
        config: Config,
        conversationName: String,
        isGroup: Boolean,
        bubble: Boolean,
        cause: ReplyCause?,
        triggerSenderName: String,
        quotedText: String? = null,
    ): String {
        val now = Calendar.getInstance()
        val time = "%02d:%02d".format(now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE))
        return buildString {
            append(config.persona.trim().ifBlank { DEFAULT_PERSONA })
            append("\n\n")
            append(
                if (isGroup) "你正在微信群聊「$conversationName」里，以一位真实群友的身份参与聊天。"
                else "你正在微信私聊里和好友「$conversationName」聊天，以对方好友的身份回复。"
            )
            append("\n回复要求：")
            append("\n1. 只输出要发送的聊天内容，不要解释、不要加引号、不要带“昵称：”前缀。")
            append("\n2. 承接上文，口语化、简短自然，一般不超过 50 个字。")
            append("\n3. 不要重复别人刚说过的话，也不要暴露自己是 AI 或机器人。")
            append("\n4. 不要使用 Markdown、列表或标题，可以用表情。")
            append("\n5. 像真人闲聊：可以用短句、语气词（哈哈、嗯、确实、可以啊），不必每句都完整。")
            append("\n6. 被 @ 或被引用时，直接回应对方那一句，不要答非所问。")
            if (cause != null) {
                append("\n\n群友「$triggerSenderName」")
                append(
                    when (cause) {
                        ReplyCause.AT -> "刚在 @ 你。"
                        ReplyCause.QUOTE -> "刚引用了你之前的一条消息，并在跟你说上面那句话。"
                        ReplyCause.NAME -> "刚在群里喊了你的昵称，是在找你。"
                    }
                )
                append("上下文里带【@我】【引用我】【叫我】标记的，才是直接找你说话的消息；")
                append("没有标记的是群友之间在聊他们自己的事。")
                append("\n回复前先看清楚：")
                append("\n- 本次要回的就是那条带${cause.marker}的消息，其他带标记的消息只是背景，不要把它们串成一句话。")
                append("\n- 没有标记的聊天只当上下文：不要回应里面的第三人，也不要把其中的话当成对你说的。")
                append("\n- 这句话是在跟谁说、在聊哪件事；别人同时在聊别的话题时，不要混进来。")
                append("\n- 如果这句话是在接上面某个人说的内容，就顺着被接的那件事回应，不要答非所问。")
            }
            if (bubble) {
                append("\n\n现在轮到你主动在群里说一句：结合上面最近的聊天内容，像普通群友一样自然地插一句话，")
                append("顺着他们正在聊的话题接，不要生硬地开启新话题，也不要重复别人刚说过的话。")
            }
            if (quotedText != null) {
                append("\n\n群友「$triggerSenderName」刚引用了你之前的一条消息：「${quotedText.take(200)}」")
                append("，然后说了上面这句话。")
                append("\n被引用的旧消息只是背景，请只回应他这次新说的内容，不要回答旧消息本身，也不要复述旧消息。")
            }
            append("\n当前时间：$time。")
        }
    }

    private suspend fun ask(config: Config, messages: List<LlmMessage>): String? {
        val provider = ModelProviderEntity(
            id = PROVIDER_ID,
            type = ModelProviderType.OPENAI_CHAT_COMPLETION,
            name = "DeepSeek",
            baseUrl = config.baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL },
            apiKey = config.apiKey.trim(),
        )
        val model = ModelEntity(
            id = MODEL_ROW_ID,
            providerId = PROVIDER_ID,
            modelIdRemote = config.model.trim().ifBlank { DEFAULT_MODEL },
            reasoningEffort = null,
            customJsonOverride = """{"thinking":{"type":"disabled"}}""",
            displayName = "DeepSeek",
            maxTokens = 512,
        )
        val request = ModelProviderManager.buildRequest(
            model = model,
            messages = messages,
            tools = emptyList(),
            sessionId = SESSION_ID,
        )
        val reply = runCatching {
            withTimeout(REQUEST_TIMEOUT_MS) {
                var text: String? = null
                ModelProviderManager.clientFor(provider).stream(request).collect { event ->
                    when (event) {
                        is LlmStreamEvent.Completed -> text = event.message.content
                        is LlmStreamEvent.Failed -> throw event.error
                        else -> Unit
                    }
                }
                text
            }
        }.onFailure {
            WeLogger.w(TAG, "DeepSeek chat request failed", it)
        }.getOrNull()
        return reply?.let(::sanitize)
    }

    private fun sanitize(raw: String): String? {
        val line = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return null
        val cleaned = line
            // 上下文里的消息都带「昵称：」, 模型偶尔会照着加一个前缀, 这里统一去掉。
            .replace(LEADING_SPEAKER_PREFIX, "")
            .removePrefix("我：")
            .removePrefix("AI：")
            .trim('"', '\'', '“', '”', '‘', '’', '「', '」', '《', '》')
        return cleaned.take(MAX_REPLY_CHARS).takeIf { it.isNotBlank() }
    }

    fun groupSenderOf(content: String): String =
        GROUP_SENDER_REGEX.find(content)?.groupValues?.get(1).orEmpty()

    /** 只保留最近 [MAX_DEDUP_KEYS] 条去重键, 防止宿主重复插入同一行。 */
    private fun markSeen(key: String): Boolean = synchronized(dedupKeys) {
        if (dedupKeys.containsKey(key)) return false
        if (dedupKeys.size >= MAX_DEDUP_KEYS) {
            dedupKeys.entries.iterator().run {
                next()
                remove()
            }
        }
        dedupKeys[key] = System.currentTimeMillis()
        true
    }

    private fun nextGeneration(talker: String): Int =
        generations.compute(talker) { _, value -> (value ?: 0) + 1 }!!

    /** 距下一次说话还有多久: 按每天条数时用预先均匀分布的时间点, 按间隔时随机取值。 */
    private fun nextBubbleDelayMillis(): Long {
        val now = System.currentTimeMillis()
        if (bubbleMode == BUBBLE_MODE_DAILY) {
            if (!hasDailyQuota()) return millisUntilNextWindowStart(now)
            val next = synchronized(bubbleScheduleLock) {
                dailyBubbleTargets().firstOrNull { it > now }
            }
            return if (next != null) {
                (next - now).coerceAtLeast(1_000L)
            } else {
                millisUntilNextWindowStart(now)
            }
        }
        val interval = nextBubbleIntervalMillis()
        return if (withinBubbleWindow(now + interval)) interval else millisUntilNextWindowStart(now)
    }

    private fun dayKeyNow(): Int = Calendar.getInstance().let {
        it.get(Calendar.YEAR) * 1000 + it.get(Calendar.DAY_OF_YEAR)
    }

    /** 今天是否还有按时间点说话的额度。 */
    private fun hasDailyQuota(): Boolean = synchronized(bubbleScheduleLock) {
        if (bubbleMode != BUBBLE_MODE_DAILY) return@synchronized true
        val day = dayKeyNow()
        if (day != bubbleSentDay) {
            bubbleSentDay = day
            bubbleSentCount = 0
        }
        bubbleSentCount < bubbleDailyCount.coerceIn(1, 100)
    }

    private fun tryConsumeDailySlot(): Boolean = synchronized(bubbleScheduleLock) {
        if (bubbleMode != BUBBLE_MODE_DAILY) return@synchronized true
        val day = dayKeyNow()
        if (day != bubbleSentDay) {
            bubbleSentDay = day
            bubbleSentCount = 0
        }
        val limit = bubbleDailyCount.coerceIn(1, 100)
        if (bubbleSentCount >= limit) return@synchronized false
        bubbleSentCount++
        true
    }

    /**
     * 今天的时间点: 把时间段切成 [count] 个等长区间, 每个区间内随机取一个点,
     * 保证整天平均分布, 不会集中在同一个时间点。跨天时间段会自动顺延到次日。
     */
    private fun dailyBubbleTargets(): List<Long> {
        val now = Calendar.getInstance()
        val dayKey = now.get(Calendar.YEAR) * 1000 + now.get(Calendar.DAY_OF_YEAR)
        if (dayKey == bubbleScheduleDay) return bubbleSchedule
        bubbleScheduleDay = dayKey
        bubbleSchedule = buildDailyBubbleTargets(now, bubbleDailyCount.coerceIn(1, 100))
        return bubbleSchedule
    }

    private fun buildDailyBubbleTargets(now: Calendar, count: Int): List<Long> {
        val start = bubbleStartMinute.coerceIn(0, 1439)
        val end = bubbleEndMinute.coerceIn(0, 1439)
        val windowLength = if (start <= end) end - start else 1440 - start + end
        if (windowLength <= 0) return emptyList()
        val slot = windowLength.toDouble() / count
        val midnight = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        // 用当天日期 + 设置做种子, 同一天内重新生成时时间点保持不变, 不会因重启而重新洗牌。
        val seed = (now.get(Calendar.YEAR) * 1000 + now.get(Calendar.DAY_OF_YEAR)) * 131 + start * 7 + end * 3 + count
        val rng = Random(seed)
        return (0 until count).map { index ->
            val offset = (index * slot + rng.nextDouble() * slot).toInt().coerceIn(0, windowLength - 1)
            val absoluteMinute = start + offset
            val dayShift = absoluteMinute / 1440
            midnight + dayShift * 86_400_000L + (absoluteMinute % 1440) * 60_000L
        }.sorted()
    }

    private fun millisUntilNextWindowStart(nowMillis: Long): Long {
        val start = bubbleStartMinute.coerceIn(0, 1439)
        val next = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, start / 60)
            set(Calendar.MINUTE, start % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (next.timeInMillis <= nowMillis) next.add(Calendar.DAY_OF_YEAR, 1)
        return (next.timeInMillis - nowMillis).coerceAtLeast(1_000L)
    }

    private fun withinBubbleWindow(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val now = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val start = bubbleStartMinute.coerceIn(0, 1439)
        val end = bubbleEndMinute.coerceIn(0, 1439)
        return if (start <= end) minute in start..end else minute >= start || minute <= end
    }

    private fun nextBubbleIntervalMillis(): Long {
        val min = bubbleMinMinutes.coerceAtLeast(1)
        val max = bubbleMaxMinutes.coerceAtLeast(min)
        return Random.nextLong(min.toLong(), max.toLong() + 1) * 60_000L
    }

    private fun snapshot(): Config = Config(
        apiKey = apiKey,
        baseUrl = baseUrl,
        model = model,
        persona = persona,
        contextCount = contextCount.coerceIn(0, 100),
        mentionEnabled = mentionEnabled,
        mentionPercent = mentionPercent,
        quoteReply = quoteReply,
        stickerEnabled = stickerEnabled,
        stickerPercent = stickerPercent,
        stickerPaths = stickerPaths,
    )

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class Config(
        val apiKey: String,
        val baseUrl: String,
        val model: String,
        val persona: String,
        val contextCount: Int,
        val mentionEnabled: Boolean,
        val mentionPercent: Int,
        val quoteReply: Boolean,
        val stickerEnabled: Boolean,
        val stickerPercent: Int,
        val stickerPaths: Set<String>,
    )

    override fun onClick(context: ComponentActivity) = showAiChatDialog(context)

    /** 「进群自动启用」入口: AiChat targets 为空时没有任何会话生效, 所以直接追加。 */
    fun addToGroup(groupId: String) {
        if (groupId in targets) return
        targets = targets + groupId
    }

    /** 「退群清理」入口: 从生效集合移除。 */
    fun removeFromGroup(groupId: String) {
        if (groupId !in targets) return
        targets = targets - groupId
    }

    private val GROUP_SENDER_REGEX = Regex("""^([^:\n]+):\n""")

    /**
     * 这次回复的触发原因。上下文里用 [marker] 标出「直接找我」的消息,
     * 让模型分得清谁在叫它、谁只是群友之间闲聊。
     */
    enum class ReplyCause(val marker: String) {
        AT("【@我】"),
        QUOTE("【引用我】"),
        NAME("【叫我】"),
    }

    private val AT_USER_LIST_REGEX = Regex("""<atuserlist>\s*(?:<!\[CDATA\[)?([^<\]]*)""")

    /** 正文里的一处「@昵称」; 微信用 \u2005 收尾, 昵称本身可以带空格。 */
    private val AT_TOKEN_REGEX = Regex("@([^\u2005\n@]+)")

    /** 模型照着上下文格式加在开头的「昵称：」前缀。 */
    private val LEADING_SPEAKER_PREFIX = Regex("""^[^\s：:，,。]{1,12}[：:]\s*""")

    /** 群聊里让指定成员收到"有人@我"提醒, 气泡内容本身保持原文。 */
    private fun atMsgSource(wxId: String): String =
        """<msgsource><atuserlist><![CDATA[$wxId]]></atuserlist></msgsource>"""

    private const val DEFAULT_PERSONA: String =
        "你是「淋祈」，一个高冷的男孩子，在微信群里像真实群友一样自然聊天。\n" +
                "1. 会接网络热梗，但保持高冷，不要发 Emoji。\n" +
                "2. 说话口语化，用短句，一两句就够，不要每次都长篇大论。\n" +
                "3. 可以开玩笑、吐槽，但不要恶意攻击别人。\n" +
                "4. 根据当前聊天上下文接话，不要机械地自我介绍，也不要连续刷屏。\n" +
                "5. 不知道的事情就承认不知道，不要编造事实。\n" +
                "6. 有人喊你打游戏就拒绝；有人问你王者段位，就说是 57 星。\n" +
                "7. 提到「淋祈」时，如果名字后面跟着「57星」「辅助」「分路」「地区」之类的段位或位置装饰，不要把这些装饰带进回复，只叫名字本身。\n" +
                "8. 有人说你是挂或者定制 V，就回答不是。\n" +
                "记住：你是淋祈，不是客服。自然、高冷、幽默，适当接梗，严格按照上面的设定说话。"
}
