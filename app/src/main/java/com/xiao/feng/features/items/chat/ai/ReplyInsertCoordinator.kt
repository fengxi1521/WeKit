package com.xiao.feng.features.items.chat.ai

import android.content.ContentValues
import com.xiao.feng.features.api.core.WeApi
import com.xiao.feng.features.api.core.WeDatabaseListenerApi
import com.xiao.feng.features.api.core.models.MessageInfo
import com.xiao.feng.features.items.payment.RedPacketSettings
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.serialization.XmlUtils
import com.xiao.feng.utils.strings.isGroupChatWxId
import com.xiao.feng.utils.strings.stripWxId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive

/**
 * 「艾特回复 / 引用回复 / 昵称回复」共用的唯一数据库入库协调器。
 *
 * 三个功能在各自 onEnable/onDisable 里按 [ReplyTrigger] 获取/释放持有权: 第一个持有者注册监听,
 * 最后一个释放时才注销, 关闭其中一个功能不会摘掉其他功能的监听。:push 进程里三者都会随启动持有,
 * 是否真正接话由 [triggerEnabled] 读取 KvStore 持久化开关决定, 保证跨进程开关变更即时生效。
 */
object ReplyInsertCoordinator {

    private const val TAG = "ReplyInsertCoordinator"
    private const val TEXT_MESSAGE_TYPE = 1
    private const val QUOTE_MESSAGE_TYPE = 49
    private const val MAX_DEDUP_KEYS = 256

    private val listener = WeDatabaseListenerApi.IInsertListener { table, values ->
        onInsert(table, values)
    }

    private val lock = Any()
    private val activeTriggers = mutableSetOf<ReplyTrigger>()
    private var registered = false

    private var scope = newScope()
    private val dedupKeys = BoundedDedupSet<String>(MAX_DEDUP_KEYS)

    private val XML_TAG_REGEX = Regex("<[^>]+>")
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun acquire(trigger: ReplyTrigger) {
        synchronized(lock) {
            activeTriggers += trigger
            if (!registered) {
                WeDatabaseListenerApi.addInsertListener(listener, setOf("message", "rcontact"))
                registered = true
                if (!scope.isActive) scope = newScope()
            }
        }
    }

    fun release(trigger: ReplyTrigger) {
        synchronized(lock) {
            activeTriggers -= trigger
            if (activeTriggers.isEmpty() && registered) {
                WeDatabaseListenerApi.removeInsertListener(listener)
                registered = false
                dedupKeys.clear()
                scope.cancel()
                scope = newScope()
            }
        }
    }

    private fun onInsert(table: String, values: ContentValues) {
        val interested: Set<ReplyTrigger>
        val deliveryScope: CoroutineScope
        synchronized(lock) {
            if (!registered || activeTriggers.isEmpty()) return
            interested = activeTriggers.toSet()
            deliveryScope = scope
        }

        if (table == "rcontact") {
            if (ReplyTrigger.AT in interested && triggerEnabled(ReplyTrigger.AT)) {
                AtReply.handleNewContact(values)
            }
            return
        }
        if (table != "message") return

        val atEnabled = ReplyTrigger.AT in interested && triggerEnabled(ReplyTrigger.AT)
        val quoteEnabled = ReplyTrigger.QUOTE in interested && triggerEnabled(ReplyTrigger.QUOTE)
        val nameEnabled = ReplyTrigger.NAME in interested && triggerEnabled(ReplyTrigger.NAME)
        if (!atEnabled && !quoteEnabled && !nameEnabled) return

        val message = snapshotOf(values) ?: return
        if (message.isSend != 0) return
        if (!message.talker.isGroupChatWxId) return
        if (!AtReply.isGroupEnabled(message.talker)) return
        if (message.sender == WeApi.selfWxId) return

        val candidates = listOfNotNull(
            ReplyTrigger.AT.takeIf { atEnabled },
            ReplyTrigger.QUOTE.takeIf { quoteEnabled },
            ReplyTrigger.NAME.takeIf { nameEnabled },
        )
        for (trigger in candidates) {
            val matched = matchMessage(trigger, message) ?: continue
            if (matched.text.isEmpty() || !AtReply.hasCredentials()) continue

            val key = "${message.talker}|${message.msgId}|${message.createTime}|${matched.text}"
            if (!dedupKeys.add(key)) continue

            if (trigger == ReplyTrigger.AT) {
                // @ 回复先入队, 等一个「回复延迟」再统一处理: 期间同一会话的新 @ 会并进同一批。
                AtReply.enqueueAtReply(
                    message.talker,
                    AtReply.PendingAtMessage(
                        matched.text, message.sender, message.msgId, message.createTime
                    ),
                )
            } else {
                ReplyDelivery.enqueue(
                    scope = deliveryScope,
                    trigger = trigger,
                    talker = message.talker,
                    sender = message.sender,
                    text = matched.text,
                    quotedSummary = matched.quotedSummary,
                    msgId = message.msgId,
                    createTime = message.createTime,
                )
            }
        }
    }

