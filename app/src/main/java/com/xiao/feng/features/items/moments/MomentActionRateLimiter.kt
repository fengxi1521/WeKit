package com.xiao.feng.features.items.moments

import com.xiao.feng.features.api.ui.WeMomentsApi

/**
 * Serializes a Moments action together with its minimum spacing from the previous sent action.
 *
 * The lock is held across both the pacing sleep and [block] so concurrent callers cannot compute
 * delays from the same `lastActionSentAt` and end up sending closer together than [actionIntervalMs].
 * As before, only a result with `sent == true` advances the last-sent timestamp.
 */
class MomentActionRateLimiter {

    private val actionLock = Any()
    private var lastActionSentAt = 0L

    fun run(
        actionIntervalMs: Long,
        block: () -> WeMomentsApi.ActionResult,
    ): WeMomentsApi.ActionResult = synchronized(actionLock) {
        if (actionIntervalMs > 0L) {
            val wait = actionIntervalMs - (System.currentTimeMillis() - lastActionSentAt)
            if (wait > 0L) Thread.sleep(wait)
        }
        val result = block()
        if (result.sent) lastActionSentAt = System.currentTimeMillis()
        result
    }
}
