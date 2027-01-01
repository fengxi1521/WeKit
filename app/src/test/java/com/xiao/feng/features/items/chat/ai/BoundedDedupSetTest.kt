package com.xiao.feng.features.items.chat.ai

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BoundedDedupSetTest {

    @Test
    fun `evicts oldest inserted key on overflow`() {
        val set = BoundedDedupSet<String>(3)
        assertTrue(set.add("a"))
        assertTrue(set.add("b"))
        assertTrue(set.add("c"))
        // 重复键不插入也不占新名额
        assertFalse(set.add("b"))

        // 插入 d 挤掉最早的 a, b/c/d 仍在
        assertTrue(set.add("d"))
        assertFalse(set.add("b"))
        assertFalse(set.add("c"))
        assertFalse(set.add("d"))

        // 重新插入已淘汰的 a 返回 true, 并挤掉当前最老的 b -> {c, d, a}
        assertTrue(set.add("a"))
        // b 已不在返回 true, 插入 b 挤掉当前最老的 c -> {d, a, b}
        assertTrue(set.add("b"))
        // 以下三个返回 false 且不改顺序, 精确验证存活集合正好是 {d, a, b}
        assertFalse(set.add("d"))
        assertFalse(set.add("a"))
        assertFalse(set.add("b"))
    }

    @Test
    fun `clear empties all tracked keys`() {
        val set = BoundedDedupSet<Int>(2)
        assertTrue(set.add(1))
        assertTrue(set.add(2))
        set.clear()
        assertTrue(set.add(1))
        assertTrue(set.add(2))
    }

    @Test
    fun `concurrent additions of non evicted keys admit each key only once`() {
        val threadCount = 8
        val perThreadPrivate = 25
        val sharedKeys = 50
        val expectedDistinct = threadCount * perThreadPrivate + sharedKeys
        val set = BoundedDedupSet<Int>(1000)
        val admitted = AtomicInteger(0)
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threadCount)
        val executor = Executors.newFixedThreadPool(threadCount)
        try {
            for (t in 0 until threadCount) {
                executor.execute {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        val base = t * perThreadPrivate
                        for (i in base until base + perThreadPrivate) {
                            if (set.add(i)) admitted.incrementAndGet()
                        }
                        for (i in 10_000 until 10_000 + sharedKeys) {
                            if (set.add(i)) admitted.incrementAndGet()
                        }
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(10, TimeUnit.SECONDS), "worker threads timed out")
        } finally {
            executor.shutdownNow()
        }
        assertEquals(expectedDistinct, admitted.get())
    }

    @Test
    fun `clear after concurrent churn leaves set clean and reusable`() {
        val set = BoundedDedupSet<String>(8)
        val results = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(8)
        val executor = Executors.newFixedThreadPool(8)
        try {
            for (t in 0 until 8) {
                val prefix = "t$t-"
                executor.execute {
                    try {
                        startGate.await(5, TimeUnit.SECONDS)
                        for (i in 0 until 50) {
                            val key = "$prefix${i % 4}"
                            results.add(key to set.add(key))
                        }
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(10, TimeUnit.SECONDS), "worker threads timed out")
        } finally {
            executor.shutdownNow()
        }
        // 32 个键总容量不超 8 时随时在淘汰, 这里只断言 clear 后状态干净可复用
        set.clear()
        for (i in 0 until 8) assertTrue(set.add("after-clear-$i"))
        assertFalse(set.add("after-clear-0"))
    }
}
