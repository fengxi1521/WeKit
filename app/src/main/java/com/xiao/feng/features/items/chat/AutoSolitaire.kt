package com.xiao.feng.features.items.chat

import android.content.ContentValues
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.xiao.feng.R
import com.xiao.feng.data.KvStore
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.api.core.WeApi
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.WeDatabaseListenerApi
import com.xiao.feng.features.api.core.WeMessageApi
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.features.items.chat.ai.AtReply
import com.xiao.feng.ui.content.AlertDialogContent
import com.xiao.feng.ui.content.Button
import com.xiao.feng.ui.content.m3.BaseItemContainer
import com.xiao.feng.ui.content.m3.IntNumberPickerWidget
import com.xiao.feng.ui.content.m3.SegmentedColumn
import com.xiao.feng.ui.utils.showComposeDialog
import com.xiao.feng.utils.TargetProcess
import com.xiao.feng.utils.TargetProcesses
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.serialization.XmlUtils
import com.xiao.feng.utils.strings.isGroupChatWxId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.LinkedHashMap

/**
 * 群里出现微信自带接龙 (appmsg type 53 + `<solitaire_info>`) 时, 自动把自己的群昵称接到名单末尾。
 *
 * 接龙是「整条消息即状态」: 正文 `<title>` 里是每行 `序号. 名字`, `<solitaire_info>` 里是成员明细
 * (`<i><u>wxid</u><t>时间</t><r>位置-长度</r></i>`) 和当前人数 `<s>`。所以接龙 = 把这两部分一起
 * 补上自己那一行, 再用 [WeMessageApi.sendXmlAppMsg] 把整条 appmsg 发回群。
 */
object AutoSolitaire : ClickableFeature(), WeDatabaseListenerApi.IInsertListener {

    override val technicalId = "自动接龙"
    override val nameRes = R.string.feature_auto_solitaire_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_auto_solitaire_description

    override val targetProcesses = setOf(TargetProcess.MAIN, TargetProcess.PUSH)

    override val shouldEnableOnStartup: Boolean
        get() = isEnabled || TargetProcesses.currentType == TargetProcess.PUSH

    private const val TAG = "AutoSolitaire"
    private const val KEY_DELAY = "auto_solitaire_delay_seconds"
    private const val APPMSG_MESSAGE_TYPE = 49
    private const val MAX_HANDLED_KEYS = 128

    /** 收到接龙后等这么久再接, 让排在前面的人先接完。 */
    var replyDelaySeconds: Int by prefOption(KEY_DELAY, 3)

    private var scope = newScope()
    private val handled = LinkedHashMap<String, Unit>(MAX_HANDLED_KEYS, 0.75f, true)

