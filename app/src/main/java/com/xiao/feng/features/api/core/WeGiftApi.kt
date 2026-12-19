package com.xiao.feng.features.api.core

import com.xiao.feng.R
import com.xiao.feng.featurepoints.abc.IResolveDex
import com.xiao.feng.featurepoints.dsl.dexClass
import com.xiao.feng.featurepoints.dsl.dexConstructor
import com.xiao.feng.features.core.ApiFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.utils.HookParam
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.hookBeforeDirectly
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 微信礼物 (ECS gift) 的静默领取服务。
 *
 * 宿主在收到礼物 appmsg 后会构造一个 `Runnable` 任务，任务内部解析消息 XML 里的 orderId 并
 * 发送 `mmec_getpresentorder` CGI。这里直接复用它, 避免自己维护一套礼物协议。
 */
object WeGiftApi : ApiFeature(), IResolveDex {

    override val technicalId = "礼物领取服务"
    override val nameRes = R.string.feature_we_gift_api_name
    override val categoryIds = listOf(FeatureCategoryIds.API)
    override val descriptionRes = R.string.feature_we_gift_api_description

    private const val TAG = "WeGiftApi"

    private val classGiftService by dexClass()
    private val classGiftServiceImpl by dexClass()
    private val ctorGiftTask by dexConstructor()

    private val instrumented = AtomicBoolean(false)

    /** 每个方法的调用计数: 生命周期类方法在启动瞬间会被调用上千次, 前几次打全量, 之后只报计数。 */
    private val callCounters = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()

    /**
     * 执行一次静默领取。调用方需要传入宿主自己的消息对象 (与 `MsgInfoStorage.insertMessage`
     * 的入参同一个实例)。
     *
     * 任务构造器在不同分支上参数不一样 (8.0.78 是 `i20.j1(i20.k1, e9)`, 别的版本多带一个场景
     * 参数), 所以这里按「第 1 个参数吃得下 service、第 2 个吃得下 msgInfo」在运行时挑构造器,
     * 其余参数补默认值, 而不是死认表里那一个签名。
     */
    fun grab(msgInfo: Any): Boolean = try {
        instrument()
        val service = resolveService()
        val taskClass = ctorGiftTask.constructor.declaringClass
        val ctor = taskClass.constructors.firstOrNull { candidate ->
            candidate.parameterCount >= 2 &&
                candidate.parameterTypes[0].isInstance(service) &&
                candidate.parameterTypes[1].isInstance(msgInfo)
        }
        if (ctor == null) {
            WeLogger.e(
                TAG,
                "no gift task constructor accepts service=${service.javaClass.name} + " +
                        "msg=${msgInfo.javaClass.name}, ctors=" +
                        taskClass.constructors.joinToString(" | ") { c ->
                            c.parameterTypes.joinToString(",", "(", ")") { it.simpleName }
                        },
            )
            false
        } else {
            ctor.isAccessible = true
            val arguments = Array(ctor.parameterCount) { index ->
                when (index) {
                    0 -> service
                    1 -> msgInfo
                    else -> defaultValueFor(ctor.parameterTypes[index])
                }
            }
            WeLogger.i(
                TAG,
                "gift task service=${service.javaClass.name}, " +
                        "ctor=${ctor.parameterTypes.joinToString(",") { it.simpleName }}",
            )
            (ctor.newInstance(*arguments) as Runnable).run()
            true
        }
    } catch (e: Throwable) {
        WeLogger.e(TAG, "failed to run gift task", e)
        false
    }

