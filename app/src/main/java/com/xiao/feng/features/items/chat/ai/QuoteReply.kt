package com.xiao.feng.features.items.chat.ai

import android.content.ContentValues
import androidx.activity.ComponentActivity
import com.xiao.feng.R
import com.xiao.feng.data.KvStore
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.api.core.WeDatabaseListenerApi
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.utils.TargetProcess
import com.xiao.feng.utils.TargetProcesses
import com.xiao.feng.utils.WeLogger

/**
 * 群里有人引用我的消息时, 用 AI 接话。
 *
 * 与「艾特回复」「昵称回复」共用 API 配置、人设、生效群聊; 只在这里配置
 * 是否要求抢到红包、引用概率、延迟和上下文条数。
 */
object QuoteReply : ClickableFeature(), WeDatabaseListenerApi.IInsertListener {

    override val technicalId = "引用回复"
    override val nameRes = R.string.feature_quote_reply_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_quote_reply_description

    override val targetProcesses = setOf(TargetProcess.MAIN, TargetProcess.PUSH)

    override val shouldEnableOnStartup: Boolean
        get() = isEnabled || TargetProcesses.currentType == TargetProcess.PUSH

    private const val KEY_GRAB_ONLY = "quote_reply_grab_only"
    private const val KEY_QUOTE_PROBABILITY = "quote_reply_quote_probability"
    private const val KEY_DELAY = "quote_reply_delay_seconds"
    private const val KEY_CONTEXT_COUNT = "quote_reply_context_count"
    private const val KEY_TARGETS = "quote_reply_targets"

    /** 生效群聊; 空集合表示全部群聊。 */
    var targets: Set<String> by prefOption(KEY_TARGETS, emptySet<String>())

    fun isGroupEnabled(talker: String): Boolean =
        targets.isEmpty() || talker in targets

    /** 只在这个群抢到红包后的一段时间内接话。 */
    var grabOnly: Boolean by prefOption(KEY_GRAB_ONLY, false)

    /** 回复时引用对方消息的概率 (0-100); 0 表示直接发送。 */
    var quoteProbability: Int by prefOption(KEY_QUOTE_PROBABILITY, 100)

    var replyDelaySeconds: Int by prefOption(KEY_DELAY, 2)

    var contextCount: Int by prefOption(KEY_CONTEXT_COUNT, 20)

    fun featureEnabled(): Boolean = KvStore.getBoolOrDef(technicalId, defaultEnabled)

    init {
        WeLogger.i("QuoteReply", "feature object initialized")
    }

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
        WeLogger.i("QuoteReply", "listener enabled")
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        WeLogger.i("QuoteReply", "listener disabled")
    }

    override fun onInsert(table: String, values: ContentValues) =
        AtReply.handleInsertFor(ReplyTrigger.QUOTE, table, values)

    override fun onClick(context: ComponentActivity) = showQuoteReplyDialog(context)
}
