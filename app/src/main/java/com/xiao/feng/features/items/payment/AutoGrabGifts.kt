package com.xiao.feng.features.items.payment

import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import com.xiao.feng.R
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.api.core.WeGiftApi
import com.xiao.feng.features.api.core.WeMessageApi
import com.xiao.feng.features.api.core.models.MessageInfo
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.serialization.XmlUtils
import java.util.Collections
import java.util.LinkedHashSet

/**
 * 收到礼物消息后在后台静默领取。
 *
 * 监听点是宿主把消息写入数据库之前的 `MsgInfoStorage.insertMessage`, 与自动打开红包使用同一个
 * 切入点; 此时可以直接拿到宿主自己的消息对象, 交给礼物任务执行领取。
 */
object AutoGrabGifts : ClickableFeature() {

    override val technicalId = "自动抢礼物"
    override val nameRes = R.string.feature_auto_grab_gifts_name
    override val categoryIds = listOf(FeatureCategoryIds.PAYMENT)
    override val descriptionRes = R.string.feature_auto_grab_gifts_description

    private const val TAG = "AutoGrabGifts"
    private const val KEY_DELAY_SECONDS = "auto_grab_gifts_delay_seconds"
    private const val MAX_DEDUP_ORDERS = 300

    var delaySeconds: Int by prefOption(KEY_DELAY_SECONDS, 0)

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val handledOrders = Collections.synchronizedSet(LinkedHashSet<String>())

    @Volatile
    private var hookInstalled = false

    override fun onEnable() {
        // Hook 无法摘除, 只需安装一次; 关闭后由 isEnabled 让回调直接返回。
        if (hookInstalled) return
        hookInstalled = true

        // 真实到达的消息可能走 handleApiInsertMessage(Bb), 只挂 storageInsertMessage(yb)
        // 会漏掉一部分; 两条插入路径都挂上, 重复命中由 markHandled 去重。
        WeMessageApi.methodMsgInfoStorageInsertMessage.hookBefore {
            detectInsertedGift(args[0])
        }
        WeMessageApi.methodMsgInfoHandleApiInsertMessage.hookBefore {
            detectInsertedGift(args[0])
        }
    }

    private fun detectInsertedGift(message: Any?) {
        if (!isEnabled) return

        val msgInfo = MessageInfo(message!!)
        if (msgInfo.isSelfSender) return

        val content = msgInfo.content
        if (!content.contains("<orderid>")) {
            if (content.contains("<ecsgift>")) {
                WeLogger.w(TAG, "ecsgift message without orderid, typeCode=${msgInfo.typeCode}")
            }
            return
        }

        val split = content.indexOf(":\n")
        val xml = if (split > 0 && content.indexOf('<') > split) {
            content.substring(split + 2)
        } else {
            content
        }
        val orderId = XmlUtils.extractXmlTag(xml, "orderid").trim()
        if (orderId.isEmpty()) {
            WeLogger.w(TAG, "gift message but orderid is empty")
            return
        }
        // giftstatus: 0 未领取, 6 未抽中 (已经被别人抽走/抽奖结束)。后者再触发任务也没有意义。
        val giftStatus = XmlUtils.extractXmlTag(xml, "giftstatus").trim()
        if (giftStatus.isNotEmpty() && giftStatus != "0") {
            WeLogger.i(
                TAG,
                "gift orderId=$orderId is not claimable: giftstatus=$giftStatus, " +
                        "takemethod=${XmlUtils.extractXmlTag(xml, "takemethod").trim()}, " +
                        "wording=${XmlUtils.extractXmlTag(xml, "detailstatuswording").trim()}",
            )
            return
        }
        if (!markHandled(orderId)) return

        val delayMillis = delaySeconds.coerceAtLeast(0) * 1000L
        WeLogger.i(
            TAG,
            "gift message detected, orderId=$orderId, giftstatus=$giftStatus, " +
                    "takemethod=${XmlUtils.extractXmlTag(xml, "takemethod").trim()}, delay=$delayMillis",
        )
        mainHandler.postDelayed({
            if (isEnabled) {
                val ok = WeGiftApi.grab(msgInfo.instance)
                WeLogger.i(TAG, "gift grab finished, orderId=$orderId, success=$ok")
            }
        }, delayMillis)
    }

    private fun markHandled(orderId: String): Boolean {
        synchronized(handledOrders) {
            if (!handledOrders.add(orderId)) return false
            if (handledOrders.size > MAX_DEDUP_ORDERS) {
                handledOrders.remove(handledOrders.first())
            }
            return true
        }
    }

    override fun onClick(context: ComponentActivity) = showAutoGrabGiftsDialog(context)
}