    /**
     * 诊断: 把礼物服务的接口/实现方法签名和实际调用打到日志里。
     * 8.0.78 dex 已确认礼物服务 (i20.k1) 里没有抽奖方法, mmec_* 也没有抽奖 CGI: 卡片上的抽奖是
     * `zj` (startEcsGiftLogic) 读服务端下发的 jumpInfo 后由 `vj` (openEcsGiftReceivePage) 打开
     * 领取页完成。手动点一次抽奖卡片, 从调用日志里就能看到 zj/vj 的完整 Map 参数, 再决定是改
     * jumpInfo 直接落地, 还是只能到页面 (H5 / 半屏小程序) 里处理。
     */
    private fun instrument() {
        if (!instrumented.compareAndSet(false, true)) return
        runCatching {
            val iface = classGiftService.clazz
            val impl = classGiftServiceImpl.clazz
            WeLogger.i(TAG, "gift iface ${iface.simpleName}: ${describe(iface.declaredMethods)}")
            // 抽奖入口可能定义在父类里 (declaredMethods 看不到), 所以整条继承链都挂上。
            var clazz: Class<*>? = impl
            while (clazz != null && clazz != Any::class.java) {
                WeLogger.i(TAG, "gift impl ${clazz.simpleName}: ${describe(clazz.declaredMethods)}")
                clazz.declaredMethods.forEach { method ->
                    runCatching {
                        method.hookBeforeDirectly { logCall(method, this) }
                    }.onFailure { WeLogger.w(TAG, "cannot hook ${method.name}", it) }
                }
                clazz = clazz.superclass
            }
        }.onFailure { WeLogger.w(TAG, "failed to instrument gift service", it) }
    }

    private fun describe(methods: Array<Method>): String = methods.joinToString(" | ") { method ->
        method.name + method.parameterTypes.joinToString(",", "(", ")") { it.simpleName } +
                ":" + method.returnType.simpleName
    }

    private fun logCall(method: Method, param: HookParam) {
        val count = callCounters.getOrPut(method.name) { AtomicInteger() }.incrementAndGet()
        if (count > DETAIL_LIMIT && count % SUMMARY_INTERVAL != 0) return
        val argsText = param.args.joinToString(", ") { describeArg(it) }
        val suffix = if (count > DETAIL_LIMIT) " x$count" else ""
        WeLogger.i(TAG, "gift service call ${method.name}($argsText)$suffix")
    }

    /** 每个方法打印全量参数的次数上限, 超过后只打调用计数。 */
    private const val DETAIL_LIMIT = 20
    private const val SUMMARY_INTERVAL = 200

    /**
     * 参数摘要。抽奖/领取入口的关键信息全在 `Map` 参数里 (`jumpInfo`、`giftTakeMethod`、
     * `orderId` 等), 所以 Map 展开成 k=v, 字符串放宽到 2000 字, 便于直接看清服务端下发的跳转数据。
     */
    private fun describeArg(value: Any?): String = when (value) {
        null -> "null"
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (key, item) ->
            "$key=" + (item?.let { describeArg(it) } ?: "null")
        }
        is String -> if (value.length > 2000) value.take(2000) + "…" else value
        else -> value.javaClass.simpleName
    }

    private fun defaultValueFor(type: Class<*>): Any? = when {
        type == Boolean::class.javaPrimitiveType -> false
        type == Int::class.javaPrimitiveType -> 0
        type == Long::class.javaPrimitiveType -> 0L
        type == Short::class.javaPrimitiveType -> 0.toShort()
        type == Byte::class.javaPrimitiveType -> 0.toByte()
        type == Char::class.javaPrimitiveType -> '\u0000'
        type == Float::class.javaPrimitiveType -> 0f
        type == Double::class.javaPrimitiveType -> 0.0
        else -> null
    }

    // 服务容器按接口注册; 实现类要走 MMKernel.getServiceImpl, 两条路都试一次。
    private fun resolveService(): Any {
        val attempts = listOf(
            "service(${classGiftService.clazz.simpleName})" to
                    { WeServiceApi.getServiceByClass(classGiftService.clazz) },
            "impl(${classGiftServiceImpl.clazz.simpleName})" to
                    { WeServiceApi.getServiceImplByClass(classGiftServiceImpl.clazz) },
            "service(${classGiftServiceImpl.clazz.simpleName})" to
                    { WeServiceApi.getServiceByClass(classGiftServiceImpl.clazz) },
        )
        val failures = mutableListOf<String>()
        for ((label, resolve) in attempts) {
            runCatching(resolve).onSuccess { return it }
                .onFailure { failures += "$label: ${it.javaClass.simpleName} ${it.message}" }
        }
        WeLogger.e(TAG, "no gift service resolved: $failures")
        error("gift service unavailable")
    }
}
