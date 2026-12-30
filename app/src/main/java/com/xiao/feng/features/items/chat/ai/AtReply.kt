package com.xiao.feng.features.items.chat.ai

import android.content.ContentValues
import android.content.Context
import android.os.PowerManager
import androidx.activity.ComponentActivity
import com.xiao.feng.R
import com.xiao.feng.data.KvStore
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.api.core.WeApi
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.WeDatabaseListenerApi
import com.xiao.feng.features.api.core.WeMessageApi
import com.xiao.feng.features.api.core.models.MessageInfo
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.features.items.payment.RedPacketSettings
import com.xiao.feng.utils.HostInfo
import com.xiao.feng.utils.TargetProcess
import com.xiao.feng.utils.TargetProcesses
import com.xiao.feng.utils.WeLogger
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
import kotlinx.coroutines.runBlocking
import java.util.LinkedHashMap
import kotlin.random.Random

/** AI 接话的三种触发; 各自是独立功能, 共用「艾特回复」里的 API 和人设。 */
enum class ReplyTrigger { AT, QUOTE, NAME }

/**
 * 群聊里有人 @ 我 时, 用「AI 聊天」的模型配置按对方说的话回一条。
 *
 * 触发方式与 [AiChat] 相同, 都是宿主消息入库; 生效群聊和「定时消息」一样集中选择,
 * 空集合表示全部群聊。回复优先引用原消息, 引用失败则 @ 对方。
 */
object AtReply : ClickableFeature(), WeDatabaseListenerApi.IInsertListener {

    override val technicalId = "艾特回复"
    override val nameRes = R.string.feature_at_reply_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_at_reply_description

    /**
     * 宿主在后台时, 新消息由 :push 进程接收并写入消息库; 只在主进程挂钩会完全漏掉后台的 @。
     */
    override val targetProcesses = setOf(TargetProcess.MAIN, TargetProcess.PUSH)

    override val shouldEnableOnStartup: Boolean
        get() = isEnabled || alwaysEnabled || TargetProcesses.currentType == TargetProcess.PUSH

    private const val TAG = "AtReply"

    private const val KEY_TARGETS = "at_reply_targets"
    private const val KEY_DELAY = "at_reply_delay_seconds"
    private const val KEY_CONTEXT_COUNT = "at_reply_context_count"
    private const val KEY_PERSONA = "at_reply_persona"
    private const val KEY_AUTO_ADD_NEW_GROUPS = "at_reply_auto_add_new_groups"
    private const val KEY_EXCLUDED_TARGETS = "at_reply_excluded_targets"
    private const val KEY_KNOWN_GROUPS = "at_reply_known_groups"
    private const val KEY_KNOWN_GROUPS_BASELINE = "at_reply_known_groups_baseline_done"
    private const val KEY_QUOTE_SOURCE = "at_reply_quote_source"
    private const val KEY_QUOTE_PROBABILITY = "at_reply_quote_probability"
    private const val KEY_API_KEY = "at_reply_api_key"
    private const val KEY_REPLY_EVERY_N_ATS = "at_reply_every_n_ats"

    private const val TEXT_MESSAGE_TYPE = 1
    private const val QUOTE_MESSAGE_TYPE = 49
    private const val REPLY_DEBOUNCE_MILLIS = 1_500L
    private const val REPLY_WAKE_LOCK_TIMEOUT_MILLIS = 180_000L
    private const val MAX_DEDUP_KEYS = 256

    /** 生效群聊; 空集合表示全部群聊。 */
    var targets: Set<String> by prefOption(KEY_TARGETS, emptySet<String>())

    /** 全部群聊模式下被单独关闭的群; 只在 [targets] 为空时生效。 */
    var excludedTargets: Set<String> by prefOption(KEY_EXCLUDED_TARGETS, emptySet<String>())

    var replyDelaySeconds: Int by prefOption(KEY_DELAY, 2)

