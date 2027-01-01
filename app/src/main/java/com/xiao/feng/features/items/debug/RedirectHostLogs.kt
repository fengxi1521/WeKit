package com.xiao.feng.features.items.debug

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tencent.mars.xlog.Log
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.Modifiers
import com.xiao.feng.R
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.data.KvStore
import com.xiao.feng.data.KvStore.getBoolOrFalse
import com.xiao.feng.ui.content.AlertDialogContent
import com.xiao.feng.ui.content.TextButton
import com.xiao.feng.ui.content.m3.SegmentedColumn
import com.xiao.feng.ui.content.m3.SwitchWidget
import com.xiao.feng.ui.utils.showComposeDialog
import com.xiao.feng.utils.WeLogger

object RedirectHostLogs : ClickableFeature() {

    override val technicalId = "重定向微信日志"
    override val nameRes = R.string.feature_redirect_host_logs_name
    override val categoryIds = listOf(FeatureCategoryIds.DEBUG)
    override val descriptionRes = R.string.feature_redirect_host_logs_description

    private const val TAG = "RedirectHostLogs"
    private const val KEY_PREFIX = "redirect_"

    private fun formatXLogLine(level: String, args: Array<Any?>): String? {
        val tag = args[0] as String
        val formatString = args[1] as String
        val formatArgs = args[2] as Array<*>
        // XLog 格式串与参数偶发不匹配属宿主正常输入, 跳过该行即可, 不抛出到 hook 回调外层。
        val formatted = runCatching { formatString.format(*formatArgs) }.getOrNull() ?: return null
        return "[$level] [$tag] $formatted"
    }

    override fun onEnable() {
        Log::class.reflekt().apply {
            if (getBoolOrFalse("${KEY_PREFIX}v"))
                firstMethod {
                    name = "v"
                    parameterCount = 3
                    modifiers(Modifiers.STATIC)
                }.hookBefore {
                    val line = formatXLogLine("V", args) ?: return@hookBefore
                    WeLogger.v(TAG, line)
                }

            if (getBoolOrFalse("${KEY_PREFIX}d"))
                firstMethod {
                    name = "d"
                    parameterCount = 3
                    modifiers(Modifiers.STATIC)
                }.hookBefore {
                    val line = formatXLogLine("D", args) ?: return@hookBefore
                    WeLogger.d(TAG, line)
                }

            if (getBoolOrFalse("${KEY_PREFIX}i"))
                firstMethod {
                    name = "i"
                    parameterCount = 3
                    modifiers(Modifiers.STATIC)
                }.hookBefore {
                    val line = formatXLogLine("I", args) ?: return@hookBefore
                    WeLogger.i(TAG, line)
                }

            if (getBoolOrFalse("${KEY_PREFIX}w"))
                firstMethod {
                    name = "w"
                    parameterCount = 3
                    modifiers(Modifiers.STATIC)
                }.hookBefore {
                    val line = formatXLogLine("W", args) ?: return@hookBefore
                    WeLogger.w(TAG, line)
                }

            if (getBoolOrFalse("${KEY_PREFIX}e"))
                firstMethod {
                    name = "e"
                    parameterCount = 3
                    modifiers(Modifiers.STATIC)
                }.hookBefore {
                    val line = formatXLogLine("E", args) ?: return@hookBefore
                    WeLogger.e(TAG, line)
                }
        }
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var v by remember { mutableStateOf(getBoolOrFalse("${KEY_PREFIX}v")) }
            var d by remember { mutableStateOf(getBoolOrFalse("${KEY_PREFIX}d")) }
            var i by remember { mutableStateOf(getBoolOrFalse("${KEY_PREFIX}i")) }
            var w by remember { mutableStateOf(getBoolOrFalse("${KEY_PREFIX}w")) }
            var e by remember { mutableStateOf(getBoolOrFalse("${KEY_PREFIX}e")) }
            var dirty by remember { mutableStateOf(false) }

            // 日志级别开关在 onEnable 时决定挂钩哪些方法, 立即写偏好不会刷新已装的 hook;
            // 对话框关闭时统一重启
            DisposableEffect(Unit) {
                onDispose {
                    if (dirty && isActive) {
                        disable()
                        enable()
                    }
                }
            }

            AlertDialogContent(
                title = { Text(stringResource(R.string.debug_redirect_host_logs_title)) },
                text = {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item {
                            SwitchWidget(
                                iconPlaceholder = false,
                                title = stringResource(R.string.debug_log_level_verbose),
                                checked = v,
                                onCheckedChange = {
                                    v = it
                                    KvStore.putBool("${KEY_PREFIX}v", it)
                                    dirty = true
                                },
                            )
                        }
                        item {
                            SwitchWidget(
                                iconPlaceholder = false,
                                title = stringResource(R.string.debug_log_level_debug),
                                checked = d,
                                onCheckedChange = {
                                    d = it
                                    KvStore.putBool("${KEY_PREFIX}d", it)
                                    dirty = true
                                },
                            )
                        }
                        item {
                            SwitchWidget(
                                iconPlaceholder = false,
                                title = stringResource(R.string.debug_log_level_info),
                                checked = i,
                                onCheckedChange = {
                                    i = it
                                    KvStore.putBool("${KEY_PREFIX}i", it)
                                    dirty = true
                                },
                            )
                        }
                        item {
                            SwitchWidget(
                                iconPlaceholder = false,
                                title = stringResource(R.string.debug_log_level_warning),
                                checked = w,
                                onCheckedChange = {
                                    w = it
                                    KvStore.putBool("${KEY_PREFIX}w", it)
                                    dirty = true
                                },
                            )
                        }
                        item {
                            SwitchWidget(
                                iconPlaceholder = false,
                                title = stringResource(R.string.debug_log_level_error),
                                checked = e,
                                onCheckedChange = {
                                    e = it
                                    KvStore.putBool("${KEY_PREFIX}e", it)
                                    dirty = true
                                },
                            )
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_close)) }
                },
            )
        }
    }
}