    private fun snapshotOf(values: ContentValues): MessageInsertSnapshot? {
        val type = values.getAsInteger("type") ?: return null
        val talker = values.getAsString("talker") ?: return null
        val rawContent = values.getAsString("content") ?: return null
        // 不同版本对引用消息的 type 标记不一致, 以正文里的 <refermsg> 为准。
        val looksQuote = rawContent.contains("<refermsg") || type == QUOTE_MESSAGE_TYPE
        return MessageInsertSnapshot(
            type = type,
            talker = talker,
            isSend = values.getAsInteger("isSend") ?: 0,
            rawContent = rawContent,
            msgSource = values.getAsString("msgSource"),
            msgId = values.getAsLong("msgId") ?: 0L,
            createTime = values.getAsLong("createTime") ?: 0L,
            looksQuote = looksQuote,
            sender = AiChat.groupSenderOf(rawContent),
        )
    }

    /** 每种触发只认自己的消息特征, 保证同一条消息不会被多个触发重复接话。 */
    private fun matchMessage(trigger: ReplyTrigger, message: MessageInsertSnapshot): MatchedReply? {
        // 文本消息必须能识别发送者; 引用消息的 content 里不一定带 "wxid:\n" 前缀, 允许为空。
        if (trigger != ReplyTrigger.QUOTE && message.sender.isBlank()) return null

        return when (trigger) {
            ReplyTrigger.AT -> {
                if (message.type != TEXT_MESSAGE_TYPE) return null
                val content = message.rawContent.stripWxId().trim()
                if (content.isEmpty()) return null
                // 宿主自带的 atuserlist 才是真正被 @ 的名单, 能排除「别人 @ 了昵称相近的成员」。
                if (!AiChat.isMentioningMe(message.talker, content, message.msgSource)) return null
                MatchedReply(content)
            }

            ReplyTrigger.NAME -> {
                if (message.type != TEXT_MESSAGE_TYPE) return null
                val content = message.rawContent.stripWxId().trim()
                if (content.isEmpty()) return null
                // 句子里带了「不接话关键词」(如「下小雨」) 就不接话。
                if (NameReply.isExcluded(content)) return null
                // 已经 @ 我的消息交给「艾特回复」, 两个功能不抢同一条消息。
                if (AiChat.isMentioningMe(message.talker, content, message.msgSource)) return null
                if (!NameReply.isNameMentioned(message.talker, content)) return null
                if (NameReply.grabOnly && !grabbedRecently(message.talker)) return null
                MatchedReply(content)
            }

            ReplyTrigger.QUOTE -> {
                if (!message.looksQuote) return null
                // QuoteMessage 的字段是懒解析, 缺字段时会在 getter 里抛 NPE,
                // 因此一次性读完并整体兜住, 避免异常打断其他功能的入库监听。
                var chatusr = ""
                var fromusr = ""
                var title = ""
                var quoted = ""
                val parsed = runCatching {
                    val quote = MessageInfo.QuoteMessage(message.rawContent.stripWxId())
                    chatusr = quote.chatusr
                    fromusr = quote.fromusr
                    title = quote.title.trim()
                    quoted = quote.content.trim()
                }.isSuccess
                if (!parsed) {
                    WeLogger.w(TAG, "quote parse failed talker=${message.talker}")
                    return null
                }
                if (title.isEmpty()) return null
                val self = WeApi.selfWxId
                // 不同版本里 chatusr / fromusr 谁是「被引用消息的发送者」并不固定, 两个都认。
                if (chatusr != self && fromusr != self) return null
                if (QuoteReply.grabOnly && !grabbedRecently(message.talker)) return null
                // 被引用的 content 可能是整段 appmsg XML, 只取可读摘要, 不把 XML 塞给模型。
                MatchedReply(title, readableQuotedText(quoted))
            }
        }
    }

    private fun triggerEnabled(trigger: ReplyTrigger): Boolean = when (trigger) {
        ReplyTrigger.AT -> AtReply.replyEnabled()
        ReplyTrigger.QUOTE -> QuoteReply.featureEnabled()
        ReplyTrigger.NAME -> NameReply.featureEnabled()
    }

    /** 该群是否在抢到红包后的有效时间内。 */
    private fun grabbedRecently(talker: String): Boolean {
        val window = RedPacketSettings.aiReplyWindowMinutes.coerceIn(1, 60) * 60_000L
        return RedPacketGrabTracker.hasRecentGrab(talker, window)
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

    private class MessageInsertSnapshot(
        val type: Int,
        val talker: String,
        val isSend: Int,
        val rawContent: String,
        val msgSource: String?,
        val msgId: Long,
        val createTime: Long,
        val looksQuote: Boolean,
        val sender: String,
    )

    private class MatchedReply(
        val text: String,
        val quotedSummary: String = "",
    )

    private fun newScope() = CoroutineScope(Dispatchers.IO + SupervisorJob())
}