    /** 生成回复前一起发给模型的最近消息条数; 0 表示只看被 @ 的那一条。 */
    var contextCount: Int by prefOption(KEY_CONTEXT_COUNT, 20)

    /** 单独的人设提示词; 留空表示沿用「AI 聊天」里的人格设定。 */
    var persona: String by prefOption(KEY_PERSONA, "")

    /** 加入新的群聊时, 自动把它加进生效群聊列表。列表为空(全部群)时不生效。 */
    var autoAddNewGroups: Boolean by prefOption(KEY_AUTO_ADD_NEW_GROUPS, false)

    /** @ 回复是否引用对方消息。 */
    var quoteSource: Boolean by prefOption(KEY_QUOTE_SOURCE, true)

    /** @ 回复引用对方消息的概率 (0-100); 其余情况直接发送。 */
    var quoteProbability: Int by prefOption(KEY_QUOTE_PROBABILITY, 100)

    /** 艾特回复专用的 API Key; 为空时沿用「AI 聊天」里的配置。 */
    var apiKey: String by prefOption(KEY_API_KEY, "")

    /**
     * 合并阈值: 一次待回复队列里累计被 @ 达到这个次数时, 只回一条。
     * 没达到阈值则一条 @ 换一条回复, 所以 1~3 次各回各的, 4 次合并且只回 1 条。
     */
    var replyEveryNAts: Int by prefOption(KEY_REPLY_EVERY_N_ATS, 4)

    /** 等待中的 @ 批次: 定时器到期后一次性取走, 再决定逐条回还是合并成一条。 */
    private val pendingAtLock = Any()
    private val pendingAtBatches = HashMap<String, MutableList<PendingAtMessage>>()
    private val pendingAtJobs = HashMap<String, Job>()

    private class PendingAtMessage(
        val text: String,
        val sender: String,
        val msgId: Long,
        val createTime: Long,
    )

    /** 该群是否在抢到红包后的有效时间内。 */
    private fun grabbedRecently(talker: String): Boolean {
        val window = RedPacketSettings.aiReplyWindowMinutes.coerceIn(1, 60) * 60_000L
        return RedPacketGrabTracker.hasRecentGrab(talker, window)
    }

    /** 已经见过的群; 用于区分真正的「新群」与宿主对 rcontact 的更新。 */
    private var knownGroups: Set<String> by prefOption(KEY_KNOWN_GROUPS, emptySet<String>())

    private var knownGroupsBaselineDone: Boolean by prefOption(KEY_KNOWN_GROUPS_BASELINE, false)

    private var scope = newScope()
    private val dedupKeys = LinkedHashMap<String, Unit>(MAX_DEDUP_KEYS, 0.75f, true)

    override fun onClick(context: ComponentActivity) {
        showAtReplyDialog(context)
    }

    /** 该会话是否由「艾特回复」接管; AI 聊天据此避让, 避免一条消息回两遍。 */
    fun isActiveFor(talker: String): Boolean =
        replyEnabled() && hasCredentials() && isGroupEnabled(talker)

    /** 独立 API Key 优先; 留空时沿用「AI 聊天」的 Key。 */
    fun hasCredentials(): Boolean = apiKey.isNotBlank() || AiChat.isConfigured()

    /** 本群当前是否生效; 聊天菜单里的单群开关用它显示状态。 */
    fun isGroupEnabled(talker: String): Boolean =
        if (targets.isEmpty()) talker !in excludedTargets else talker in targets

    /** 聊天菜单长按: 只改本群的生效状态, 不影响其他群。 */
    fun setGroupEnabled(talker: String, enabled: Boolean) {
        if (!talker.isGroupChatWxId) return
        if (targets.isEmpty()) {
            excludedTargets = if (enabled) excludedTargets - talker else excludedTargets + talker
        } else {
            targets = if (enabled) targets + talker else targets - talker
        }
    }

    /** 「进群自动启用」入口: 复用聊天菜单长按的 per-group 生效语义。 */
    fun addToGroup(groupId: String) = setGroupEnabled(groupId, true)

