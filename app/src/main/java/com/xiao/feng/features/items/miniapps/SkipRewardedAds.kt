package com.xiao.feng.features.items.miniapps

import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.toClass
import dev.ujhhgtg.reflekt.utils.toClassOrNull
import com.xiao.feng.R
import com.xiao.feng.featurepoints.abc.IResolveDex
import com.xiao.feng.featurepoints.dsl.dexMethod
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.features.core.SwitchFeature
import com.xiao.feng.utils.HostInfo
import com.xiao.feng.utils.TargetProcess
import com.xiao.feng.utils.WeLogger
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 跳过小程序激励广告。
 *
 * 这类广告是用户主动点击的: 短暂加载后触发一次长震, 然后一个内嵌的精简版小程序/网页
 * (微信广告 SDK 里的 MB 奖励页) 从底部滑入覆盖原小程序, 看完倒计时后小程序才发奖励。
 * 8.0.76 群收集实际遇到的是「试玩 (playable)」奖励广告: 试玩包下载/注入/首帧由 MB
 * 运行时管理, WAService 侧的广告 SDK (WAAppAd.js / WAGameAd.js, 远程 commlib SDK 子包)
 * 能收到的唯一「广告已展示」信号是 onPlayableStatusChangeNew action=1
 * (PLAYABLE_FIRST_FRAME_READY)。
 *
 * 注入链路 (反编译确认, Java 侧稳定):
 *   loadLibFiles -> f.j() -> iCommLibReader.a()/H0() -> e3.h(script) -> V8 执行
 * 本实现:
 * 1. 拦截 H0() (FD 直读, 无法改文本), 强制 loadLibFiles 走字符串路径 e3.h;
 * 2. 在 e3.h 拿到即将执行的 SDK 文本, 打补丁: 首帧就绪信号后 1 秒执行 SDK 自己的
 *    完整关闭链路 (置 isRewarded -> JX/mZ 全量关闭: 移除试玩视图 + 容器收起 +
 *    emit close({isEnded:true}) -> 小程序发奖 -> q.destroy() 通知 MB 运行时关广告页);
 * 3. 完整链路日志: e3.h 注入点 + webapi_getadvert 请求 + bridge 事件。
 *
 * 符号提取策略 (重要): SDK 是混淆 webpack bundle, 内部函数/变量名 (v$/JX/GY/mZ 等)
 * 在不同微信版本/基础库版本会变, 硬编码锚点会静默失效。因此补丁不引用任何写死的
 * 混淆名, 而是在拿到 SDK 文本后, 用「不混淆的字符串字面量 + 结构正则」运行时提取:
 *   - "PLAYABLE_FIRST_FRAME_READY" -> 首帧事件变量名;
 *   - 函数签名 function(e,t=!1) + 体内 isRewarded=!0/countDown -> 置奖励函数;
 *   - async function(e=0) + 体内 lastAdIsEnded -> 关闭链路函数;
 *   - VerifyAdRewardEligibility 请求上下文 -> 发请求助手 (marker 用, 可缺失);
 *   - .mb=new / .mbId -> MB 通道实例字段存在性。
 * 任一核心结构缺失时明确打 WeLogger.w 报告, 不注入半成品补丁。
 *
 * 除 JS 注入外, 广告结果还会由 JS 经 bridge 上报, 这条链路与混淆的 SDK bundle 无关, 因此
 * 同时接管 (做法同 BiliAdSkip 的微信侧实现):
 *   - mbAd_MbRewardAd_OnClose          -> data.isEnded / isRewarded 强制 true
 *   - mbAd_MbRewardAd_UpdateVideoState -> videoState.isEnded / isRewarded 强制 true
 *   - onVideoTimeUpdate                -> position / duration 直接跳到片尾
 *   - invokeCallbackHandler            -> private_openChannelsLive.rewardedDuration 拉满
 *   - AppBrandInitConfigWC 下发的 directGameInfo.fromInfo.rewardedTime -> 1 (直玩)
 * 其中 mbAd_* 事件名与 directGameInfo / rewardedTime 都是 JS SDK 侧产出的键 (8.0.78 的 dex 字符串
 * 池里没有对应字面量), 只能靠运行时日志核实是否命中; Java 侧只保证 bridge 类与方法签名正确。
 */
