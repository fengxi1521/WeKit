package com.xiao.feng.features.items.chat.ai

import android.content.ContentValues
import androidx.activity.ComponentActivity
import com.xiao.feng.R
import com.xiao.feng.data.KvStore
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.WeMessageApi
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.utils.TargetProcess
import com.xiao.feng.utils.TargetProcesses
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.strings.isGroupChatWxId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.random.Random

/** AI 接话的三种触发; 各自是独立功能, 共用「艾特回复」里的 API 和人设。 */
enum class ReplyTrigger { AT, QUOTE, NAME }

/**
 * 群聊里有人 @ 我 时, 用「AI 聊天」的模型配置按对方说的话回一条。
 *
 * 触发方式与 [AiChat] 相同, 都是宿主消息入库; 生效群聊和「定时消息」一样集中选择,
 * 空集合表示全部群聊。回复优先引用原消息, 引用失败则 @ 对方。
 */
object AtReply : ClickableFeature() {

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

    class PendingAtMessage(
        val text: String,
        val sender: String,
        val msgId: Long,
        val createTime: Long,
    )

    /** 已经见过的群; 用于区分真正的「新群」与宿主对 rcontact 的更新。 */
    private var knownGroups: Set<String> by prefOption(KEY_KNOWN_GROUPS, emptySet<String>())

    private var knownGroupsBaselineDone: Boolean by prefOption(KEY_KNOWN_GROUPS_BASELINE, false)

    private var scope = newScope()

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
    fun replyEnabled(): Boolean = KvStore.getBoolOrDef(technicalId, defaultEnabled)

    override fun onEnable() {
        if (!scope.isActive) scope = newScope()
        ReplyInsertCoordinator.acquire(ReplyTrigger.AT)
    }

    override fun onDisable() {
        scope.cancel()
        scope = newScope()
        synchronized(pendingAtLock) {
            pendingAtJobs.values.forEach { it.cancel() }
            pendingAtJobs.clear()
            pendingAtBatches.clear()
        }
        ReplyInsertCoordinator.release(ReplyTrigger.AT)
    }

    /**
     * 入队一条 @, 并确保该会话有一个等待中的定时器。
     * 由 [ReplyInsertCoordinator] 在命中艾特回复后调用。
     */
    fun enqueueAtReply(talker: String, message: PendingAtMessage) {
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
        delay(ReplyDelivery.REPLY_DEBOUNCE_MILLIS + replyDelaySeconds.coerceAtLeast(0) * 1000L)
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
        val wakeLock = ReplyDelivery.acquireReplyWakeLock()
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

    /**
     * 新加入的群聊会以一条 rcontact 记录出现。只在已经选了生效群聊(非全部)时才追加,
     * 否则空集合代表「全部群聊」, 追加一个反而把范围缩成一个群。
     */
    fun handleNewContact(values: ContentValues) {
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

    private fun newScope() = CoroutineScope(Dispatchers.IO + SupervisorJob())
}
