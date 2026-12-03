package com.xiao.feng.features.items.chat.ai

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.xiao.feng.R
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.models.IWeContact
import com.xiao.feng.ui.content.AlertDialogContent
import com.xiao.feng.ui.content.Button
import com.xiao.feng.ui.content.ContactsSelector
import com.xiao.feng.ui.content.TextButton
import com.xiao.feng.ui.content.m3.BaseItemContainer
import com.xiao.feng.ui.content.m3.BaseWidget
import com.xiao.feng.ui.content.m3.IntNumberPickerWidget
import com.xiao.feng.ui.content.m3.SegmentedColumn
import com.xiao.feng.ui.content.m3.SwitchWidget
import com.xiao.feng.ui.utils.showComposeDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 「引用回复」设置: 抢红包开关、引用概率、延迟、上下文。API 和人设共用「艾特回复」。 */
fun showQuoteReplyDialog(context: Context) {
    showComposeDialog(context) {
        var grabOnly by remember { mutableStateOf(QuoteReply.grabOnly) }
        var targets by remember { mutableStateOf(QuoteReply.targets) }
        var groups by remember { mutableStateOf<List<IWeContact>>(emptyList()) }
        var quoteProbabilityInput by remember { mutableIntStateOf(QuoteReply.quoteProbability) }
        var delayInput by remember { mutableIntStateOf(QuoteReply.replyDelaySeconds) }
        var contextInput by remember { mutableIntStateOf(QuoteReply.contextCount) }

        LaunchedEffect(Unit) {
            groups = withContext(Dispatchers.IO) {
                if (!WeDatabaseApi.isReady) return@withContext emptyList<IWeContact>()
                runCatching { WeDatabaseApi.getGroups() }.getOrDefault(emptyList())
            }
        }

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
                            BaseWidget(
                                title = stringResource(R.string.at_reply_targets_title),
                                description = if (targets.isEmpty()) {
                                    stringResource(R.string.at_reply_targets_all)
                                } else {
                                    stringResource(R.string.at_reply_targets_count, targets.size)
                                },
                                onClick = {
                                    showComposeDialog(context) {
                                        ContactsSelector(
                                            title = stringResource(R.string.at_reply_select_title),
                                            contacts = groups,
                                            initialSelectedWxIds = targets,
                                            onDismiss = this.onDismiss,
                                            onConfirm = { selected ->
                                                targets = selected
                                                QuoteReply.targets = selected
                                                this.onDismiss()
                                            },
                                        )
                                    }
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
        var targets by remember { mutableStateOf(NameReply.targets) }
        var groups by remember { mutableStateOf<List<IWeContact>>(emptyList()) }
        var quoteProbabilityInput by remember { mutableIntStateOf(NameReply.quoteProbability) }
        var delayInput by remember { mutableIntStateOf(NameReply.replyDelaySeconds) }
        var contextInput by remember { mutableIntStateOf(NameReply.contextCount) }
        var nameAliasInput by remember { mutableStateOf(NameReply.nameAliases) }

        LaunchedEffect(Unit) {
            groups = withContext(Dispatchers.IO) {
                if (!WeDatabaseApi.isReady) return@withContext emptyList<IWeContact>()
                runCatching { WeDatabaseApi.getGroups() }.getOrDefault(emptyList())
            }
        }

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
                            BaseWidget(
                                title = stringResource(R.string.at_reply_targets_title),
                                description = if (targets.isEmpty()) {
                                    stringResource(R.string.at_reply_targets_all)
                                } else {
                                    stringResource(R.string.at_reply_targets_count, targets.size)
                                },
                                onClick = {
                                    showComposeDialog(context) {
                                        ContactsSelector(
                                            title = stringResource(R.string.at_reply_select_title),
                                            contacts = groups,
                                            initialSelectedWxIds = targets,
                                            onDismiss = this.onDismiss,
                                            onConfirm = { selected ->
                                                targets = selected
                                                NameReply.targets = selected
                                                this.onDismiss()
                                            },
                                        )
                                    }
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
                    }
                }
            },
            confirmButton = {
                Button(onClick = onDismiss) { Text(stringResource(R.string.action_done)) }
            },
        )
    }
}
