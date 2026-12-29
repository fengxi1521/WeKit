package com.xiao.feng.features.items.system

import android.content.Intent
import androidx.activity.ComponentActivity
import com.xiao.feng.R
import com.xiao.feng.constants.Preferences
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.utils.WeLogger

/**
 * 防护检测: 用可靠性换隐蔽性的一组开关的总入口。
 *
 * 主开关关闭时所有子项都不生效, 模块行为与引入防护检测之前完全一致; 开启后才把各子项
 * 应用到日志层与后续的 hook 收敛、归拢不落库等加固路径上。
 *
 * 主开关本身由 [ClickableFeature] 的启用状态持久化, 这里额外写一份镜像偏好给日志层:
 * 日志调用发生在功能加载之前, 读不到功能对象自己的状态。
 */
object ProtectionGuard : ClickableFeature() {

    override val technicalId = "防护检测"
    override val nameRes = R.string.feature_protection_guard_name
    override val categoryIds = listOf(FeatureCategoryIds.SYSTEM_PRIVACY)
    override val descriptionRes = R.string.feature_protection_guard_description

    override fun onEnable() {
        // 第一次打开主开关时把子项播种成"防护生效"的状态, 之后不再覆盖用户自己的选择。
        if (!Preferences.protectionInitialized) {
            Preferences.protectionInitialized = true
            Preferences.protectionLogReduction = true
            Preferences.protectionTraceCleanup = true
            Preferences.protectionHookConvergence = true
        }
        Preferences.protectionGuard = true
        WeLogger.syncLogWritePolicy()
        // 运行痕迹清理生效期间不会再有新日志, 这里顺手清掉关闭期间留下的文件;
        // 用户关掉这项, 或者用诊断模式临时恢复日志时, 已有的日志必须保留。
        if (Preferences.protectionTraceCleanup && !Preferences.protectionDiagnostic) {
            WeLogger.purgeLogFiles()
        }
    }

    override fun onDisable() {
        Preferences.protectionGuard = false
        WeLogger.syncLogWritePolicy()
    }

    override fun onClick(context: ComponentActivity) {
        context.startActivity(Intent(context, ProtectionGuardSettingsActivity::class.java))
    }
}