    /** 「退群清理」入口: 从 targets / excludedTargets 同时移除该群。 */
    fun removeFromGroup(groupId: String) {
        if (targets.isNotEmpty() && groupId in targets) targets = targets - groupId
        if (groupId in excludedTargets) excludedTargets = excludedTargets - groupId
    }

    /** 把当前已有的群记为已知; 开启「新群自动加入」时调用, 避免把老群当成新群。 */
    fun markGroupsKnown(groupIds: Collection<String>) {
        if (groupIds.isEmpty()) return
        knownGroups = knownGroups + groupIds.filter { it.isGroupChatWxId }
    }

    /**
     * 首次运行时把宿主里已有的群全部记为已知。
     * 返回 false 表示当前进程无法完成基线 (非主进程或数据库未就绪), 调用方应跳过本次自动加入。
     */
    private fun ensureKnownGroupsBaseline(): Boolean {
        if (knownGroupsBaselineDone) return true
        if (!TargetProcesses.isInMain || !WeDatabaseApi.isReady) return false
        val groups = runCatching {
            runBlocking(Dispatchers.IO) { WeDatabaseApi.getGroups() }
        }.getOrElse {
            WeLogger.w(TAG, "failed to baseline known groups", it)
            return false
        }
        markGroupsKnown(groups.map { it.wxId })
        knownGroupsBaselineDone = true
        WeLogger.i(TAG, "known group baseline: ${knownGroups.size}")
        return true
    }

