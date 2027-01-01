package com.xiao.feng.features.items.chat.ai

import androidx.activity.ComponentActivity
import com.xiao.feng.R
import com.xiao.feng.data.KvStore
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.utils.TargetProcess
import com.xiao.feng.utils.TargetProcesses
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.serialization.DefaultJson
import kotlinx.serialization.Serializable

/**
 * 群里有人提到我的昵称 (不带 @) 时, 用 AI 接话。
 *
 * 与「艾特回复」「引用回复」共用 API 配置、人设、生效群聊; 已经 @ 我的消息交给
 * 「艾特回复」, 两者不会回同一条消息。
 */
object NameReply : ClickableFeature() {

    override val technicalId = "昵称回复"
    override val nameRes = R.string.feature_name_reply_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_name_reply_description

    override val targetProcesses = setOf(TargetProcess.MAIN, TargetProcess.PUSH)

    override val shouldEnableOnStartup: Boolean
        get() = isEnabled || TargetProcesses.currentType == TargetProcess.PUSH

    private const val KEY_GRAB_ONLY = "name_reply_grab_only"
    private const val KEY_QUOTE_PROBABILITY = "name_reply_quote_probability"
    private const val KEY_DELAY = "name_reply_delay_seconds"
    private const val KEY_CONTEXT_COUNT = "name_reply_context_count"
    private const val KEY_NAME_ALIASES = "name_reply_name_aliases"
    private const val KEY_EXCLUDE_KEYWORDS = "name_reply_exclude_keywords"

    /** 只在这个群抢到红包后的一段时间内接话。 */
    var grabOnly: Boolean by prefOption(KEY_GRAB_ONLY, false)

    /** 回复时引用对方消息的概率 (0-100); 0 表示直接发送。 */
    var quoteProbability: Int by prefOption(KEY_QUOTE_PROBABILITY, 100)

    var replyDelaySeconds: Int by prefOption(KEY_DELAY, 2)

    var contextCount: Int by prefOption(KEY_CONTEXT_COUNT, 20)

    /** 自定义昵称关键词, 逗号/空格/顿号分隔; 命中任意一个就接话。留空时按昵称自动匹配。 */
    var nameAliases: String by prefOption(KEY_NAME_ALIASES, "")

    private var excludeEntriesRaw: String by prefOption(KEY_EXCLUDE_KEYWORDS, "")

    /** 一条「不接话关键词」: exact 时整句等于才拦, 否则句中包含就拦。 */
    @Serializable
    data class ExcludeKeyword(val text: String, val exact: Boolean = false)

    /** 句中带了这些词就不接话 (例如「下小雨」「小雨伞」这类同名不同义的说法)。 */
    var excludeKeywords: List<ExcludeKeyword>
        get() = runCatching { DefaultJson.decodeFromString<List<ExcludeKeyword>>(excludeEntriesRaw) }
            .getOrDefault(emptyList())
        set(value) {
            excludeEntriesRaw = DefaultJson.encodeToString(value)
        }

    /** 这条消息是否命中「不接话关键词」。 */
    fun isExcluded(content: String): Boolean = excludeKeywords.any { entry ->
        if (entry.exact) content.trim() == entry.text else entry.text in content
    }

    fun featureEnabled(): Boolean = KvStore.getBoolOrDef(technicalId, defaultEnabled)

    init {
        WeLogger.i("NameReply", "feature object initialized")
    }

    private val aliasCacheLock = Any()
    private var cachedAliasRaw: String? = null
    private var cachedAliasValue: List<String> = emptyList()

    /** 偏好字符串未变化时直接复用上次切分结果, 避免每条群消息重复 split 分配列表。 */
    private fun nameAliasList(): List<String> {
        val raw = nameAliases
        synchronized(aliasCacheLock) {
            if (cachedAliasRaw != raw) {
                cachedAliasRaw = raw
                cachedAliasValue = raw.split(',', '，', '、', ' ', '\n')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            }
            return cachedAliasValue
        }
    }

    /** 有自定义关键词时只认关键词, 否则回落到昵称自动匹配 (含四字以内昵称的两字缩写)。 */
    fun isNameMentioned(talker: String, content: String): Boolean {
        val aliases = nameAliasList()
        if (aliases.isNotEmpty()) return aliases.any { it in content }
        return AiChat.isNameMentioned(talker, content)
    }

    override fun onEnable() {
        ReplyInsertCoordinator.acquire(ReplyTrigger.NAME)
    }

    override fun onDisable() {
        ReplyInsertCoordinator.release(ReplyTrigger.NAME)
    }

    override fun onClick(context: ComponentActivity) = showNameReplyDialog(context)
}
