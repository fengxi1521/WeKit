package com.xiao.feng.features.api.core

import android.annotation.SuppressLint
import android.content.ContentValues
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.toClass
import com.xiao.feng.R
import com.xiao.feng.constants.Preferences
import com.xiao.feng.features.core.ApiFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.utils.TargetProcess
import com.xiao.feng.utils.TargetProcesses
import com.xiao.feng.utils.WeLogger
import java.util.concurrent.ConcurrentHashMap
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
    private const val APPMSG_TYPE = 49

    private val insertListeners = CopyOnWriteArrayList<IInsertListener>()
    private val insertListenersByTable = ConcurrentHashMap<String, CopyOnWriteArrayList<IInsertListener>>()
    private val updateListeners = CopyOnWriteArrayList<IUpdateListener>()
    private val updateListenersByTable = ConcurrentHashMap<String, CopyOnWriteArrayList<IUpdateListener>>()
    private val queryListeners = CopyOnWriteArrayList<IQueryListener>()
    private val deleteListeners = CopyOnWriteArrayList<IDeleteListener>()
    private val deleteListenersByTable = ConcurrentHashMap<String, CopyOnWriteArrayList<IDeleteListener>>()

    // ==================== Typed listener registration ====================

    fun addInsertListener(listener: IInsertListener, tables: Set<String>? = null) {
        if (tables == null) insertListeners.addIfAbsent(listener)
        else addToBuckets(insertListenersByTable, listener, tables)
    }

    fun removeInsertListener(listener: IInsertListener) {
        insertListeners.remove(listener)
        removeFromBuckets(insertListenersByTable, listener)
    }

    fun addUpdateListener(listener: IUpdateListener, tables: Set<String>? = null) {
        if (tables == null) updateListeners.addIfAbsent(listener)
        else addToBuckets(updateListenersByTable, listener, tables)
    }

    fun removeUpdateListener(listener: IUpdateListener) {
        updateListeners.remove(listener)
        removeFromBuckets(updateListenersByTable, listener)
    }

    fun addDeleteListener(listener: IDeleteListener, tables: Set<String>? = null) {
        if (tables == null) deleteListeners.addIfAbsent(listener)
        else addToBuckets(deleteListenersByTable, listener, tables)
    }

    fun removeDeleteListener(listener: IDeleteListener) {
        deleteListeners.remove(listener)
        removeFromBuckets(deleteListenersByTable, listener)
    }

    fun addQueryListener(listener: IQueryListener) {
        queryListeners.addIfAbsent(listener)
    }

    fun removeQueryListener(listener: IQueryListener) {
        queryListeners.remove(listener)
    }

    private fun <T> addToBuckets(map: ConcurrentHashMap<String, CopyOnWriteArrayList<T>>, listener: T, tables: Set<String>) {
        for (table in tables) {
            map.getOrPut(table) { CopyOnWriteArrayList() }.addIfAbsent(listener)
        }
    }

    private fun <T> removeFromBuckets(map: ConcurrentHashMap<String, CopyOnWriteArrayList<T>>, listener: T) {
        map.entries.forEach { (table, bucket) ->
            bucket.remove(listener)
            if (bucket.isEmpty()) map.remove(table, bucket)
        }
    }

    // ==================== Compatibility registration ====================

    /**
     * Legacy untyped entry point kept for callers that pass an object implementing multiple listener
     * interfaces or are dynamically typed. Prefer the typed addXxxListener methods with table hints.
     */
    fun addListener(listener: Any) {
        if (listener is IInsertListener) addInsertListener(listener)
        if (listener is IUpdateListener) addUpdateListener(listener)
        if (listener is IQueryListener) addQueryListener(listener)
        if (listener is IDeleteListener) addDeleteListener(listener)
    }

    fun removeListener(listener: Any) {
        if (listener is IInsertListener) removeInsertListener(listener)
        if (listener is IUpdateListener) removeUpdateListener(listener)
        if (listener is IQueryListener) removeQueryListener(listener)
        if (listener is IDeleteListener) removeDeleteListener(listener)
    }

    override fun onEnable() {
        hookDatabaseInsert()
        hookDatabaseUpdate()
        hookDatabaseDelete()
        hookDatabaseQuery()
    }

    override fun onDisable() {
        insertListeners.clear()
        insertListenersByTable.clear()
        updateListeners.clear()
        updateListenersByTable.clear()
        queryListeners.clear()
        deleteListeners.clear()
        deleteListenersByTable.clear()
    }

    // ==================== Private helpers ====================

    private fun formatArgs(args: Array<out Any?>): String {
        return args.joinToString(", ") { arg ->
            "arg(${arg?.javaClass?.simpleName ?: "null"})=$arg"
        }
    }

    private fun logWithStack(methodName: String, table: String, args: Array<out Any?>) {
        if (!Preferences.verboseLog) return
        val argsInfo = formatArgs(args)
        val stackStr = WeLogger.currentStackTrace
        WeLogger.logChunkedD(TAG, "[$methodName] table=$table, args=[$argsInfo], stack=$stackStr")
    }

    // ==================== Insert Hook ====================

    /**
     * compat.SQLiteDatabase 内部同步调用 database.SQLiteDatabase 时, 同一次操作会嵌套触发两层 hook。
     * 用 ThreadLocal 重入深度识别最外层调用: before 递增、after 递减, 只在最外层分发一次。
     * 不依赖时间窗或 ContentValues 实例身份, 因此复用 ContentValues 连续写库也不会被误吞;
     * 该去重是分发正确性的一部分, 不依赖任何防护开关。
     */
    private val insertCallDepth = ThreadLocal.withInitial { 0 }
    private val outerInsertArgs = ThreadLocal<Array<Any?>>()
    private val updateCallDepth = ThreadLocal.withInitial { 0 }
    private val deleteCallDepth = ThreadLocal.withInitial { 0 }

    private fun hookDatabaseInsert() {
        hookInsertOn("com.tencent.wcdb.database.SQLiteDatabase")
        runCatching { hookInsertOn("com.tencent.wcdb.compat.SQLiteDatabase") }
            .onFailure { WeLogger.w(TAG, "compat insert hook failed", it) }
    }

    private fun hookInsertOn(className: String) {
        val method = className.toClass().reflekt()
            .firstMethod {
                name = "insertWithOnConflict"
                parameters(String::class, String::class, ContentValues::class, Int::class)
            }
        method.hookBefore {
            val depth = insertCallDepth.get() + 1
            insertCallDepth.set(depth)
            if (depth == 1) outerInsertArgs.set(args)
        }
        method.hookAfter {
            val depth = insertCallDepth.get() - 1
            if (depth <= 0) {
                insertCallDepth.remove()
                val outerArgs = outerInsertArgs.get()
                outerInsertArgs.remove()
                if (hasInsertListeners() && outerArgs != null) {
                    dispatchInsert(outerArgs[0] as String, outerArgs[2] as ContentValues, outerArgs)
                }
            } else {
                insertCallDepth.set(depth)
            }
        }
    }

    private fun hasInsertListeners(): Boolean =
        insertListeners.isNotEmpty() || insertListenersByTable.isNotEmpty()

    private fun dispatchInsert(table: String, values: ContentValues, args: Array<Any?>) {
        if (Preferences.verboseLog && table == "message") {
            val type = values.getAsInteger("type") ?: -1
            val content = values.getAsString("content")
            if (type == APPMSG_TYPE || content?.contains("<refermsg") == true) {
                WeLogger.d(
                    TAG,
                    "appmsg insert table=$table type=$type hasRefer=${content?.contains("<refermsg") == true} process=${TargetProcesses.currentType}",
                )
            }
        }

        logWithStack("Insert", table, args)
        insertListenersByTable[table]?.let { bucket ->
            for (listener in bucket) {
                runCatching { listener.onInsert(table, values) }
                    .onFailure { WeLogger.e(TAG, "insert listener failed on $table", it) }
            }
        }
        for (listener in insertListeners) {
            runCatching { listener.onInsert(table, values) }
                .onFailure { WeLogger.e(TAG, "insert listener failed on $table", it) }
        }
    }

    // ==================== Update Hook ====================

    private fun hookDatabaseUpdate() {
        listOf("com.tencent.wcdb.compat.SQLiteDatabase", "com.tencent.wcdb.database.SQLiteDatabase").forEach { className ->
            runCatching {
                val method = className.toClass().reflekt()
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
                method.hookBefore {
                    val depth = updateCallDepth.get() + 1
                    updateCallDepth.set(depth)
                    if (depth == 1 && hasUpdateListeners()) {
                        @Suppress("UNCHECKED_CAST")
                        val whereArgs = args[3] as Array<String>?
                        dispatchUpdate(
                            table = args[0] as String,
                            values = args[1] as ContentValues,
                            whereClause = args[2] as String?,
                            whereArgs = whereArgs,
                            conflictAlgorithm = args[4] as Int,
                            rawArgs = args,
                        )
                    }
                }
                method.hookAfter {
                    val depth = updateCallDepth.get() - 1
                    if (depth <= 0) updateCallDepth.remove() else updateCallDepth.set(depth)
                }
            }.onFailure { WeLogger.w(TAG, "update hook failed on $className", it) }
        }
    }

    private fun hasUpdateListeners(): Boolean =
        updateListeners.isNotEmpty() || updateListenersByTable.isNotEmpty()

    private fun dispatchUpdate(
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
        conflictAlgorithm: Int,
        rawArgs: Array<Any?>,
    ) {
        logWithStack("Update", table, rawArgs)
        updateListenersByTable[table]?.let { bucket ->
            for (listener in bucket) {
                runCatching { listener.onUpdate(table, values, whereClause, whereArgs, conflictAlgorithm) }
                    .onFailure { WeLogger.e(TAG, "update listener failed on $table", it) }
            }
        }
        for (listener in updateListeners) {
            runCatching { listener.onUpdate(table, values, whereClause, whereArgs, conflictAlgorithm) }
                .onFailure { WeLogger.e(TAG, "update listener failed on $table", it) }
        }
    }

    // ==================== Delete Hook ====================

    private fun hookDatabaseDelete() {
        listOf("com.tencent.wcdb.database.SQLiteDatabase", "com.tencent.wcdb.compat.SQLiteDatabase").forEach { className ->
            runCatching {
                val method = className.toClass().reflekt()
                    .firstMethod {
                        name = "delete"
                        parameterCount = 3
                    }
                method.hookBefore {
                    val depth = deleteCallDepth.get() + 1
                    deleteCallDepth.set(depth)
                    if (depth == 1 && hasDeleteListeners()) {
                        dispatchDelete(
                            table = args[0] as String,
                            whereClause = args[1] as String?,
                            whereArgs = (args[2] as Array<*>?)?.filterIsInstance<String>()?.toTypedArray(),
                            rawArgs = args,
                        )
                    }
                }
                method.hookAfter {
                    val depth = deleteCallDepth.get() - 1
                    if (depth <= 0) deleteCallDepth.remove() else deleteCallDepth.set(depth)
                }
            }.onFailure { WeLogger.w(TAG, "delete hook failed on $className", it) }
        }
    }

    private fun hasDeleteListeners(): Boolean =
        deleteListeners.isNotEmpty() || deleteListenersByTable.isNotEmpty()

    private fun dispatchDelete(
        table: String,
        whereClause: String?,
        whereArgs: Array<String>?,
        rawArgs: Array<Any?>,
    ) {
        logWithStack("Delete", table, rawArgs)
        deleteListenersByTable[table]?.let { bucket ->
            for (listener in bucket) {
                runCatching { listener.onDelete(table, whereClause, whereArgs) }
                    .onFailure { WeLogger.e(TAG, "delete listener failed on $table", it) }
            }
        }
        for (listener in deleteListeners) {
            runCatching { listener.onDelete(table, whereClause, whereArgs) }
                .onFailure { WeLogger.e(TAG, "delete listener failed on $table", it) }
        }
    }

    // ==================== Query Hook ====================

    private fun hookDatabaseQuery() {
        // 按解析到的结构选择查询入口: compat.SQLiteDatabase 存在 rawQuery(String, Object[]) 则挂新方法,
        // 否则回退到旧 rawQueryWithFactory 签名, 不做宿主版本号比较。
        val newMethod = runCatching {
            "com.tencent.wcdb.compat.SQLiteDatabase".toClass().reflekt().firstMethodOrNull {
                name = "rawQuery"
                parameters(String::class, Array<Any>::class)
            }
        }.getOrNull()

        if (newMethod != null) {
            newMethod.hookBefore {
                if (queryListeners.isNotEmpty()) {
                    val sql = args[0] as String
                    val rewritten = dispatchQuery(sql, "rawQuery", args)
                    if (rewritten != sql) args[0] = rewritten
                }
            }
        } else {
            runCatching {
                "com.tencent.wcdb.database.SQLiteDatabase".toClass().reflekt()
                    .firstMethod {
                        name = "rawQueryWithFactory"
                        parameterCount = 5
                    }.hookBefore {
                        if (queryListeners.isNotEmpty()) {
                            val sql = args[1] as String
                            val rewritten = dispatchQuery(sql, "rawQueryWithFactory", args)
                            if (rewritten != sql) args[1] = rewritten
                        }
                    }
            }.onFailure { WeLogger.w(TAG, "query hook failed", it) }
        }
    }

    private fun dispatchQuery(sql: String, methodName: String, rawArgs: Array<Any?>): String {
        logWithStack(methodName, "N/A", rawArgs)
        var currentSql = sql
        // 保持链式改写顺序; 单个监听器异常不应阻断其他监听器的 SQL 改写 (如归拢过滤)。
        for (listener in queryListeners) {
            val next = runCatching { listener.onQuery(currentSql) }
                .onFailure { WeLogger.e(TAG, "query listener failed", it) }
                .getOrNull()
            if (next != null) currentSql = next
        }
        if (currentSql != sql && Preferences.verboseLog) {
            WeLogger.d(TAG, "[$methodName] SQL modified: $sql -> $currentSql")
        }
        return currentSql
    }
}
