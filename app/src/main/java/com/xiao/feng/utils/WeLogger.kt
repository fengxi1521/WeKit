package com.xiao.feng.utils

import android.util.Log
import com.xiao.feng.BuildConfig
import com.xiao.feng.constants.Preferences
import com.xiao.feng.utils.fs.KnownPaths
import com.xiao.feng.utils.fs.createDirsSafe
import java.io.FileWriter
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.div
import kotlin.math.min

object WeLogger {

    private const val TAG = BuildConfig.TAG

    private const val CHUNK_SIZE = 4000
    private const val MAX_CHUNKS = 200
    private const val QUEUE_CAPACITY = 2048
    private const val RESERVED_IMPORTANT_CAPACITY = 128
    private const val BATCH_SIZE = 64
    private const val FLUSH_TIMEOUT_MILLIS = 3000L

    private val timestampFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    private sealed interface WriteTask {
        data class Record(
            val level: String,
            val tag: String?,
            val msg: String,
            val throwable: Throwable?,
            val timestamp: LocalDateTime,
        ) : WriteTask

        class Flush(val completed: CountDownLatch) : WriteTask

        class Purge(val completed: CountDownLatch) : WriteTask
    }

    /**
     * A bounded queue keeps logging fire-and-forget even if storage is temporarily slow. A
     * dropped-record counter is emitted by the writer once it catches up, so loss is visible.
     */
    private val writeQueue = ArrayBlockingQueue<WriteTask>(QUEUE_CAPACITY, true)
    private val droppedRecords = AtomicLong()
    private val writerThread = Thread(::runWriter, "XiaoFeng-Logger").apply {
        isDaemon = true
        start()
    }

    private var writer: FileWriter? = null
    private var currentLogDate: LocalDate? = null

    // ========== File Logging Internals ==========

    private fun getOrRotateWriter(logDate: LocalDate): FileWriter? {
        if (writer != null && currentLogDate == logDate) return writer

        closeWriter()

        val logsDir = runCatching {
            (KnownPaths.moduleRoot / "logs").createDirsSafe()
        }.getOrNull() ?: return null

        // Clean up logs older than 3 days during rotation/initialization
        deleteOldLogs(logsDir)

        val logPath = logsDir / "xfeng-${dateFmt.format(logDate)}.log"

        return runCatching {
            FileWriter(logPath.toFile(), true).also {
                writer = it
                currentLogDate = logDate
            }
        }.getOrNull()
    }

    private fun closeWriter() {
        writer?.runCatching { close() }
        writer = null
        currentLogDate = null
    }

    /** 删除全部运行日志文件, 保留日志目录本身。必须在写线程里调用。 */
    private fun deleteRunLogFiles() {
        val logsDir = runCatching {
            (KnownPaths.moduleRoot / "logs").createDirsSafe()
        }.getOrNull() ?: return

        runCatching {
            logsDir.toFile().listFiles()?.forEach { file ->
                val name = file.name
                if (file.isFile && name.startsWith("xfeng-") && name.endsWith(".log")) file.delete()
            }
        }
    }

    private fun deleteOldLogs(logsDir: java.nio.file.Path) {
        runCatching {
            val thresholdDate = LocalDate.now().minusDays(3)
            val logFileRegex = Regex("""xfeng-(\d{4}-\d{2}-\d{2})\.log""")

            logsDir.toFile().listFiles()?.forEach { file ->
                val match = logFileRegex.matchEntire(file.name)
                if (match != null) {
                    val dateStr = match.groupValues[1]
                    val fileDate = runCatching { LocalDate.parse(dateStr, dateFmt) }.getOrNull()

                    // If the log file date is older than 3 days ago, delete it
                    if (fileDate != null && fileDate.isBefore(thresholdDate)) {
                        file.delete()
                    }
                }
            }
        }
    }