object SkipRewardedAds : SwitchFeature(), IResolveDex {

    override val technicalId = "跳过激励广告"
    override val nameRes = R.string.feature_skip_rewarded_ads_name
    override val categoryIds = listOf(FeatureCategoryIds.MINIAPPS)
    override val descriptionRes = R.string.feature_skip_rewarded_ads_description

    private const val TAG = "SkipRewardedAds"
    private const val SESSION_WINDOW_MS = 30_000L
    private const val SKIP_DELAY_MS = 200
    private const val DUMP_SDK_FILES = false

    /** 直播广告回调里上报的「已观看时长」目标值 (秒)。 */
    private const val LIVE_DURATION_TARGET = "999999"

    private val LIVE_REWARDED_DURATION = Regex("""("rewardedDuration"\s*:\s*)\d+""")

    /** 直玩广告配置里的倒计时字段 (秒)。 */
    private val REWARDED_TIME = Regex("""("rewardedTime"\s*:\s*)-?\d+""")

    private val AD_EVENT_MARKERS = listOf("ad", "video", "reward", "close", "ended", "endpage")

    /** 广告 SDK 文件 (commlib SDK 子包), 命中即尝试打补丁。 */
    private val SDK_CANDIDATES = listOf(
        "WAAppAd.js",
        "WAGameAd.js",
        "WASplashAdFloatWindow.js",
        "WASplashadWorker.js",
        "app-ad.js",
        "app-ad",
        "WAAd.js",
        "WASdkAd.js",
    )

    /** 混淆标识符 (webpack 局部变量/函数名, 可能含 $)。 */
    private const val ID = "[A-Za-z_$][A-Za-z0-9_$]*"
    private val REQUEST_HELPER_REGEX = Regex(
        """await ($ID)\(\{apiName:"webapi_getadvert",reqData:\{action:"weapp_comm",""" +
            """request_data:JSON\.stringify\(\{rpc_method:"VerifyAdRewardEligibility""""
    )
    private val MB_CHANNEL_FIELD_REGEX = Regex("""\.mb=new $ID\(""")
    private val MB_ID_FIELD_REGEX = Regex("""\.mbId""")

    // 广告数据请求日志: 打印 webapi_getadvert 的请求内容 (主进程)。
    // 能看到奖励广告数据放行、发奖关键请求 VerifyAdRewardEligibility。
    // 真正的 SDK 注入点: loadLibFiles 读到的脚本文本在这里被编译/求值。
    // e3.h(f9, jsruntime.t, path, name, version, ctxId, script, i3, b3)
    private val methodInjectLibScript by dexMethod()

    // 远程 commlib reader 的 H0: 返回 AssetFileDescriptor 给 V8 直读, 文本补丁无效。
    // 置 null 后 loadLibFiles 回退到 iCommLibReader.a() -> e3.h 字符串路径。
    private val methodPkgReaderH0 by dexMethod()

    // 本地 assets reader 同样处理 (老版本基础库)。
    private val methodAssetReaderH0 by dexMethod()

    /** 已 dump 过的 SDK 文件名 (每个进程一次)。 */
    private val dumpedNames = ConcurrentHashMap.newKeySet<String>()

    /** 命中广告相关事件后, 接下来 30 秒内的所有 bridge 事件都会被打日志。 */
    private val adEventSessionUntil = AtomicLong(0)

    override val targetProcesses = setOf(TargetProcess.MAIN, TargetProcess.APPBRAND)

