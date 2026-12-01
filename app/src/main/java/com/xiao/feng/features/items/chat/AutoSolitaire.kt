package com.xiao.feng.features.items.chat

import android.content.ContentValues
import android.text.Html
import com.xiao.feng.R
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.api.core.WeApi
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.WeDatabaseListenerApi
import com.xiao.feng.features.api.core.WeMessageApi
import com.xiao.feng.features.api.core.models.MessageType
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.features.core.SwitchFeature
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.strings.isGroupChatWxId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 群里有人发起「接龙」时自动把自己的群昵称追加到接龙列表。
 *
 * 接龙是宿主自己的 appmsg(type 53), 这里不调用宿主的接龙编辑器, 而是复制收到的 XML、
 * 在标题和 solitaire_info 里补上自己这一条后重新发送。属于尽力而为的实现: 宿主字段
 * 结构变化时可能失效, 所以只处理结构完整、能解析出 solitaire_info 的接龙。
 */
object AutoSolitaire : SwitchFeature(), WeDatabaseListenerApi.IInsertListener {

    override val technicalId = "自动接龙"
    override val nameRes = R.string.feature_auto_solitaire_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_auto_solitaire_description

    private const val TAG = "AutoSolitaire"
    private const val KEY_JOINED_SIDS = "auto_solitaire_joined_sids"
    private const val REPLY_DELAY_MILLIS = 2_000L
    private const val MAX_JOINED_SIDS = 100

    private val TITLE_REGEX = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
    private val SID_REGEX = Regex("<sid>(.*?)</sid>", RegexOption.DOT_MATCHES_ALL)
    private val SUB_TYPE_REGEX =
        Regex("<type>\\s*(?:<!\\[CDATA\\[)?53(?:\\]\\]>)?\\s*</type>")
    private val ITEM_LINE_REGEX = Regex("""^\s*\d+\s*[.、]\s*.*$""")
    private val ITEM_TAIL_REGEX = Regex("""&lt;r&gt;(.*?)&lt;/r&gt;""", RegexOption.DOT_MATCHES_ALL)
    private val CONTENT_COUNT_REGEX =
        Regex("""(&lt;content&gt;)&lt;s&gt;(\d+)&lt;/s&gt;""")

    /** 已经参与过的接龙 id, 防止同一条接龙被重复追加。 */
    private var joinedSids: Set<String> by prefOption(KEY_JOINED_SIDS, emptySet<String>())

    private var scope = newScope()

    override fun onEnable() {
        if (!scope.coroutineContext[Job]!!.isActive) scope = newScope()
        WeDatabaseListenerApi.addListener(this)
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        scope.cancel()
    }

    override fun onInsert(table: String, values: ContentValues) {
        if (table != "message") return
        if ((values.getAsInteger("isSend") ?: 0) != 0) return
        if ((values.getAsInteger("type") ?: return) != MessageType.APP.code) return

        val talker = values.getAsString("talker") ?: return
        if (!talker.isGroupChatWxId) return

        val content = values.getAsString("content") ?: return
        if (!content.contains("solitaire_info")) return
        if (!SUB_TYPE_REGEX.containsMatchIn(content)) return

        val rawTitle = TITLE_REGEX.find(content)?.groupValues?.get(1) ?: return
        val title = Html.fromHtml(rawTitle, Html.FROM_HTML_MODE_LEGACY).toString()
        if (!title.trimStart().startsWith("#接龙")) return

        val self = WeApi.selfWxId
        if (self.isBlank()) return

        val sid = SID_REGEX.find(content)?.groupValues?.get(1)?.trim().orEmpty()
        if (sid.isNotEmpty() && sid in joinedSids) return
        if (content.contains("&lt;u&gt;$self&lt;/u&gt;") || content.contains("<u>$self</u>")) return

        val nickname = runCatching {
            WeDatabaseApi.getGroupMemberDisplayName(talker, self)
        }.getOrDefault("").trim().ifBlank {
            runCatching { WeDatabaseApi.getDisplayName(self) }.getOrDefault("").trim()
        }
        if (nickname.isBlank()) {
            WeLogger.w(TAG, "no display name for $self, skip solitaire in $talker")
            return
        }

        val lines = title.trimEnd().lines()
        if (lines.any { it.trim().endsWith(nickname) && ITEM_LINE_REGEX.matches(it) }) return

        val nextIndex = lines.count { ITEM_LINE_REGEX.matches(it) } + 1
        val newTitle = title.trimEnd() + "\n$nextIndex. $nickname"
        val escapedTitle = newTitle
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

        var xml = content.replaceFirst(rawTitle, escapedTitle)
        xml = appendSolitaireItem(xml, self)

        if (sid.isNotEmpty()) {
            joinedSids = if (joinedSids.size >= MAX_JOINED_SIDS) {
                setOf(sid)
            } else {
                joinedSids + sid
            }
        }

        scope.launch {
            delay(REPLY_DELAY_MILLIS)
            val sent = runCatching { WeMessageApi.sendXmlAppMsg(talker, xml) }
                .onFailure { WeLogger.w(TAG, "failed to send solitaire in $talker", it) }
                .getOrDefault(false)
            WeLogger.i(TAG, "solitaire join: talker=$talker sid=$sid index=$nextIndex sent=$sent")
        }
    }

    /**
     * solitaire_info 里的内容是以 `&lt;` 转义的 XML, 在其 content 末尾追加自己的条目,
     * 并把 content 的计数 +1。结构不匹配时原样返回, 至少标题里已经有自己。
     */
    private fun appendSolitaireItem(xml: String, self: String): String {
        if (!xml.contains("&lt;content&gt;")) return xml
        val endTag = "&lt;/content&gt;"
        val end = xml.indexOf(endTag)
        if (end < 0) return xml

        val range = ITEM_TAIL_REGEX.findAll(xml).lastOrNull()?.groupValues?.get(1).orEmpty()
        val now = System.currentTimeMillis() / 1000
        val item = "&lt;i&gt;&lt;u&gt;$self&lt;/u&gt;&lt;h&gt;0&lt;/h&gt;&lt;s&gt;.&lt;/s&gt;" +
            "&lt;t&gt;$now&lt;/t&gt;&lt;r&gt;$range&lt;/r&gt;&lt;/i&gt;"

        var result = xml.substring(0, end) + item + xml.substring(end)
        CONTENT_COUNT_REGEX.find(result)?.let { match ->
            val count = match.groupValues[2].toIntOrNull()
            if (count != null) {
                result = result.replaceFirst(match.value, "${match.groupValues[1]}&lt;s&gt;${count + 1}&lt;/s&gt;")
            }
        }
        return result
    }

    private fun newScope() = CoroutineScope(Dispatchers.IO + SupervisorJob())
}
