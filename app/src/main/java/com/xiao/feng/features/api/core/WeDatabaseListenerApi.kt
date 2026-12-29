package com.xiao.feng.features.api.core

import android.annotation.SuppressLint
import android.content.ContentValues
import com.tencent.wcdb.database.SQLiteDatabase
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.toClass
import com.xiao.feng.R
import com.xiao.feng.constants.Preferences
import com.xiao.feng.constants.WeChatVersions
import com.xiao.feng.features.core.ApiFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.utils.HostInfo
import com.xiao.feng.utils.TargetProcess
import com.xiao.feng.utils.TargetProcesses
import com.xiao.feng.utils.WeLogger
import java.util.concurrent.CopyOnWriteArrayList

@SuppressLint("DiscouragedApi")
object WeDatabaseListenerApi : ApiFeature() {

    override val technicalId = "数据库监听服务"
    override val nameRes = R.string.feature_we_database_listener_api_name
    override val categoryIds = listOf(FeatureCategoryIds.API)
    override val descriptionRes = R.string.feature_we_database_listener_api_description

    /**
     * 宿主在后台时, 新消息由 :push 进程接收并写入消息库; 只在主进程挂钩会完全漏掉后台消息。
     * 监听器本身在各功能里按持久化开关门控, 因此这里可以常驻两个进程。
     */
    override val targetProcesses = setOf(TargetProcess.MAIN, TargetProcess.PUSH)

    fun interface IInsertListener {
        fun onInsert(table: String, values: ContentValues)
    }

    fun interface IUpdateListener {
        fun onUpdate(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?, conflictAlgorithm: Int)
    }

    fun interface IQueryListener {
        fun onQuery(sql: String): String?
    }

    fun interface IDeleteListener {
        fun onDelete(table: String, whereClause: String?, whereArgs: Array<String>?)
    }

    private const val TAG = "WeDatabaseListenerApi"

    private val insertListeners = CopyOnWriteArrayList<IInsertListener>()
    private val updateListeners = CopyOnWriteArrayList<IUpdateListener>()
    private val queryListeners = CopyOnWriteArrayList<IQueryListener>()
    private val deleteListeners = CopyOnWriteArrayList<IDeleteListener>()

    fun addListener(listener: Any) {
        if (listener is IInsertListener) {
            insertListeners.add(listener)
        }
        if (listener is IUpdateListener) {
            updateListeners.add(listener)
        }
        if (listener is IQueryListener) {
            queryListeners.add(listener)
        }
        if (listener is IDeleteListener) {
            deleteListeners.add(listener)
        }
    }

    fun removeListener(listener: Any) {
        if (listener is IInsertListener) {
            insertListeners.remove(listener)
        }
        if (listener is IUpdateListener) {
            updateListeners.remove(listener)
        }
        if (listener is IQueryListener) {
            queryListeners.remove(listener)
        }
        if (listener is IDeleteListener) {
            deleteListeners.remove(listener)
        }
    }

    override fun onEnable() {
        hookDatabaseInsert()
        hookDatabaseUpdate()
        hookDatabaseDelete()
        hookDatabaseQuery()
    }

    override fun onDisable() {
        insertListeners.clear()
        updateListeners.clear()
        queryListeners.clear()
        deleteListeners.clear()
    }

    // ==================== 私有辅助方法 ====================

    private fun formatArgs(args: Array<out Any?>): String {
        return args.mapIndexed { index, arg ->
            "arg[$index](${arg?.javaClass?.simpleName ?: "null"})=$arg"
        }.joinToString(", ")
    }

    private fun logWithStack(
        methodName: String,
        table: String,
        args: Array<out Any?>,
        result: Any? = null
    ) {
        if (!Preferences.verboseLog) return

        val argsInfo = formatArgs(args)
        val resultStr = if (result != null) ", result=$result" else ""
        val stackStr = ", stack=${WeLogger.currentStackTrace}"

        WeLogger.logChunkedD(TAG, "[$methodName] table=$table$resultStr, args=[$argsInfo]$stackStr")
    }

    // ==================== Insert Hook ====================

    /**
     * 防护检测「钩子收敛」。关闭时入库分发与引入防护检测之前完全一致; 开启后才跳过同一条插入的
     * 重复分发与每条消息的诊断日志。
     */
    @Volatile
    private var insertConvergence = false

    @Volatile
    private var insertConvergenceReadAtNanos = 0L