    private fun enabled(): Boolean = KvStore.getBoolOrDef(technicalId, defaultEnabled)

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        scope.cancel()
        scope = newScope()
        synchronized(handled) { handled.clear() }
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var delayInput by remember { mutableIntStateOf(replyDelaySeconds) }
            AlertDialogContent(
                title = { Text(stringResource(R.string.feature_auto_solitaire_name)) },
                text = {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                            item {
                                BaseItemContainer {
                                    IntNumberPickerWidget(
                                        title = stringResource(R.string.auto_solitaire_delay_title),
                                        description = stringResource(R.string.auto_solitaire_delay_description),
                                        value = delayInput,
                                        startInt = 0,
                                        endInt = 60,
                                        stepSize = 1,
                                        valueSuffix = "s",
                                        onValueChange = {
                                            delayInput = it
                                            replyDelaySeconds = it
                                        },
                                    )
                                }
                            }
                            item {
                                BaseItemContainer {
                                    Text(stringResource(R.string.auto_solitaire_scope_hint))
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = onDismiss) { Text(stringResource(R.string.action_done)) }
                },
            )
        }
    }

    override fun onInsert(table: String, values: ContentValues) {
        if (table != "message") return
        if (!enabled()) return
        if ((values.getAsInteger("isSend") ?: 0) != 0) return
        if ((values.getAsInteger("type") ?: 0) != APPMSG_MESSAGE_TYPE) return
        val talker = values.getAsString("talker") ?: return
        if (!talker.isGroupChatWxId) return
        // 生效群聊与「艾特回复」共用, 空集合表示全部群。
        if (!AtReply.isGroupEnabled(talker)) return

        val raw = values.getAsString("content") ?: return
        if (!raw.contains("<solitaire_info")) return
        val solitaire = extractSolitaire(raw) ?: return
        val self = WeApi.selfWxId
        if (self.isBlank()) return
        // 已经在名单里就不再接: 这是重复消息、别人的更新版本, 或我们刚发出去的那条。
        if (solitaire.contains("<u>$self</u>")) return

        val title = unescapeXml(XmlUtils.extractXmlTag(raw, "title")).trimEnd()
        if (title.isEmpty()) return
        val count = CONTENT_COUNT_REGEX.find(solitaire)?.groupValues?.get(1)?.toIntOrNull() ?: return
        val myName = runCatching { WeDatabaseApi.getGroupMemberDisplayName(talker, self) }
            .getOrDefault("")
            .trim()
        if (myName.isEmpty()) {
            WeLogger.w(TAG, "skipping solitaire: group nickname unavailable, talker=$talker")
            return
        }

        val createTime = values.getAsLong("createTime") ?: 0L
        if (!markHandled("$talker|$createTime|$count")) return

        val ordinal = count + 1
        val newTitle = "$title\n$ordinal. $myName"
        val newSolitaire = solitaireWithMyEntry(
            solitaire = solitaire,
            ordinal = ordinal,
            wxId = self,
            name = myName,
            nameOffset = newTitle.length - myName.length,
        ) ?: return
        val xml = buildString {
            append("<msg><appmsg type=\"53\"><title>")
            append(escapeXml(newTitle))
            append("</title><type>53</type><extinfo><solitaire_info><![CDATA[")
            append(newSolitaire)
            append("]]></solitaire_info></extinfo></appmsg></msg>")
        }

        scope.launch {
            delay(replyDelaySeconds.coerceIn(0, 60) * 1000L)
            val sent = runCatching { WeMessageApi.sendXmlAppMsg(talker, xml) }
                .onFailure { WeLogger.w(TAG, "failed to send solitaire to $talker", it) }
                .getOrDefault(false)
            WeLogger.i(TAG, "solitaire joined talker=$talker ordinal=$ordinal sent=$sent")
        }
    }

    /**
     * 在 `<content>` 里补上自己那一行, 并把人数 `<s>` 加一。
     * `<r>` 是「名字在标题里的起始下标-名字长度」, 其他人的卡片据此定位自己那一行, 必须一起算对。
     */
    private fun solitaireWithMyEntry(
        solitaire: String,
        ordinal: Int,
        wxId: String,
        name: String,
        nameOffset: Int,
    ): String? {
        val contentStart = solitaire.indexOf("<content>")
        val contentEnd = solitaire.indexOf("</content>")
        if (contentStart < 0 || contentEnd < contentStart) return null
        val inner = solitaire.substring(contentStart + 9, contentEnd)
        // 明细前面是人数 <s>N</s>, 后面的 <i> 原样保留。
        val items = inner.substringAfter("</s>", "")
        val myItem = "<i><u>$wxId</u><h>0</h><s>.</s><t>${System.currentTimeMillis() / 1000}</t>" +
            "<r>$nameOffset-${name.length}</r></i>"
        val newInner = "<s>$ordinal</s>$items$myItem"
        return solitaire.substring(0, contentStart + 9) + newInner + solitaire.substring(contentEnd)
    }

    /** 取 `<solitaire_info>` 里的 `<solitaire>` 原文; 有的版本是 CDATA, 有的是转义过的实体。 */
    private fun extractSolitaire(raw: String): String? {
        val body = SOLITAIRE_INFO_REGEX.find(raw)?.groupValues?.get(1) ?: return null
        val unescaped = unescapeXml(body).trim()
        return unescaped.takeIf { it.contains("<content>") }
    }

    private fun markHandled(key: String): Boolean = synchronized(handled) {
        if (handled.containsKey(key)) return@synchronized false
        if (handled.size >= MAX_HANDLED_KEYS) {
            handled.entries.iterator().run {
                next()
                remove()
            }
        }
        handled[key] = Unit
        true
    }

    private fun escapeXml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun unescapeXml(text: String): String = text
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")

    private fun newScope() = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val SOLITAIRE_INFO_REGEX = Regex(
        "<solitaire_info>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</solitaire_info>",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )

    /** `<content>` 开头的人数。 */
    private val CONTENT_COUNT_REGEX = Regex("<content><s>(\\d+)</s>")
}
