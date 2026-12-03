package com.xiao.feng.features.items.chat.ai

import java.util.concurrent.ConcurrentHashMap

/**
 * 记录最近抢到红包的群, 供「仅抢红包后接话」判断某个群是否刚抢过红包。
 *
 * 抢红包和消息入库通常由同一个进程处理 (主进程或 :push), 因此只保存在进程内即可。
 */
object RedPacketGrabTracker {

    private val lastGrabAt = ConcurrentHashMap<String, Long>()

    fun record(talker: String) {
        if (talker.isNotEmpty()) lastGrabAt[talker] = System.currentTimeMillis()
    }

    fun hasRecentGrab(talker: String, windowMillis: Long): Boolean {
        val at = lastGrabAt[talker] ?: return false
        if (System.currentTimeMillis() - at > windowMillis) {
            lastGrabAt.remove(talker)
            return false
        }
        return true
    }
}