    private fun isInsertConvergenceEnabled(): Boolean {
        val now = System.nanoTime()
        if (now - insertConvergenceReadAtNanos < 1_000_000_000L) return insertConvergence
        // 时间戳先于实际读取更新, 避免偏好初始化期间由入库回调触发的递归读取。
        insertConvergenceReadAtNanos = now
        insertConvergence = runCatching {
            Preferences.protectionGuard && Preferences.protectionHookConvergence
        }.getOrDefault(false)
        return insertConvergence
    }

    // compat 与常规 SQLiteDatabase 会对同一条插入各分发一次, 两次回调几乎必然背靠背发生在同一线程,
    // 且传入同一个 ContentValues 实例 (宿主每插一行都会新建一个), 因此按实例 + 时间窗去重是安全的。
    private const val DUPLICATE_DISPATCH_WINDOW_NANOS = 50_000_000L

    private class InsertDispatch(
        val threadId: Long,
        val table: String,
        val valuesIdentity: Int,
        val atNanos: Long,
    )

    @Volatile
    private var lastInsertDispatch: InsertDispatch? = null

    private fun isDuplicateInsert(table: String, values: ContentValues): Boolean {
        val now = System.nanoTime()
        val threadId = Thread.currentThread().id
        val valuesIdentity = System.identityHashCode(values)
        val last = lastInsertDispatch
        lastInsertDispatch = InsertDispatch(threadId, table, valuesIdentity, now)
        return last != null &&
            last.threadId == threadId &&
            last.table == table &&
            last.valuesIdentity == valuesIdentity &&
            now - last.atNanos < DUPLICATE_DISPATCH_WINDOW_NANOS
    }

    private fun hookDatabaseInsert() {
        hookInsertOn("com.tencent.wcdb.database.SQLiteDatabase")
        // 部分版本的消息(尤其 appmsg/引用)走 compat 实现, 两个类都挂上; 防护检测开启「钩子收敛」后
        // 由 [isDuplicateInsert] 统一去重, 关闭时仍交给各功能自己去重。
        runCatching { hookInsertOn("com.tencent.wcdb.compat.SQLiteDatabase") }
            .onFailure { WeLogger.w(TAG, "compat insert hook failed", it) }
    }

    private fun hookInsertOn(className: String) {
        className.toClass().reflekt()
            .firstMethod {
                name = "insertWithOnConflict"
                parameters(String::class, String::class, ContentValues::class, Int::class)
            }.hookAfter {
                val table = args[0] as String
                val values = args[2] as ContentValues
                dispatchInsert(table, values, args, result)
            }
    }

    private fun dispatchInsert(
        table: String,
        values: ContentValues,
        args: Array<Any?>,
        result: Any?,
    ) {
        try {
            val convergence = isInsertConvergenceEnabled()
            if (convergence && isDuplicateInsert(table, values)) return

            // 诊断: 记录应用消息 (含引用) 的入库, 用于确认引用消息是否进入当前进程。
            // 收敛模式下这条日志只在详细日志开关打开时才做: 每条 appmsg 都拼字符串 + 写 logcat 太贵。
            if (table == "message" && (!convergence || Preferences.verboseLog)) {
                val type = values.getAsInteger("type") ?: -1
                val content = values.getAsString("content")
                val hasRefer = content?.contains("<refermsg") == true
                if (type == 49 || hasRefer) {
                    WeLogger.i(
                        "MessageInsert",
                        "appmsg type=$type talker=${values.getAsString("talker")} " +
                            "isSend=${values.getAsInteger("isSend")} " +
                            "hasRefer=$hasRefer " +
                            "process=${TargetProcesses.currentType}",
                    )
                }
            }

            if (insertListeners.isEmpty()) return

            logWithStack("Insert", table, args, result)
            // 各功能彼此独立: 一个监听器抛异常不能带走后面的监听器。
            insertListeners.forEach { listener ->
                try {
                    listener.onInsert(table, values)
                } catch (e: Throwable) {
                    WeLogger.e(TAG, "insert listener ${listener.javaClass.name} failed", e)
                }
            }
        } catch (e: Throwable) {
            WeLogger.e(TAG, "Insert dispatch failed", e)
        }
    }

    // ==================== Update Hook ====================

