package com.xiao.feng.constants

import com.xiao.feng.data.KvStore.prefOption

object Preferences {

    const val VERBOSE_LOG = "verbose_log"
    const val RUN_LOG = "run_log"

    // 防护检测: 主开关关闭时下面几项一律不生效, 模块行为与开启前完全一致。
    // 主开关本身由功能对象的启用状态持久化, 这里只是给日志层看的镜像。
    const val PROTECTION_GUARD = "protection_guard"
    // 首次打开主开关时给子项播种默认值, 之后不再覆盖用户的选择。
    const val PROTECTION_INITIALIZED = "protection_initialized"
    const val PROTECTION_LOG_REDUCTION = "protection_log_reduction"
    const val PROTECTION_DIAGNOSTIC = "protection_diagnostic"
    const val PROTECTION_TRACE_CLEANUP = "protection_trace_cleanup"
    const val PROTECTION_HOOK_CONVERGENCE = "protection_hook_convergence"
    const val SHOW_STARTUP_TOAST = "toast_startup"
    const val MATCH_GENERIC_WXID_EXP = "match_generic_wxid"
    const val UI_LANGUAGE = "ui_language"

    // Settings UI theming
    const val THEME_MODE = "settings_theme_mode"
    const val THEME_UI_ENGINE = "settings_theme_ui_engine"
    const val THEME_PREDICTIVE_BACK_ENABLED = "settings_theme_predictive_back_enabled"
    const val THEME_PAGE_TRANSITION_ANIMATION = "settings_theme_page_transition_animation"
    const val THEME_NUKE_HAPTICS = "settings_theme_nuke_haptics"
    const val THEME_NUKE_POPUP_ANIMATION = "settings_theme_nuke_popup_animation"
    const val THEME_NUKE_POPUP_DIALOG_HOST = "settings_theme_nuke_popup_dialog_host"
    const val THEME_NUKE_POPUP_PREDICTIVE_EXIT = "settings_theme_nuke_popup_predictive_exit"
    const val THEME_NUKE_PAGE_EXIT_OPTIMIZATION = "settings_theme_nuke_page_exit_optimization"
    const val THEME_NUKE_IMMEDIATE_PRESS_FEEDBACK = "settings_theme_nuke_immediate_press_feedback"
    const val THEME_DYNAMIC_WALLPAPER = "settings_theme_dynamic_wallpaper"
    const val THEME_LIQUID_GLASS_LEVEL = "settings_theme_liquid_glass_level"
    const val THEME_PALETTE_STYLE = "settings_theme_palette_style"
    const val THEME_COLOR_SPEC = "settings_theme_color_spec"
    const val THEME_SEED_COLOR = "settings_theme_seed_color"
    const val THEME_APPLY_TO_WECHAT = "settings_theme_apply_to_wechat"

    // Python entry-script editor
    const val PYTHON_EDITOR_SOFT_WRAP = "python_editor_soft_wrap"

    var verboseLog by prefOption(VERBOSE_LOG, false)
    var runLog by prefOption(RUN_LOG, true)

    var protectionGuard by prefOption(PROTECTION_GUARD, false)
    var protectionInitialized by prefOption(PROTECTION_INITIALIZED, false)
    var protectionLogReduction by prefOption(PROTECTION_LOG_REDUCTION, false)
    var protectionDiagnostic by prefOption(PROTECTION_DIAGNOSTIC, false)
    var protectionTraceCleanup by prefOption(PROTECTION_TRACE_CLEANUP, false)
    var protectionHookConvergence by prefOption(PROTECTION_HOOK_CONVERGENCE, false)
    var showStartupToast by prefOption(SHOW_STARTUP_TOAST, false)

    // ALWAYS check whether sender is group chat!!!
    var matchGenericWxIdExp by prefOption(MATCH_GENERIC_WXID_EXP, true)

    // use this when Google fucked up itself again
//    var useActivityInsteadOfDialog: Boolean
//        get() = false
//        set(value) { KvStore.putBool(USE_ACTIVITY_INSTEAD_OF_DIALOG, value) }

    var pythonEditorSoftWrap by prefOption(PYTHON_EDITOR_SOFT_WRAP, false)
}