    override fun onEnable() {
        // 1) webapi_getadvert 请求日志 (主进程): 奖励请求放行 + 发奖校验。
        RemoveEmbeddedAds.ctorNetSceneJSOperateWxData.hookBefore {
            val dataIndex = args.indexOfFirst { arg ->
                arg is String && runCatching {
                    JSONObject(arg).optString("api_name") == "webapi_getadvert"
                }.getOrDefault(false)
            }
            if (dataIndex < 0) return@hookBefore
            val data = runCatching {
                JSONObject(args[dataIndex] as String).optJSONObject("data")?.toString()
            }.getOrNull()
            WeLogger.i(TAG, "webapi_getadvert data=${data?.take(800)}")
        }

        // 2) 强制字符串注入路径: 广告 SDK 文件不允许 FD 直读。
        listOf(methodPkgReaderH0, methodAssetReaderH0)
            .filter { !it.isPlaceholder }
            .forEach { method ->
                method.hookBefore {
                    val path = args.getOrNull(0) as? String ?: return@hookBefore
                    if (isSdkCandidate(path)) {
                        WeLogger.i(TAG, "H0 blocked path=$path (force text inject)")
                        result = null
                    }
                }
            }

        // 3) 真正的补丁点: e3.h 里的 script 就是即将被编译执行的 SDK 文本。
        methodInjectLibScript.hookBefore {
            val path = args.getOrNull(2) as? String ?: return@hookBefore
            if (!isSdkCandidate(path)) return@hookBefore
            val script = args.getOrNull(6) as? String ?: return@hookBefore
            dumpSdkFile(path, script)
            val patched = patchMbSdk(path, script)
            if (patched != script) {
                args[6] = patched
                WeLogger.i(
                    TAG,
                    "inject SDK path=$path size=${script.length} " +
                        "delta=${patched.length - script.length}"
                )
            }
        }

        // 4) bridge 事件: 广告结果由 JS 通过 subscribeHandler 上报, 直接改写奖励字段。
        // 这条链路不依赖混淆过的 SDK bundle, 是 8.0.78 上最直接的发奖路径。
        // 同时接管视频激励广告: 广告页通过 onVideoTimeUpdate 上报播放进度, 直接把它改到
        // 片尾 (position=60 / duration=1), 宿主就会判定播放完成并发放奖励。
        val binding = "com.tencent.mm.appbrand.commonjni.AppBrandJsBridgeBinding".toClass().reflekt()
        binding.firstMethod { name = "subscribeHandler" }.hookBefore {
            val type = args[0] as String
            val raw = args[1] as? String ?: ""
            when (type) {
                // 视频激励广告关闭: 没看完也按「已看完 + 已发奖」处理。
                "mbAd_MbRewardAd_OnClose" -> {
                    val json = JSONObject(args[1] as String)
                    (json.optJSONObject("data") ?: json).put("isEnded", true).put("isRewarded", true)
                    args[1] = json.toString()
                    WeLogger.i(TAG, "videoad OnClose -> isEnded/isRewarded=true raw=${raw.take(300)}")
                }

                // 视频状态更新 (recreate / 兜底路径): 强制 videoState 为已发奖。
                "mbAd_MbRewardAd_UpdateVideoState" -> {
                    val json = JSONObject(args[1] as String)
                    (json.optJSONObject("videoState") ?: json).put("isRewarded", true).put("isEnded", true)
                    args[1] = json.toString()
                    WeLogger.i(TAG, "videoad UpdateVideoState -> isRewarded=true raw=${raw.take(300)}")
                }

                // 广告页上报播放进度, 直接跳到片尾。
                "onVideoTimeUpdate" -> {
                    val json = JSONObject(args[1] as String)
                    json.put("position", 60).put("duration", 1)
                    args[1] = json.toString()
                    WeLogger.i(TAG, "rewrote video ad progress data=${json.toString().take(200)}")
                }
            }

            val now = System.currentTimeMillis()
            val looksAd = type.startsWith("mbAd_") ||
                AD_EVENT_MARKERS.any { type.contains(it, ignoreCase = true) }
            val inSession = now <= adEventSessionUntil.get()
            if (looksAd) {
                adEventSessionUntil.set(now + SESSION_WINDOW_MS)
            }
            if (looksAd || inSession) {
                WeLogger.i(TAG, "bridge event type=$type data=${raw.take(500)}")
            }
        }

        // 5) 视频号直播广告: JS 回调里带 private_openChannelsLive 且声明观看时长时, 把时长拉满。
        // 8.0.78 的 invokeCallbackHandler 有 (int,String) 和 (int,String,String) 两个重载, 都要挂。
        val callbackHandlers = binding.methods { name = "invokeCallbackHandler" }
        if (callbackHandlers.isEmpty()) {
            WeLogger.w(TAG, "invokeCallbackHandler 缺失, 直播广告观看时长无法处理")
        }
        callbackHandlers.forEach { method ->
            method.hookBefore {
                args.forEachIndexed { index, arg ->
                    if (arg !is String || !arg.contains("private_openChannelsLive")) return@forEachIndexed
                    val patched = LIVE_REWARDED_DURATION.replace(arg) {
                        it.groupValues[1] + LIVE_DURATION_TARGET
                    }
                    if (patched != arg) {
                        args[index] = patched
                        WeLogger.i(TAG, "live callback rewardedDuration -> $LIVE_DURATION_TARGET")
                    }
                }
            }
        }

        // 6) 直玩 (DirectGame) 广告: 倒计时来自 referrer.privateExtraData.directGameInfo.fromInfo
        // .rewardedTime, 随 AppBrandInitConfigWC 下发 (8.0.78 的 referrer 是父类
        // AppBrandInitConfigLU.E 的 AppBrandLaunchReferrer, 其 JSON 装在若干混淆名的 String 字段里)。
        // 字段名逐版本变化, 因此按结构找含 directGameInfo 的字符串改写, 不写死字段名。
        // 8.0.78 里 JS->Worker 那条 wa#postMsgToWorker 属于混淆类 qa, 这里的配置侧重写已覆盖同一份
        // rewardedTime, 不再硬编码混淆类名。
        val initConfigClass = "com.tencent.mm.plugin.appbrand.config.AppBrandInitConfigWC".toClassOrNull()
        if (initConfigClass == null) {
            WeLogger.w(TAG, "AppBrandInitConfigWC 缺失, 直玩广告时长无法处理")
        } else {
            initConfigClass.reflekt().constructors().forEach { constructor ->
                constructor.hookAfter {
                    patchDirectGameRewardedTime(thisObject as Any, 2)
                }
            }
        }
    }

