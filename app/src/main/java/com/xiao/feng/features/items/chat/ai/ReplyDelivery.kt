package com.xiao.feng.features.items.chat.ai

import android.content.Context
import android.os.PowerManager
import com.xiao.feng.features.api.core.WeMessageApi
import com.xiao.feng.utils.HostInfo
import com.xiao.feng.utils.TargetProcesses
import com.xiao.feng.utils.WeLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.random.Random

/** 「引用回复」/「昵称回复」的延迟回复投递; 人设与 API Key 沿用「艾特回复」的共用配置。 */
object ReplyDelivery {

    const val REPLY_DEBOUNCE_MILLIS = 1_500L
    private const val REPLY_WAKE_LOCK_TIMEOUT_MILLIS = 180_000L
    private const val TAG = "ReplyDelivery"

    fun enqueue(
        scope: CoroutineScope,
        trigger: ReplyTrigger,
        talker: String,
        sender: String,
        text: String,
        quotedSummary: String,
        msgId: Long,
        createTime: Long,
    ) {
        val delaySeconds = if (trigger == ReplyTrigger.QUOTE) {
            QuoteReply.replyDelaySeconds
        } else {
            NameReply.replyDelaySeconds
        }
        val context = if (trigger == ReplyTrigger.QUOTE) {
            QuoteReply.contextCount
        } else {
            NameReply.contextCount
        }
        val probability = if (trigger == ReplyTrigger.QUOTE) {
            QuoteReply.quoteProbability
        } else {
            NameReply.quoteProbability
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
                        AtReply.persona,
                        context.coerceIn(0, 50),
                        quotedText = if (trigger == ReplyTrigger.QUOTE) {
                            quotedSummary.ifBlank { "（非文字内容）" }
                        } else {
                            null
                        },
                        apiKeyOverride = AtReply.apiKey,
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

    fun acquireReplyWakeLock(): PowerManager.WakeLock? = runCatching {
        val pm = HostInfo.application.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xfeng:ai-reply").apply {
            setReferenceCounted(false)
            acquire(REPLY_WAKE_LOCK_TIMEOUT_MILLIS)
        }
    }.getOrNull()
}