    private fun runWriter() {
        val batch = ArrayList<WriteTask>(BATCH_SIZE)

        while (!Thread.currentThread().isInterrupted) {
            val first = try {
                writeQueue.take()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            batch += first
            writeQueue.drainTo(batch, BATCH_SIZE - 1)

            var hasWrites = false
            batch.forEach { task ->
                when (task) {
                    is WriteTask.Record -> {
                        writeDroppedNotice(task.timestamp)
                        val written = writeRecord(task)
                        hasWrites = written || hasWrites
                        if (written && (task.level == "E" || task.level == "W" || task.level == "A")) {
                            flushWriter()
                            hasWrites = false
                        }
                    }

                    is WriteTask.Flush -> {
                        try {
                            writeDroppedNotice(LocalDateTime.now())
                            flushWriter()
                        } finally {
                            task.completed.countDown()
                        }
                        hasWrites = false
                    }

                    is WriteTask.Purge -> {
                        try {
                            closeWriter()
                            deleteRunLogFiles()
                        } finally {
                            task.completed.countDown()
                        }
                        hasWrites = false
                    }
                }
            }

            if (hasWrites) flushWriter()
            batch.clear()
        }
    }

    private fun writeRecord(record: WriteTask.Record): Boolean {
        // 运行痕迹清理/关闭日志时, 队列里残留的记录(以及并发写入者)也不能把文件重新建出来。
        if (!currentLogPolicy().persist) return false
        val w = getOrRotateWriter(record.timestamp.toLocalDate()) ?: return false
        return runCatching {
            w.write(buildString {
                append(timestampFmt.format(record.timestamp))
                append(' ')
                append(record.level)
                append('/')
                append(TAG)
                append(' ')
                append(record.tag)
                append(": ")
                append(record.msg)
                if (record.throwable != null) {
                    append('\n')
                    append(Log.getStackTraceString(record.throwable))
                }
            })
            w.write('\n'.code)
            true
        }.getOrElse {
            Log.e(TAG, "failed to write log file", it)
            false
        }
    }

    private fun writeDroppedNotice(timestamp: LocalDateTime) {
        val count = droppedRecords.getAndSet(0)
        if (count == 0L) return

        writeRecord(
            WriteTask.Record(
                level = "W",
                tag = "WeLogger",
                msg = "dropped $count log record(s) because the async queue was full or reserved for important logs",
                throwable = null,
                timestamp = timestamp,
            )
        )
    }

    private fun flushWriter() {
        writer?.runCatching { flush() }
    }

    /** 仅在 [recordFileLog] 已确认当前策略允许落盘后调用。 */
    private fun enqueue(record: WriteTask.Record) {
        val isImportant = record.level == "E" || record.level == "W" || record.level == "A"
        val hasRoom = isImportant || writeQueue.remainingCapacity() > RESERVED_IMPORTANT_CAPACITY
        if (!hasRoom || !writeQueue.offer(record)) {
            droppedRecords.incrementAndGet()
        }
    }

    private fun shouldPersistToFile(level: String): Boolean {
        val policy = currentLogPolicy()
        if (!policy.persist) return false
        // 日志降噪只丢文件里的普通记录, logcat 的输出保持不变。
        return !policy.reduced || level == "E" || level == "W" || level == "A"
    }

    private fun recordFileLog(level: String, tag: String?, msg: String, e: Throwable? = null) {
        // 先过策略再分配 Record / LocalDateTime, 避免关闭落盘时每条日志白做对象分配。
        if (!shouldPersistToFile(level)) return
        enqueue(WriteTask.Record(level, tag, msg, e, LocalDateTime.now()))
    }

    /**
     * 日志落盘策略。日志调用频率极高, 不能每条都去读 KvStore, 因此整条策略每秒重算一次。
     *
     * @property persist 是否允许写文件
     * @property reduced 是否只保留 W/E/A 三个级别
     */
    private class LogPolicy(val persist: Boolean, val reduced: Boolean)

    private const val LOG_POLICY_TTL_NANOS = 1_000_000_000L

    @Volatile
    private var logPolicy = LogPolicy(persist = true, reduced = false)
    @Volatile
    private var logPolicyReadAtNanos = 0L

    private fun readLogPolicy(): LogPolicy {
        val runLog = Preferences.runLog
        val guard = Preferences.protectionGuard
        val diagnostic = Preferences.protectionDiagnostic
        // 防护检测的「运行痕迹」会彻底停掉文件日志, 但诊断模式是排查时的强制恢复。
        val persist = runLog && (!guard || diagnostic || !Preferences.protectionTraceCleanup)
        val reduced = guard && Preferences.protectionLogReduction && !diagnostic
        return LogPolicy(persist, reduced)
    }

    private fun currentLogPolicy(): LogPolicy {
        val now = System.nanoTime()
        if (now - logPolicyReadAtNanos < LOG_POLICY_TTL_NANOS) return logPolicy
        // 时间戳先于实际读取更新, 避免 KvStore 初始化期间由日志触发的递归读取。
        logPolicyReadAtNanos = now
        // 共享标记文件优先: 小程序 / xweb 等辅助进程可能读不到 Room 偏好, 但都能看到同一个文件。
        if (logWriteDisabledMarker?.exists() == true) {
            logPolicy = LogPolicy(persist = false, reduced = false)
            return logPolicy
        }
        // 读取失败时按"关闭"处理: 辅助进程读不到偏好库时, 宁可少记日志, 也不能让用户关了还在写。
        logPolicy = runCatching { readLogPolicy() }
            .getOrElse { LogPolicy(persist = false, reduced = false) }
        return logPolicy
    }

    @Volatile
    private var cachedLogMarker: java.io.File? = null

    private val logWriteDisabledMarker: java.io.File?
        get() {
            cachedLogMarker?.let { return it }
            val marker = runCatching {
                (KnownPaths.moduleRoot / "logs").createDirsSafe()
                    .resolve(".run_log_disabled").toFile()
            }.getOrNull()
            if (marker != null) cachedLogMarker = marker
            return marker
        }

    /**
     * 把当前策略写进共享标记文件并刷新缓存。
     *
     * 偏好读取失败时直接返回: 否则辅助进程会误建标记文件, 把整个模块的文件日志全部关掉。
     */
    fun syncLogWritePolicy() {
        val policy = runCatching { readLogPolicy() }.getOrNull() ?: return
        runCatching {
            val marker = logWriteDisabledMarker ?: return@runCatching
            if (policy.persist) marker.delete() else marker.createNewFile()
        }
        logPolicy = policy
        logPolicyReadAtNanos = System.nanoTime()
    }

    /**
     * 设置运行日志开关。除写入偏好外还维护共享标记文件, 让读不到偏好库的辅助进程也能立即停止写日志。
     */
    fun setRunLogEnabled(enabled: Boolean) {
        Preferences.runLog = enabled
        syncLogWritePolicy()
    }

    /** 防护检测「日志降噪」: 只保留 W/E/A, 其余记录仍然进 logcat 但不落文件。 */
    fun setLogReductionEnabled(enabled: Boolean) {
        Preferences.protectionLogReduction = enabled
        syncLogWritePolicy()
    }

    /** 防护检测「诊断模式」: 临时恢复完整日志, 同时覆盖日志降噪与运行痕迹清理。 */
    fun setDiagnosticModeEnabled(enabled: Boolean) {
        Preferences.protectionDiagnostic = enabled
        syncLogWritePolicy()
    }

    /** 防护检测「运行痕迹」: 打开后不再落任何运行日志, 并立即清理已有文件。 */
    fun setTraceCleanupEnabled(enabled: Boolean) {
        Preferences.protectionTraceCleanup = enabled
        syncLogWritePolicy()
        if (enabled) purgeLogFiles()
    }

    /**
     * 删除全部运行日志文件并关闭当前句柄, 保留日志目录与共享标记文件。
     *
     * 清理排在写队列末尾, 保证先前排队的记录已经落盘、也不会被残留句柄重新写回到已删除的文件。
     */
    fun purgeLogFiles() {
        if (Thread.currentThread() === writerThread) {
            closeWriter()
            deleteRunLogFiles()
            return
        }

        val completed = CountDownLatch(1)
        val task = WriteTask.Purge(completed)
        val enqueued = try {
            writeQueue.offer(task, FLUSH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!enqueued) {
            Log.w(TAG, "timed out while enqueueing log purge task")
            return
        }

        try {
            completed.await(FLUSH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** 主进程启动时把持久化的开关同步到共享标记, 兼容升级前已关闭日志的用户。 */
    fun reconcileLogWritePolicy() = syncLogWritePolicy()

    /**
     * Wait for all records currently queued, then flush the active writer. This is intentionally
     * blocking because it is used at explicit synchronization points such as crash handling and
     * before the log viewer reads the current file; normal log calls never wait for the writer.
     */
    fun flush() {
        if (Thread.currentThread() === writerThread) {
            writeDroppedNotice(LocalDateTime.now())
            flushWriter()
            return
        }

        val completed = CountDownLatch(1)
        val barrier = WriteTask.Flush(completed)
        val enqueued = try {
            writeQueue.offer(barrier, FLUSH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!enqueued) {
            Log.w(TAG, "timed out while enqueueing log flush barrier")
            return
        }

        val finished = try {
            completed.await(FLUSH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            Log.w(TAG, "timed out while flushing log queue")
        }
    }

    // ========== File Logging: public accessors (for the log viewer UI) ==========

    /** The directory run logs are written to (`filesDir/xfeng/logs`), created on first access. */
    val logsDir: java.nio.file.Path?
        get() = runCatching { (KnownPaths.moduleRoot / "logs").createDirsSafe() }.getOrNull()

    /**
     * All run-log files (`xfeng-yyyy-MM-dd.log`), newest first. Flushes the active writer first so
     * the current day's file reflects the latest entries before the UI reads it.
     */
    val allLogFiles: List<java.nio.file.Path>
        get() {
            flush()
            val dir = logsDir ?: return emptyList()
            val regex = Regex("""xfeng-\d{4}-\d{2}-\d{2}\.log""")
            return runCatching {
                dir.toFile().listFiles()
                    ?.filter { it.isFile && regex.matches(it.name) }
                    ?.sortedByDescending { it.name }
                    ?.map { it.toPath() }
                    ?: emptyList()
            }.getOrDefault(emptyList())
        }

    // ========== Tag + String ==========

    fun e(tag: String?, msg: String) {
        Log.e(TAG, "$tag: $msg")
        recordFileLog("E", tag, msg)
    }

    fun w(tag: String?, msg: String) {
        Log.w(TAG, "$tag: $msg")
        recordFileLog("W", tag, msg)
    }

    fun i(tag: String?, msg: String) {
        Log.i(TAG, "$tag: $msg")
        recordFileLog("I", tag, msg)
    }

    fun d(tag: String?, msg: String) {
        Log.d(TAG, "$tag: $msg")
        recordFileLog("D", tag, msg)
    }

    fun v(tag: String?, msg: String) {
        Log.v(TAG, "$tag: $msg")
        recordFileLog("V", tag, msg)
    }

    // ========== Tag + String + Throwable ==========

    fun e(tag: String?, msg: String, e: Throwable) {
        Log.e(TAG, "$tag: $msg", e)
        recordFileLog("E", tag, msg, e)
    }

    fun w(tag: String?, msg: String, e: Throwable) {
        Log.w(TAG, "$tag: $msg", e)
        recordFileLog("W", tag, msg, e)
    }

    fun i(tag: String?, msg: String, e: Throwable) {
        Log.i(TAG, "$tag: $msg", e)
        recordFileLog("I", tag, msg, e)
    }

    fun d(tag: String?, msg: String, e: Throwable) {
        Log.d(TAG, "$tag: $msg", e)
        recordFileLog("D", tag, msg, e)
    }

    fun v(tag: String?, msg: String, e: Throwable) {
        Log.v(TAG, "$tag: $msg", e)
        recordFileLog("V", tag, msg, e)
    }

    // ========== Stack Trace ==========

    val currentStackTrace: String
        get() {
            return Thread.currentThread().stackTrace
                .drop(2) // drop getStackTrace + this function
                .joinToString(separator = "\n") { element ->
                    "at ${element.className}.${element.methodName}(${element.fileName}:${element.lineNumber})"
                }
        }

    // ========== Chunked ==========

    fun logChunked(priority: Int, tag: String, msg: String) {
        val level = priority.toPriorityChar()
        if (msg.length <= CHUNK_SIZE) {
            Log.println(priority, TAG, "$tag: $msg")
            recordFileLog(level, tag, msg)
            return
        }

        val len = msg.length
        val chunkCount = (len + CHUNK_SIZE - 1) / CHUNK_SIZE
        if (chunkCount > MAX_CHUNKS) {
            val head = msg.substring(0, CHUNK_SIZE)
            val headMsg = "[chunked] too long ($len chars, $chunkCount chunks). head:\n$head"
            val truncMsg = "[chunked] truncated. consider writing to file for full dump."
            Log.println(priority, TAG, "$tag: $headMsg")
            Log.println(priority, TAG, "$tag: $truncMsg")
            recordFileLog(level, tag, headMsg)
            recordFileLog(level, tag, truncMsg)
            return
        }

        var i = 0
        var part = 1
        while (i < len) {
            val end = min(i + CHUNK_SIZE, len)
            val chunk = msg.substring(i, end)
            val partMsg = "[part $part/$chunkCount] $chunk"
            Log.println(priority, TAG, "$tag: $partMsg")
            recordFileLog(level, tag, partMsg)
            i += CHUNK_SIZE
            part++
        }
    }

    fun logChunkedI(tag: String, msg: String) = logChunked(Log.INFO, tag, msg)
    fun logChunkedD(tag: String, msg: String) = logChunked(Log.DEBUG, tag, msg)

    // ========== Helpers ==========

    private fun Int.toPriorityChar(): String = when (this) {
        Log.VERBOSE -> "V"
        Log.DEBUG -> "D"
        Log.INFO -> "I"
        Log.WARN -> "W"
        Log.ERROR -> "E"
        Log.ASSERT -> "A"
        else -> "?"
    }
}