    /**
     * 把 [root] 及其一层嵌套对象里含 `directGameInfo` 的 JSON 字符串中的 `rewardedTime` 改成 1 秒。
     */
    private fun patchDirectGameRewardedTime(root: Any, depth: Int) {
        root.reflekt().fields { superclass() }.forEach { field ->
            val value = field.get()
            if (value is String) {
                if (!value.contains("directGameInfo")) return@forEach
                val next = REWARDED_TIME.replace(value) { it.groupValues[1] + "1" }
                if (next != value) {
                    field.set(next)
                    WeLogger.i(
                        TAG,
                        "direct game rewardedTime -> 1 field=${field.name} " +
                            "in ${field.declaringClass.simpleName}"
                    )
                }
            } else if (depth > 1 && value != null && !field.type.isPrimitive) {
                patchDirectGameRewardedTime(value, depth - 1)
            }
        }
    }

    private fun dumpSdkFile(path: String, content: String) {
        if (!DUMP_SDK_FILES) return
        if (!dumpedNames.add(path)) return
        runCatching {
            val dir = File(HostInfo.application.filesDir, "xfeng_skip_rewarded_js").apply { mkdirs() }
            val safeName = path.substringAfterLast('/').ifBlank { path.hashCode().toString() }
            val target = File(dir, safeName)
            target.writeText(content)
            WeLogger.i(TAG, "dumped SDK path=$path size=${content.length} -> ${target.absolutePath}")
        }.onFailure { WeLogger.e(TAG, "dump SDK path=$path failed", it) }
    }

    private fun isSdkCandidate(path: String): Boolean {
        val name = path.substringAfterLast('/')
        return name in SDK_CANDIDATES || name.contains("ad", ignoreCase = true)
    }

