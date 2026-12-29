package com.xiao.feng.features.items.system

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.Keep
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Article
import com.composables.icons.materialsymbols.outlined.Delete_sweep
import com.composables.icons.materialsymbols.outlined.Frame_bug
import com.composables.icons.materialsymbols.outlined.Tune
import com.xiao.feng.R
import com.xiao.feng.constants.Preferences
import com.xiao.feng.i18n.LocaleResourceMode
import com.xiao.feng.i18n.XiaoFengLocaleProvider
import com.xiao.feng.ui.content.m3.SETTINGS_CONTENT_BOTTOM_INSET
import com.xiao.feng.ui.content.m3.SegmentedColumn
import com.xiao.feng.ui.content.m3.SettingsScaffold
import com.xiao.feng.ui.content.m3.SwitchWidget
import com.xiao.feng.ui.utils.theme.ModuleTheme
import com.xiao.feng.utils.WeLogger

@Keep
class ProtectionGuardSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            XiaoFengLocaleProvider(mode = LocaleResourceMode.InjectedHost) {
                ModuleTheme {
                    ProtectionGuardSettingsScreen(onBack = ::finish)
                }
            }
        }
    }
}

@Composable
private fun ProtectionGuardSettingsScreen(onBack: () -> Unit) {
    // 主开关关闭时下列子项一律不生效, 因此整页按禁用态展示, 避免看起来能调其实没作用。
    val masterOn = ProtectionGuard.isEnabled
    var logReduction by remember { mutableStateOf(Preferences.protectionLogReduction) }
    var diagnostic by remember { mutableStateOf(Preferences.protectionDiagnostic) }
    var traceCleanup by remember { mutableStateOf(Preferences.protectionTraceCleanup) }
    var hookConvergence by remember { mutableStateOf(Preferences.protectionHookConvergence) }

    SettingsScaffold(
        title = stringResource(R.string.feature_protection_guard_name),
        subtitle = stringResource(R.string.protection_guard_subtitle),
        onBack = onBack,
    ) {
        item {
            SegmentedColumn(title = stringResource(R.string.protection_guard_log_section)) {
                item {
                    SwitchWidget(
                        icon = MaterialSymbols.Outlined.Article,
                        title = stringResource(R.string.protection_guard_log_reduction_title),
                        description = stringResource(R.string.protection_guard_log_reduction_summary),
                        enabled = masterOn,
                        checked = logReduction,
                        onCheckedChange = {
                            logReduction = it
                            WeLogger.setLogReductionEnabled(it)
                        },
                    )
                }
                item {
                    SwitchWidget(
                        icon = MaterialSymbols.Outlined.Frame_bug,
                        title = stringResource(R.string.protection_guard_diagnostic_title),
                        description = stringResource(R.string.protection_guard_diagnostic_summary),
                        enabled = masterOn,
                        checked = diagnostic,
                        onCheckedChange = {
                            diagnostic = it
                            WeLogger.setDiagnosticModeEnabled(it)
                        },
                    )
                }
            }
        }
        item {
            SegmentedColumn(title = stringResource(R.string.protection_guard_hook_section)) {
                item {
                    SwitchWidget(
                        icon = MaterialSymbols.Outlined.Tune,
                        title = stringResource(R.string.protection_guard_hook_convergence_title),
                        description = stringResource(R.string.protection_guard_hook_convergence_summary),
                        enabled = masterOn,
                        checked = hookConvergence,
                        onCheckedChange = {
                            hookConvergence = it
                            Preferences.protectionHookConvergence = it
                        },
                    )
                }
            }
        }
        item {
            SegmentedColumn(title = stringResource(R.string.protection_guard_trace_section)) {
                item {
                    SwitchWidget(
                        icon = MaterialSymbols.Outlined.Delete_sweep,
                        title = stringResource(R.string.protection_guard_trace_cleanup_title),
                        description = stringResource(R.string.protection_guard_trace_cleanup_summary),
                        enabled = masterOn,
                        checked = traceCleanup,
                        onCheckedChange = {
                            traceCleanup = it
                            WeLogger.setTraceCleanupEnabled(it)
                        },
                    )
                }
            }
        }
        item { Spacer(Modifier.size(SETTINGS_CONTENT_BOTTOM_INSET)) }
    }
}
