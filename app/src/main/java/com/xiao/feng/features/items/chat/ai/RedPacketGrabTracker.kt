package com.xiao.feng.features.items.chat.ai

import java.util.concurrent.ConcurrentHashMap

/**
 * 记录最近抢到红包的群, 供「仅抢红包后接话」判断某个群是否刚抢过红包。
 *
 * 抢红包和消息入库通常由同一个进程处理 (主进程或 :push), 因此只保存在进程内即可。
 */
object RedPacketGrabTracker {

    /** 抢到红包后的有效窗口: 10 分钟。 */
    private const val WINDOW_MILLIS = 10 * 60 * 1000L

    private val lastGrabAt = ConcurrentHashMap<String, Long>()

    fun record(talker: String) {
        if (talker.isNotEmpty()) lastGrabAt[talker] = System.currentTimeMillis()
    }

    fun hasRecentGrab(talker: String): Boolean {
        val at = lastGrabAt[talker] ?: return false
        if (System.currentTimeMillis() - at > WINDOW_MILLIS) {
            lastGrabAt.remove(talker)
            return false
        }
        return true
    }
}