    private fun hookDatabaseUpdate() {
        listOf(
            "com.tencent.wcdb.compat.SQLiteDatabase", "com.tencent.wcdb.database.SQLiteDatabase"
        ).forEach { className ->
            className.toClass().reflekt()
                .firstMethod {
                    name = "updateWithOnConflict"
                    parameters(
                        String::class,
                        ContentValues::class,
                        String::class,
                        Array<String>::class,
                        Int::class
                    )
                }
                .hookBefore {
                    try {
                        if (updateListeners.isEmpty()) return@hookBefore

                        val table = args[0] as String
                        val values = args[1] as ContentValues
                        val whereClause = args[2] as String?

                        @Suppress("UNCHECKED_CAST")
                        val whereArgs = args[3] as Array<String>?
                        val conflictAlgorithm = args[4] as Int

                        logWithStack("Update", table, args)

                        updateListeners.forEach { it.onUpdate(table, values, whereClause, whereArgs, conflictAlgorithm) }
                    } catch (e: Throwable) {
                        WeLogger.e(TAG, "update dispatch failed", e)
                    }
                }
        }
    }

    // ==================== Delete Hook ====================

    private fun hookDatabaseDelete() {
        listOf(
            "com.tencent.wcdb.database.SQLiteDatabase", "com.tencent.wcdb.compat.SQLiteDatabase"
        ).forEach { className ->
            runCatching {
                className.toClass().reflekt()
                    .firstMethod {
                        name = "delete"
                        parameterCount = 3
                    }
                    .hookBefore {
                        if (deleteListeners.isEmpty()) return@hookBefore

                        val table = args[0] as? String ?: return@hookBefore
                        val whereArgs = (args[2] as? Array<*>)?.mapNotNull { it as? String }?.toTypedArray()

                        logWithStack("Delete", table, args)

                        try {
                            deleteListeners.forEach { it.onDelete(table, args[1] as? String, whereArgs) }
                        } catch (e: Throwable) {
                            WeLogger.e(TAG, "delete dispatch failed", e)
                        }
                    }
            }.onFailure { WeLogger.w(TAG, "delete hook failed on $className", it) }
        }
    }

    // ==================== Query Hook ====================

    private fun hookDatabaseQuery() {
        val isPlay = HostInfo.isHostGooglePlay
        val version = HostInfo.versionCode
        val isNewVersion = !isPlay && version >= WeChatVersions.MM_8_0_43 || isPlay && version >= WeChatVersions.MM_8_0_48_PLAY

        if (isNewVersion) {
            hookNewQueryMethod()
        } else {
            hookOldQueryMethod()
        }
    }

    private fun hookNewQueryMethod() {
        com.tencent.wcdb.compat.SQLiteDatabase::class.reflekt()
            .firstMethod {
                name = "rawQuery"
                parameters(String::class, Array<Any>::class)
            }
            .hookBefore {
                try {
                    if (queryListeners.isEmpty()) return@hookBefore

                    val sql = args[0] as? String ?: return@hookBefore
                    var currentSql = sql

                    logWithStack("rawQuery", "N/A", args)

                    queryListeners.forEach { listener ->
                        listener.onQuery(currentSql)?.let { currentSql = it }
                    }

                    if (currentSql != sql) {
                        args[0] = currentSql
                        if (Preferences.verboseLog)
                            WeLogger.d(
                                TAG,
                                "[rawQuery] SQL modified: $sql -> $currentSql, stack=${WeLogger.currentStackTrace}"
                            )
                    }
                } catch (e: Throwable) {
                    WeLogger.e(TAG, "New version query dispatch failed", e)
                }
            }
    }

    private fun hookOldQueryMethod() {
        SQLiteDatabase::class.reflekt().firstMethod {
            name = "rawQueryWithFactory"
            parameterCount = 5
        }.hookBefore {
            try {
                if (queryListeners.isEmpty()) return@hookBefore

                val sql = args[1] as? String ?: return@hookBefore
                var currentSql = sql

                logWithStack(
                    "rawQueryWithFactory",
                    args[3] as? String ?: "N/A",
                    args
                )

                queryListeners.forEach { listener ->
                    listener.onQuery(currentSql)?.let { currentSql = it }
                }

                if (currentSql != sql) {
                    args[1] = currentSql
                    if (Preferences.verboseLog)
                        WeLogger.d(
                            TAG,
                            "[rawQueryWithFactory] SQL modified: $sql -> $currentSql, stack=${WeLogger.currentStackTrace}"
                        )
                }
            } catch (e: Throwable) {
                WeLogger.e(TAG, "Old version query dispatch failed", e)
            }
        }
    }
}
