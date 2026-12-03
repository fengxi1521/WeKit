package com.xiao.feng.features.items.chat.ai

import com.xiao.feng.data.KvStore
import org.json.JSONObject

/**
 * 记录最近抢到红包的群, 供「抢红包后 AI 接话」判断某个群是否刚抢过红包。
 *
 * 抢红包和消息入库可能落在不同进程 (主进程 / :push), 因此时间戳持久化到 KvStore,
 * 跨进程读取。
 */
object RedPacketGrabTracker {

    private const val KEY = "red_packet_last_grabs"

    /** 只保留 24 小时内的记录, 防止这条 JSON 无限增长。 */
    private const val RETENTION_MILLIS = 24 * 60 * 60 * 1000L

    fun record(talker: String) {
        if (talker.isEmpty()) return
        val now = System.currentTimeMillis()
        val map = load()
        map[talker] = now
        map.entries.removeAll { now - it.value > RETENTION_MILLIS }
        val json = JSONObject()
        map.forEach { (key, value) -> json.put(key, value) }
        KvStore.putString(KEY, json.toString())
    }

    fun hasRecentGrab(talker: String, windowMillis: Long): Boolean {
        if (talker.isEmpty()) return false
        val at = load()[talker] ?: return false
        return System.currentTimeMillis() - at <= windowMillis
    }

    private fun load(): MutableMap<String, Long> {
        val raw = KvStore.getString(KEY) ?: return mutableMapOf()
        return runCatching {
            val json = JSONObject(raw)
            buildMap {
                json.keys().forEach { key ->
                    put(key, json.optLong(key))
                }
            }.toMutableMap()
        }.getOrDefault(mutableMapOf())
    }
}
