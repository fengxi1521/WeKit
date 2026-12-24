package com.xiao.feng.features.items.chat.ai

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.xiao.feng.R
import com.xiao.feng.ui.content.AlertDialogContent
import com.xiao.feng.ui.content.Button
import com.xiao.feng.ui.content.DefaultColumn
import com.xiao.feng.ui.content.TextButton
import com.xiao.feng.ui.content.m3.BaseItemContainer
import com.xiao.feng.ui.content.m3.BaseWidget
import com.xiao.feng.ui.content.m3.IntNumberPickerWidget
import com.xiao.feng.ui.content.m3.SegmentedColumn
import com.xiao.feng.ui.content.m3.SwitchWidget
import com.xiao.feng.ui.utils.showComposeDialog

/** 「引用回复」设置: 抢红包开关、引用概率、延迟、上下文。API 和人设共用「艾特回复」。 */
fun showQuoteReplyDialog(context: Context) {
    showComposeDialog(context) {
        var grabOnly by remember { mutableStateOf(QuoteReply.grabOnly) }
        var quoteProbabilityInput by remember { mutableIntStateOf(QuoteReply.quoteProbability) }
        var delayInput by remember { mutableIntStateOf(QuoteReply.replyDelaySeconds) }
        var contextInput by remember { mutableIntStateOf(QuoteReply.contextCount) }

        AlertDialogContent(
            modifier = Modifier.fillMaxWidth(),
            title = { Text(stringResource(R.string.feature_quote_reply_name)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item {
                            SwitchWidget(
                                title = stringResource(R.string.at_reply_trigger_grab_only_title),
                                description = stringResource(R.string.at_reply_trigger_grab_only_description),
                                checked = grabOnly,
                                onCheckedChange = {
                                    grabOnly = it
                                    QuoteReply.grabOnly = it
                                },
                            )
                        }
                        item {
                            BaseItemContainer {
                                IntNumberPickerWidget(
                                    title = stringResource(R.string.at_reply_quote_probability_title),
                                    value = quoteProbabilityInput,
                                    startInt = 0,
                                    endInt = 100,
                                    stepSize = 5,
                                    valueSuffix = "%",
                                    onValueChange = {
                                        quoteProbabilityInput = it
                                        QuoteReply.quoteProbability = it
                                    },
                                )
                            }
                        }
                        item {
                            BaseItemContainer {
                                IntNumberPickerWidget(
                                    title = stringResource(R.string.at_reply_delay_title),
                                    description = stringResource(R.string.at_reply_delay_description),
                                    value = delayInput,
                                    startInt = 0,
                                    endInt = 30,
                                    stepSize = 1,
                                    valueSuffix = "s",
                                    onValueChange = {
                                        delayInput = it
                                        QuoteReply.replyDelaySeconds = it
                                    },
                                )
                            }
                        }
                        item {
                            BaseItemContainer {
                                IntNumberPickerWidget(
                                    title = stringResource(R.string.at_reply_context_title),
                                    description = stringResource(R.string.at_reply_context_description),
                                    value = contextInput,
                                    startInt = 0,
                                    endInt = 50,
                                    stepSize = 1,
                                    onValueChange = {
                                        contextInput = it
                                        QuoteReply.contextCount = it
                                    },
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = onDismiss) { Text(stringResource(R.string.action_done)) }
            },
        )
    }
}

/** 「昵称回复」设置: 抢红包开关、引用概率、延迟、上下文、昵称关键词。 */
fun showNameReplyDialog(context: Context) {
    showComposeDialog(context) {
        var grabOnly by remember { mutableStateOf(NameReply.grabOnly) }
        var quoteProbabilityInput by remember { mutableIntStateOf(NameReply.quoteProbability) }
        var delayInput by remember { mutableIntStateOf(NameReply.replyDelaySeconds) }
        var contextInput by remember { mutableIntStateOf(NameReply.contextCount) }
        var nameAliasInput by remember { mutableStateOf(NameReply.nameAliases) }
        var excludeEntries by remember { mutableStateOf(NameReply.excludeKeywords) }

        AlertDialogContent(
            modifier = Modifier.fillMaxWidth(),
            title = { Text(stringResource(R.string.feature_name_reply_name)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item {
                            SwitchWidget(
                                title = stringResource(R.string.at_reply_trigger_grab_only_title),
                                description = stringResource(R.string.at_reply_trigger_grab_only_description),
                                checked = grabOnly,
                                onCheckedChange = {
                                    grabOnly = it
                                    NameReply.grabOnly = it
                                },
                            )
                        }
                        item {
                            BaseItemContainer {
                                IntNumberPickerWidget(
                                    title = stringResource(R.string.at_reply_quote_probability_title),
                                    value = quoteProbabilityInput,
                                    startInt = 0,
                                    endInt = 100,
                                    stepSize = 5,
                                    valueSuffix = "%",
                                    onValueChange = {
                                        quoteProbabilityInput = it
                                        NameReply.quoteProbability = it
                                    },
                                )
                            }
                        }
                        item {
                            BaseItemContainer {
                                IntNumberPickerWidget(
                                    title = stringResource(R.string.at_reply_delay_title),
                                    description = stringResource(R.string.at_reply_delay_description),
                                    value = delayInput,
                                    startInt = 0,
                                    endInt = 30,
                                    stepSize = 1,
                                    valueSuffix = "s",
                                    onValueChange = {
                                        delayInput = it
                                        NameReply.replyDelaySeconds = it
                                    },
                                )
                            }
                        }
                        item {
                            BaseItemContainer {
                                IntNumberPickerWidget(
                                    title = stringResource(R.string.at_reply_context_title),
                                    description = stringResource(R.string.at_reply_context_description),
                                    value = contextInput,
                                    startInt = 0,
                                    endInt = 50,
                                    stepSize = 1,
                                    onValueChange = {
                                        contextInput = it
                                        NameReply.contextCount = it
                                    },
                                )
                            }
                        }
                        item {
                            BaseWidget(
                                title = stringResource(R.string.at_reply_name_alias_title),
                                description = nameAliasInput.ifBlank {
                                    stringResource(R.string.at_reply_name_alias_auto)
                                },
                                onClick = {
                                    showComposeDialog(context) {
                                        var draft by remember { mutableStateOf(nameAliasInput) }
                                        AlertDialogContent(
                                            title = {
                                                Text(stringResource(R.string.at_reply_name_alias_title))
                                            },
                                            text = {
                                                OutlinedTextField(
                                                    value = draft,
                                                    onValueChange = { draft = it },
                                                    modifier = Modifier.fillMaxWidth(),
                                                    supportingText = {
                                                        Text(
                                                            stringResource(
                                                                R.string.at_reply_name_alias_description,
                                                            ),
                                                        )
                                                    },
                                                )
                                            },
                                            confirmButton = {
                                                Button(onClick = {
                                                    nameAliasInput = draft
                                                    NameReply.nameAliases = draft
                                                    onDismiss()
                                                }) { Text(stringResource(R.string.dialog_confirm)) }
                                            },
                                            dismissButton = {
                                                TextButton(onClick = onDismiss) {
                                                    Text(stringResource(R.string.dialog_cancel))
                                                }
                                            },
                                        )
                                    }
                                },
                            )
                        }
                        item {
                            BaseWidget(
                                title = stringResource(R.string.at_reply_name_exclude_title),
                                description = excludeEntries.joinToString("、") { it.text }
                                    .ifBlank { stringResource(R.string.at_reply_name_exclude_empty) },
                                onClick = {
                                    showComposeDialog(context) {
                                        NameExcludeKeywordDialog(
                                            entries = excludeEntries,
                                            onChange = {
                                                excludeEntries = it
                                                NameReply.excludeKeywords = it
                                            },
                                            onDismiss = { onDismiss() },
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = onDismiss) { Text(stringResource(R.string.action_done)) }
            },
        )
    }
}

/** 「不接话关键词」管理: 每条可以单独在「不完全匹配(包含)」和「完全匹配」之间切换。 */
@Composable
private fun NameExcludeKeywordDialog(
    entries: List<NameReply.ExcludeKeyword>,
    onChange: (List<NameReply.ExcludeKeyword>) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }

    fun addDraft() {
        val text = draft.trim()
        if (text.isEmpty()) return
        if (entries.any { it.text == text }) {
            draft = ""
            return
        }
        onChange(entries + NameReply.ExcludeKeyword(text, exact = false))
        draft = ""
    }

    AlertDialogContent(
        title = { Text(stringResource(R.string.at_reply_name_exclude_title)) },
        text = {
            DefaultColumn {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text(stringResource(R.string.at_reply_name_exclude_hint)) },
                        singleLine = true,
                    )
                    TextButton(onClick = { addDraft() }) {
                        Text(stringResource(R.string.at_reply_name_exclude_add))
                    }
                }
                Text(
                    text = stringResource(R.string.at_reply_name_exclude_mode_hint),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (entries.isEmpty()) {
                    Text(stringResource(R.string.at_reply_name_exclude_empty))
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(entries, key = { it.text }) { entry ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(entry.text, modifier = Modifier.weight(1f))
                                // 两个选项都摆出来, 高亮的那个才是当前生效的模式。
                                listOf(false, true).forEach { exact ->
                                    FilterChip(
                                        selected = entry.exact == exact,
                                        onClick = {
                                            onChange(
                                                entries.map {
                                                    if (it.text == entry.text) {
                                                        it.copy(exact = exact)
                                                    } else {
                                                        it
                                                    }
                                                }
                                            )
                                        },
                                        label = {
                                            Text(
                                                stringResource(
                                                    if (exact) R.string.at_reply_name_exclude_mode_exact
                                                    else R.string.at_reply_name_exclude_mode_contains,
                                                )
                                            )
                                        },
                                    )
                                }
                                TextButton(onClick = { onChange(entries.filterNot { it.text == entry.text }) }) {
                                    Text(stringResource(R.string.at_reply_name_exclude_delete))
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_close)) }
        },
    )
}