    /**
     * 动态补丁: 只用稳定字符串/结构定位, 不写死混淆符号名。
     *
     * 注入点在 SDK 的「试玩首帧就绪」处理分支
     * (t.emitter.emit(<FIRST_FRAME_READY 变量>);break;), 1 秒后执行:
     *   <置奖励函数>.call(this,0,!0)          -> isRewarded=true, KX/uZ 发 close 才带 isEnded;
     *   Promise.resolve(<关闭链路函数>.call(this)) -> 移除试玩视图 + 容器收起 +
     *                                          emit close({isEnded:true}) -> 小程序发奖;
     *   q.destroy()                            -> 通知 MB 运行时关闭广告页。
     * 任一核心结构提取失败 -> WeLogger.w 明确报告, 返回原文不注入。
     */
    private fun patchMbSdk(path: String, content: String): String {
        val ox = Regex("""($ID)="PLAYABLE_FIRST_FRAME_READY"""")
            .find(content)?.groupValues?.get(1)
        if (ox == null) {
            return unsupported(path, content, "PLAYABLE_FIRST_FRAME_READY 常量")
        }

        val reward = findRewardSetter(content) ?: return unsupported(path, content, "置奖励函数 (function(e,t=!1)+isRewarded=!0+countDown)")

        val close = findCloseFlow(content) ?: return unsupported(path, content, "关闭链路函数 (async function(e=0)+lastAdIsEnded)")

        if (!hasMbChannel(content)) {
            return unsupported(path, content, "MB 通道实例字段 (.mb=new / .mbId)")
        }

        val req = findRequestHelper(content)
        val skip = buildSkip(reward, close, req)
        val siteRegex = Regex("""emitter\.emit\(""" + Regex.escape(ox) + """\);break;""")
        val sites = siteRegex.findAll(content).count()
        if (sites == 0) {
            return unsupported(path, content, "首帧注入点 emitter.emit($ox);break;")
        }

        WeLogger.i(
            TAG,
            "sdk patch symbols path=$path ox=$ox reward=$reward close=$close " +
                "req=${req ?: "N/A"} sites=$sites"
        )
        return siteRegex.replace(content) { it.value.replace(";break;", ",$skip;break;") }
    }

    private fun unsupported(path: String, content: String, missing: String): String {
        WeLogger.w(TAG, "skip patch NOT applied path=$path missing=$missing (SDK 结构可能已改版)")
        return content
    }

    /** 置奖励函数: 倒计时结束显示函数, 特征签名 + 体内置 isRewarded + 操作 countDown UI。 */
    private fun findRewardSetter(content: String): String? {
        val re = Regex("""($ID)=function\(e,t=!1\)\{var a=$ID\(this\)""")
        return re.findAll(content).firstOrNull { m ->
            val frag = content.substring(m.range.last, minOf(m.range.last + 400, content.length))
            frag.contains("isRewarded=!0") && frag.contains("countDown")
        }?.groupValues?.get(1)
    }

    /** 关闭链路函数: RewardedVideoAd 全量关闭, 特征 async 签名 + 体内 lastAdIsEnded。 */
    private fun findCloseFlow(content: String): String? {
        val re = Regex("""($ID)=async function\(e=0\)\{if\($ID\.call\(this\)\)throw""")
        return re.findAll(content).firstOrNull { m ->
            val frag = content.substring(m.range.last, minOf(m.range.last + 6000, content.length))
            frag.contains("lastAdIsEnded")
        }?.groupValues?.get(1)
    }

    /** 发请求助手 (marker 用): VerifyAdRewardEligibility 请求上下文里的调用名。 */
    private fun findRequestHelper(content: String): String? {
        return REQUEST_HELPER_REGEX.find(content)?.groupValues?.get(1)
    }

    /** MB 通道实例字段存在性校验 (t.mb / q.mbId), 属性名若改版会在这里暴露。 */
    private fun hasMbChannel(content: String): Boolean {
        return MB_CHANNEL_FIELD_REGEX.containsMatchIn(content) &&
            MB_ID_FIELD_REGEX.containsMatchIn(content)
    }

    private fun buildSkip(reward: String, close: String, req: String?): String {
        val marker = if (req != null) {
            "$req({apiName:\"webapi_getadvert\",reqData:{action:\"weapp_comm\"," +
                "request_data:JSON.stringify({rpc_method:\"XFENG_PLAYABLE_CLOSE\",traceid:id})}});"
        } else {
            ""
        }
        return "setTimeout((()=>{try{var w=globalThis;w.__xfengPlayable=w.__xfengPlayable||{};" +
            "var id=t.adProxy?.data?.traceid;" +
            "if(!w.__xfengPlayable[id]){w.__xfengPlayable[id]=1;$marker" +
            "var q=t.mb;if(q&&q.mbId){t.isEnded=!0," +
            "$reward.call(this,0,!0),Promise.resolve($close.call(this)).catch(function(){})," +
            "q.destroy().catch(function(){})}}}catch(_){}}),$SKIP_DELAY_MS)"
    }
}