    /**
     * 开关的持久化值。:push 进程常驻, 每次消息都重新读取 (KvStore 自带 1 秒缓存),
     * 以便感知主进程里的开关变化。
     */
    private fun replyEnabled(): Boolean = KvStore.getBoolOrDef(technicalId, defaultEnabled)

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        scope.cancel()
        scope = newScope()
        synchronized(dedupKeys) { dedupKeys.clear() }
        synchronized(pendingAtLock) {
            pendingAtJobs.values.forEach { it.cancel() }
            pendingAtJobs.clear()
            pendingAtBatches.clear()
        }
    }

    override fun onInsert(table: String, values: ContentValues) {
        handleInsertFor(ReplyTrigger.AT, table, values)
    }

    /**
     * 艾特回复 / 引用回复 / 昵称回复共用的入库处理。
     * 每个触发只认自己的消息特征, 保证同一条消息最多被回复一次。
     */
    fun handleInsertFor(trigger: ReplyTrigger, table: String, values: ContentValues) {
        if (table == "rcontact") {
            if (trigger == ReplyTrigger.AT) handleNewContact(values)
            return
        }
        if (table != "message") return
        val earlyContent = values.getAsString("content").orEmpty()
        // 不同版本对引用消息的 type 标记不一致, 以正文里的 <refermsg> 为准。
        val looksQuote = earlyContent.contains("<refermsg") ||
            (values.getAsInteger("type") ?: 0) == QUOTE_MESSAGE_TYPE
        if (trigger == ReplyTrigger.QUOTE && looksQuote) {
            WeLogger.d(
                TAG,
                "quote insert seen enabled=${triggerEnabled(trigger)} " +
                    "talker=${values.getAsString("talker")} " +
                    "type=${values.getAsInteger("type")} refers=${earlyContent.contains("<refermsg")}",
            )
        }
        if (!triggerEnabled(trigger)) return
        if ((values.getAsInteger("isSend") ?: 0) != 0) return

        val type = values.getAsInteger("type") ?: return
        val talker = values.getAsString("talker") ?: return
        if (!talker.isGroupChatWxId) return
        if (!isGroupEnabled(talker)) {
            if (trigger == ReplyTrigger.QUOTE && looksQuote) {
                WeLogger.d(
                    TAG,
                    "quote ignored: group not enabled talker=$talker " +
                        "targets=${targets.size} excluded=${talker in excludedTargets}",
                )
            }
            return
        }

        val rawContent = values.getAsString("content") ?: return
        val sender = AiChat.groupSenderOf(rawContent)
        if (sender == WeApi.selfWxId) return
        // 文本消息必须能识别发送者; 引用消息的 content 里不一定带 "wxid:\n" 前缀, 允许为空。
        if (trigger != ReplyTrigger.QUOTE && sender.isBlank()) return

        val msgSource = values.getAsString("msgSource")
        // 引用消息里「被引用的旧内容」单独传给模型当背景, 触发文本只保留对方这次新说的话。
        var quotedSummary = ""
        val text = when (trigger) {
            ReplyTrigger.AT -> {
                if (type != TEXT_MESSAGE_TYPE) return
                val content = rawContent.stripWxId().trim()
                if (content.isEmpty()) return
                // 宿主自带的 atuserlist 才是真正被 @ 的名单, 能排除「别人 @ 了昵称相近的成员」。
                if (!AiChat.isMentioningMe(talker, content, msgSource)) return
                content
            }

            ReplyTrigger.NAME -> {
                if (type != TEXT_MESSAGE_TYPE) return
                val content = rawContent.stripWxId().trim()
                if (content.isEmpty()) return
                // 句子里带了「不接话关键词」(如「下小雨」) 就不接话。
                if (NameReply.isExcluded(content)) return
                // 已经 @ 我的消息交给「艾特回复」, 两个功能不抢同一条消息。
                if (AiChat.isMentioningMe(talker, content, msgSource)) return
                if (!NameReply.isNameMentioned(talker, content)) return
                if (NameReply.grabOnly && !grabbedRecently(talker)) return
                content
            }

            ReplyTrigger.QUOTE -> {
                if (!looksQuote) return
                // QuoteMessage 的字段是懒解析, 缺字段时会在 getter 里抛 NPE,
                // 因此一次性读完并整体兜住, 避免异常打断其他功能的入库监听。
                var chatusr = ""
                var fromusr = ""
                var title = ""
                var quoted = ""
                val parsed = runCatching {
                    val quote = MessageInfo.QuoteMessage(rawContent.stripWxId())
                    chatusr = quote.chatusr
                    fromusr = quote.fromusr
                    title = quote.title.trim()
                    quoted = quote.content.trim()
                }.isSuccess
                if (!parsed) {
                    WeLogger.w(TAG, "quote parse failed talker=$talker")
                    return
                }
                if (title.isEmpty()) return
                val self = WeApi.selfWxId
                WeLogger.i(
                    TAG,
                    "quote msg talker=$talker sender=$sender self=$self " +
                        "chatusr=$chatusr fromusr=$fromusr title=${title.take(40)}",
                )
                // 不同版本里 chatusr / fromusr 谁是「被引用消息的发送者」并不固定, 两个都认。
                if (chatusr != self && fromusr != self) return
                if (QuoteReply.grabOnly && !grabbedRecently(talker)) return
                // 被引用的 content 可能是整段 appmsg XML, 只取可读摘要, 不把 XML 塞给模型。
                quotedSummary = readableQuotedText(quoted)
                title
            }
        }
        if (text.isEmpty()) return
        if (!hasCredentials()) return

        val msgId = values.getAsLong("msgId") ?: 0L
        val createTime = values.getAsLong("createTime") ?: 0L
        val key = "$talker|$msgId|$createTime|$text"
        if (!markDedup(key)) return
        // @ 回复先入队, 等一个「回复延迟」再统一处理: 期间同一会话的新 @ 会并进同一批,
        // 这样密集 @ 才能按阈值合并成一条, 而不是每条各回一条。
        if (trigger == ReplyTrigger.AT) {
            enqueueAtReply(talker, PendingAtMessage(text, sender, msgId, createTime))
            return
        }

        val delaySeconds = when (trigger) {
            ReplyTrigger.AT -> replyDelaySeconds
            ReplyTrigger.QUOTE -> QuoteReply.replyDelaySeconds
            ReplyTrigger.NAME -> NameReply.replyDelaySeconds
        }
        val context = when (trigger) {
            ReplyTrigger.AT -> contextCount
            ReplyTrigger.QUOTE -> QuoteReply.contextCount
            ReplyTrigger.NAME -> NameReply.contextCount
        }
        val probability = when (trigger) {
            ReplyTrigger.AT -> if (quoteSource) quoteProbability else 0
            ReplyTrigger.QUOTE -> QuoteReply.quoteProbability
            ReplyTrigger.NAME -> NameReply.quoteProbability
        }

        scope.launch {
            // 熄屏后系统会很快让 CPU 休眠; 延迟 + 请求 + 发送可能横跨休眠点, 导致回复丢失。
            // 触发到发送完成期间持有短暂 wakelock, 抢红包是即时完成所以不受影响。
            val wakeLock = acquireReplyWakeLock()
            try {
                WeLogger.i(
                    TAG,
                    "reply task trigger=$trigger talker=$talker process=${TargetProcesses.currentType} " +
                        "delay=${delaySeconds}s",
                )
                delay(REPLY_DEBOUNCE_MILLIS + delaySeconds.coerceAtLeast(0) * 1000L)
                val answer = runCatching {
                    AiChat.requestReplyFor(
                        talker,
                        sender,
                        text,
                        persona,
                        context.coerceIn(0, 50),
                        quotedText = if (trigger == ReplyTrigger.QUOTE) {
                            quotedSummary.ifBlank { "（非文字内容）" }
                        } else {
                            null
                        },
                        apiKeyOverride = apiKey,
                    )
                }.onFailure {
                    WeLogger.w(TAG, "failed to generate reply for $talker", it)
                }.getOrNull() ?: return@launch

                val useQuote = sender.isNotBlank() &&
                    (probability >= 100 || (probability > 0 && Random.nextInt(100) < probability))
                val sent = if (useQuote) {
                    runCatching {
                        AiChat.sendQuotedOrMentioned(talker, sender, msgId, createTime, answer)
                    }.getOrDefault(false)
                } else {
                    runCatching { WeMessageApi.sendText(talker, answer) }.getOrDefault(false)
                }
                WeLogger.i(
                    TAG,
                    "reply trigger=$trigger talker=$talker sender=$sender quoted=$useQuote sent=$sent",
                )
            } finally {
                runCatching { wakeLock?.release() }
            }
        }
    }

    /** 入队一条 @, 并确保该会话有一个等待中的定时器。 */
    private fun enqueueAtReply(talker: String, message: PendingAtMessage) {
        synchronized(pendingAtLock) {
            pendingAtBatches.getOrPut(talker) { mutableListOf() } += message
            if (pendingAtJobs[talker]?.isActive == true) return
            pendingAtJobs[talker] = scope.launch { flushAtBatch(talker) }
        }
    }

    /**
     * 等「回复延迟」后处理这一批 @: 条数达到阈值就只用最后一条回一句, 否则一条 @ 换一条回复。
     * 所以 1~3 次各回各的, 4 次及以上只回一条。
     */
    private suspend fun flushAtBatch(talker: String) {
        delay(REPLY_DEBOUNCE_MILLIS + replyDelaySeconds.coerceAtLeast(0) * 1000L)
        val batch = synchronized(pendingAtLock) {
            pendingAtJobs.remove(talker)
            pendingAtBatches.remove(talker)
        } ?: return
        val threshold = replyEveryNAts.coerceIn(1, 20)
        val replies = if (batch.size >= threshold) listOf(batch.last()) else batch
        WeLogger.i(
            TAG,
            "at batch talker=$talker received=${batch.size} threshold=$threshold replies=${replies.size}",
        )
        replies.forEach { replyToAt(talker, it) }
    }

    /** 生成并发送一条 @ 回复; 合并后只用最后一条消息去回应。 */
    private suspend fun replyToAt(talker: String, message: PendingAtMessage) {
        val wakeLock = acquireReplyWakeLock()
        try {
            val answer = runCatching {
                AiChat.requestReplyFor(
                    talker,
                    message.sender,
                    message.text,
                    persona,
                    contextCount.coerceIn(0, 50),
                    quotedText = null,
                    apiKeyOverride = apiKey,
                )
            }.onFailure {
                WeLogger.w(TAG, "failed to generate reply for $talker", it)
            }.getOrNull() ?: return

            val probability = if (quoteSource) quoteProbability else 0
            val useQuote = message.sender.isNotBlank() &&
                (probability >= 100 || (probability > 0 && Random.nextInt(100) < probability))
            val sent = if (useQuote) {
                runCatching {
                    AiChat.sendQuotedOrMentioned(
                        talker, message.sender, message.msgId, message.createTime, answer
                    )
                }.getOrDefault(false)
            } else {
                runCatching { WeMessageApi.sendText(talker, answer) }.getOrDefault(false)
            }
            WeLogger.i(
                TAG,
                "reply trigger=AT talker=$talker sender=${message.sender} quoted=$useQuote sent=$sent",
            )
        } finally {
            runCatching { wakeLock?.release() }
        }
    }

    private fun acquireReplyWakeLock(): PowerManager.WakeLock? = runCatching {
        val pm = HostInfo.application.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xfeng:ai-reply").apply {
            setReferenceCounted(false)
            acquire(REPLY_WAKE_LOCK_TIMEOUT_MILLIS)
        }
    }.getOrNull()

    private fun triggerEnabled(trigger: ReplyTrigger): Boolean = when (trigger) {
        ReplyTrigger.AT -> replyEnabled()
        ReplyTrigger.QUOTE -> QuoteReply.featureEnabled()
        ReplyTrigger.NAME -> NameReply.featureEnabled()
    }

    /**
     * 新加入的群聊会以一条 rcontact 记录出现。只在已经选了生效群聊(非全部)时才追加,
     * 否则空集合代表「全部群聊」, 追加一个反而把范围缩成一个群。
     */
    private fun handleNewContact(values: ContentValues) {
        if (!replyEnabled()) return
        val username = values.getAsString("username") ?: return
        if (!username.isGroupChatWxId) return
        if (!autoAddNewGroups) {
            // 顺手记住见过的群, 之后开启自动加入时不会把老群当成新群。
            if (username !in knownGroups) knownGroups = knownGroups + username
            return
        }
        // rcontact 的更新同样会走 insert 回调; 只有从未见过的群才算真正的新群,
        // 否则用户手动关掉的群会被「新群自动加入」反复加回生效列表。
        if (!ensureKnownGroupsBaseline()) return
        if (username in knownGroups) return
        knownGroups = knownGroups + username
        val current = targets
        if (current.isEmpty() || username in current) return
        targets = current + username
        WeLogger.i(TAG, "auto added new group to at-reply targets: $username")
    }

    /** 引用内容可能是纯文本, 也可能是整段 appmsg XML; 只提取可读摘要给模型当背景。 */
    private fun readableQuotedText(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""
        // 不同解析路径下 XML 可能仍是转义后的形态, 先还原再取标题。
        if (text.startsWith("&lt;")) {
            text = text.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&")
        }
        if (!text.startsWith("<")) return text
        val title = XmlUtils.extractXmlTag(text, "title").trim()
        if (title.isNotEmpty()) return title
        val des = XmlUtils.extractXmlTag(text, "des").trim()
        if (des.isNotEmpty()) return des
        return text.replace(XML_TAG_REGEX, " ").replace(WHITESPACE_REGEX, " ").trim()
    }

    private fun markDedup(key: String): Boolean = synchronized(dedupKeys) {
        if (dedupKeys.containsKey(key)) return@synchronized false
        if (dedupKeys.size >= MAX_DEDUP_KEYS) dedupKeys.entries.iterator().run {
            next()
            remove()
        }
        dedupKeys[key] = Unit
        true
    }

    private val XML_TAG_REGEX = Regex("<[^>]+>")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private fun newScope() = CoroutineScope(Dispatchers.IO + SupervisorJob())
}
