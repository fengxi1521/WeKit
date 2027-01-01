package com.xiao.feng.features.items.chat

import android.app.Activity
import android.app.DatePickerDialog
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Calendar_today
import com.composables.icons.materialsymbols.outlined.Date_range
import com.composables.icons.materialsymbols.outlined.Person
import com.composables.icons.materialsymbols.outlined.Text_fields
import com.tencent.mm.chatroom.ui.ChatroomInfoUI
import com.tencent.mm.plugin.profile.ui.ContactInfoUI
import com.xiao.feng.R
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.api.core.WeApi
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.models.IWeContact
import com.xiao.feng.features.api.core.models.MessageType
import com.xiao.feng.features.api.ui.WeContactPrefsScreenApi
import com.xiao.feng.features.core.ClickableFeature
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.features.core.SwitchFeature
import com.xiao.feng.features.items.contacts.localizedContactsString
import com.xiao.feng.ui.content.AlertDialogContent
import com.xiao.feng.ui.content.Button
import com.xiao.feng.ui.content.SingleContactSelector
import com.xiao.feng.ui.content.TextButton
import com.xiao.feng.ui.content.m3.BaseSupportingWidget
import com.xiao.feng.ui.content.m3.BaseWidget
import com.xiao.feng.ui.content.m3.DropdownOption
import com.xiao.feng.ui.content.m3.DropDownMenuWidget
import com.xiao.feng.ui.content.m3.RadioButtonWidget
import com.xiao.feng.ui.content.m3.SegmentedColumn
import com.xiao.feng.ui.content.m3.SwitchWidget
import com.xiao.feng.ui.utils.showComposeDialog
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.android.currentWxId
import com.xiao.feng.utils.android.showToastSuspend
import com.xiao.feng.utils.serialization.XmlUtils
import com.xiao.feng.utils.strings.isGroupChatWxId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import java.util.Date
import java.util.Locale

private const val TAG = "ChatHistoryExport"

private const val EXPORT_BUFFER_SIZE = 64 * 1024

/** How often the export reports its progress back to the dialog. */
private const val PROGRESS_REPORT_INTERVAL = 500

private const val EXPORT_DAY_MILLIS = 86_400_000L

/** Default custom window when the user has not picked dates yet: the last 30 days. */
private const val CUSTOM_RANGE_SPAN_DAYS = 29L

/** Message types that carry plain text: plain text and quoted text. */
@Suppress("DEPRECATION")
private val TEXT_MESSAGE_TYPES = listOf(MessageType.TEXT.code, MessageType.QUOTE.code)

/** 群消息 content 形如 `wxid_xxx:\n正文`; 该前缀必须是合法的微信用户名。 */
private val GROUP_SENDER_PREFIX = Regex("""^[A-Za-z0-9_-]{5,64}${'$'}""")

private enum class RangePreset(val days: Long?, @StringRes val labelRes: Int) {
    ALL(null, R.string.chat_history_export_range_all),
    LAST_30(30, R.string.chat_history_export_range_30),
    LAST_7(7, R.string.chat_history_export_range_7),
    CUSTOM(null, R.string.chat_history_export_range_custom),
}

/** Which side of the conversation ends up in the file. */
private enum class SenderFilter(@StringRes val labelRes: Int) {
    ALL(R.string.chat_history_export_senders_all),
    FRIEND(R.string.chat_history_export_senders_friend),
    SELF(R.string.chat_history_export_senders_self),
    MEMBER(R.string.chat_history_export_senders_member),
}

/** Reporting window: today, the last seven days, or two days picked by the user. */
private enum class ReportPeriod(@StringRes val labelRes: Int) {
    DAILY(R.string.chat_statistics_report_daily),
    WEEKLY(R.string.chat_statistics_report_weekly),
    CUSTOM(R.string.chat_statistics_report_custom),
}

/** Remembered choice: skip images, voice messages, files and other non-text items. */
private var exportTextOnly by prefOption("chat_history_export_only_text", false)

/** Remembered sender filter, persisted as the enum ordinal. */
private var exportSenders by prefOption("chat_history_export_senders", SenderFilter.ALL.ordinal)

/** Remembered choice: emit one heading per day instead of a full timestamp on every line. */
private var exportGroupByDate by prefOption("chat_history_export_group_by_date", true)

/** Remembered report period, persisted as the enum ordinal. */
private var reportPeriod by prefOption("chat_statistics_report_period", ReportPeriod.DAILY.ordinal)

/** Remembered custom report bounds, persisted as epoch days. */
private var reportCustomStartDay by prefOption("chat_statistics_report_custom_start_day", -1L)
private var reportCustomEndDay by prefOption("chat_statistics_report_custom_end_day", -1L)

/** Remembered choice: list members who already left the group in the report ranking. */
private var reportIncludeLeftGroup by prefOption("chat_statistics_report_include_left_group", true)

private fun rememberedReportPeriod(): ReportPeriod =
    ReportPeriod.entries.getOrElse(reportPeriod) { ReportPeriod.DAILY }

/** Remembered range preset and the custom day bounds, persisted as epoch days. */
private var exportRangePreset by prefOption("chat_history_export_range_preset", RangePreset.ALL.ordinal)
private var exportCustomStartDay by prefOption("chat_history_export_custom_start_day", -1L)
private var exportCustomEndDay by prefOption("chat_history_export_custom_end_day", -1L)

private fun rememberedPreset(): RangePreset =
    RangePreset.entries.getOrElse(exportRangePreset) { RangePreset.ALL }

private fun rememberedSenderFilter(): SenderFilter =
    SenderFilter.entries.getOrElse(exportSenders) { SenderFilter.ALL }
        // 指定成员只对当前群有效, 不跨会话记忆。
        .takeUnless { it == SenderFilter.MEMBER } ?: SenderFilter.ALL

/**
 * Selected export window. [startMillis] is inclusive and [endMillisExclusive] is exclusive; both
 * are epoch milliseconds in the local time zone, or null for an unbounded side.
 */
private data class ExportWindow(val startMillis: Long?, val endMillisExclusive: Long?) {

    val isValid: Boolean
        get() = startMillis == null ||
                endMillisExclusive == null ||
                startMillis < endMillisExclusive
}

private data class ExportOptions(
    val window: ExportWindow,
    val preset: RangePreset,
    val textOnly: Boolean,
    val senders: SenderFilter,
    val groupByDate: Boolean,
    val keyword: String,
    /** 仅 [SenderFilter.MEMBER] 使用: 只导出该群成员发出的消息。 */
    val senderMemberWxId: String? = null,
    val senderMemberName: String? = null,
)

/** Row count plus the covered period in epoch milliseconds, for the dialog preview. */
private data class ExportPreview(val count: Long, val firstMillis: Long, val lastMillis: Long)

private data class RenderedMessage(val sender: String, val body: String)

private fun todayEpochDay(): Long = LocalDate.now().toEpochDay()

private fun dayStartMillis(epochDay: Long): Long =
    LocalDate.ofEpochDay(epochDay).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

private fun formatEpochDay(epochDay: Long): String = LocalDate.ofEpochDay(epochDay).toString()

private fun millisToEpochDay(millis: Long): Long =
    Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()

private fun windowFor(preset: RangePreset, startDay: Long, endDay: Long): ExportWindow = when (preset) {
    RangePreset.ALL -> ExportWindow(null, null)
    RangePreset.LAST_7 -> ExportWindow(System.currentTimeMillis() - 7 * EXPORT_DAY_MILLIS, null)
    RangePreset.LAST_30 -> ExportWindow(System.currentTimeMillis() - 30 * EXPORT_DAY_MILLIS, null)
    // End bound is the start of the day after endDay, so the whole selected day is included
    // even when the local day length differs from 24 hours (DST transitions).
    RangePreset.CUSTOM -> ExportWindow(
        startDay.takeIf { it >= 0 }?.let(::dayStartMillis),
        endDay.takeIf { it >= 0 }?.let { dayStartMillis(LocalDate.ofEpochDay(it).plusDays(1).toEpochDay()) },
    )
}

/** Per-friend and per-group chat history export entry, shown on the respective settings screen. */
object ChatHistoryExport : ClickableFeature(), WeContactPrefsScreenApi.IContactInfoProvider {

    override val technicalId = "聊天记录导出"
    override val nameRes = R.string.feature_chat_history_export_name
    override val categoryIds = listOf(FeatureCategoryIds.CONTACTS_GROUPS, FeatureCategoryIds.CONTACT_DETAILS)
    override val descriptionRes = R.string.feature_chat_history_export_description

    override val defaultEnabled = true

    override fun onEnable() {
        WeContactPrefsScreenApi.addProvider(this)
    }

    override fun onDisable() {
        WeContactPrefsScreenApi.removeProvider(this)
    }

    /** 功能入口直接选择一个好友或群聊，导出该会话的聊天记录。 */
    override fun onClick(context: ComponentActivity) {
        if (!WeDatabaseApi.isReady) return
        showComposeDialog(context) {
            val contacts = remember<List<IWeContact>> {
                WeDatabaseApi.getFriends() + WeDatabaseApi.getGroups()
            }
            SingleContactSelector(
                title = context.localizedChatString(R.string.feature_chat_history_export_name),
                contacts = contacts,
                initialSelectedWxId = null,
                onDismiss = onDismiss,
            ) { wxId ->
                onDismiss()
                showChatHistoryExportDialog(context, wxId)
            }
        }
    }

    override fun getContactInfoItem(activity: Activity): List<WeContactPrefsScreenApi.PreferenceItem> {
        if (!WeDatabaseApi.isReady) return emptyList()
        val wxId = activity.currentWxId ?: return emptyList()

        return when (activity.javaClass.name) {
            ContactInfoUI::class.java.name -> friendItem(activity, wxId)
            ChatroomInfoUI::class.java.name -> groupItem(activity, wxId)
            else -> emptyList()
        }
    }

    private fun friendItem(
        activity: Activity,
        wxId: String,
    ): List<WeContactPrefsScreenApi.PreferenceItem> {
        // Individual friends only: official accounts are not exportable here.
        if (wxId.isGroupChatWxId || wxId.startsWith("gh_")) return emptyList()
        if (WeDatabaseApi.getFriend(wxId) == null) return emptyList()

        return listOf(
            WeContactPrefsScreenApi.PreferenceItem(
                title = activity.localizedContactsString(R.string.feature_chat_history_export_name),
                summary = activity.localizedContactsString(R.string.chat_history_export_entry_summary),
                position = 1,
                onClick = onClick@{ itemActivity ->
                    showChatHistoryExportDialog(itemActivity, wxId)
                },
            )
        )
    }

    private fun groupItem(
        activity: Activity,
        groupId: String,
    ): List<WeContactPrefsScreenApi.PreferenceItem> {
        if (!groupId.isGroupChatWxId) return emptyList()
        if (WeDatabaseApi.getGroup(groupId) == null) return emptyList()

        return listOf(
            WeContactPrefsScreenApi.PreferenceItem(
                title = activity.localizedContactsString(R.string.feature_chat_history_export_name),
                summary = activity.localizedContactsString(R.string.chat_history_export_entry_summary_group),
                position = 4,
                onClick = onClick@{ itemActivity ->
                    showChatHistoryExportDialog(itemActivity, groupId)
                },
            )
        )
    }
}

fun showChatHistoryExportDialog(context: Context, wxId: String) {
    showComposeDialog(context) {
        val hostDialog = dialog
        val isGroupChat = wxId.isGroupChatWxId
        var preset by remember { mutableStateOf(rememberedPreset()) }
        var customStartDay by remember { mutableStateOf(exportCustomStartDay) }
        var customEndDay by remember { mutableStateOf(exportCustomEndDay) }
        val window = remember(preset, customStartDay, customEndDay) {
            windowFor(preset, customStartDay, customEndDay)
        }
        var senders by remember { mutableStateOf(rememberedSenderFilter()) }
        var memberWxId by remember { mutableStateOf<String?>(null) }
        var memberName by remember { mutableStateOf("") }
        var groupMembers by remember(wxId) { mutableStateOf<List<IWeContact>?>(null) }
        var textOnly by remember { mutableStateOf(exportTextOnly) }
        var groupByDate by remember { mutableStateOf(exportGroupByDate) }
        var keyword by remember { mutableStateOf("") }
        var displayName by remember(wxId) { mutableStateOf("") }
        var preview by remember(wxId) { mutableStateOf<ExportPreview?>(null) }
        var exporting by remember { mutableStateOf(false) }
        var progress by remember { mutableStateOf(0) }
        var result by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        val coverageDateFormat = remember { SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()) }

        fun rememberCustomWindow() {
            if (customStartDay < 0 && customEndDay < 0) {
                val today = todayEpochDay()
                customStartDay = today - CUSTOM_RANGE_SPAN_DAYS
                customEndDay = today
                exportCustomStartDay = customStartDay
                exportCustomEndDay = customEndDay
            }
        }

        LaunchedEffect(wxId) {
            displayName = withContext(Dispatchers.IO) { WeDatabaseApi.getDisplayName(wxId) }
        }
        LaunchedEffect(wxId, isGroupChat) {
            if (isGroupChat) {
                groupMembers = withContext(Dispatchers.IO) {
                    WeDatabaseApi.getGroupMembers(wxId).filter { it.wxId != WeApi.selfWxId }
                }
            }
        }
        LaunchedEffect(wxId, window, senders, memberWxId, textOnly, keyword) {
            preview = null
            // Typing in the keyword field should not run one query per keystroke.
            if (keyword.isNotEmpty()) delay(300)
            preview = withContext(Dispatchers.IO) {
                loadPreview(
                    wxId = wxId,
                    window = window,
                    senders = senders,
                    textOnly = textOnly,
                    keyword = keyword.trim(),
                    senderMemberWxId = if (senders == SenderFilter.MEMBER) memberWxId else null,
                )
            }
        }
        // Dismissing mid-export would leave a partially written file behind.
        LaunchedEffect(exporting) { hostDialog.setCancelable(!exporting) }

        AlertDialogContent(
            modifier = Modifier.fillMaxWidth(),
            title = {
                Text(
                    stringResource(
                        R.string.chat_history_export_title,
                        displayName.ifBlank { wxId },
                    )
                )
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item {
                            DropDownMenuWidget(
                                icon = MaterialSymbols.Outlined.Date_range,
                                title = stringResource(R.string.chat_history_export_range),
                                description = null,
                                value = preset,
                                options = RangePreset.entries.map {
                                    DropdownOption(it, stringResource(it.labelRes))
                                },
                                enabled = !exporting,
                                onValueChange = {
                                    preset = it
                                    exportRangePreset = it.ordinal
                                    if (it == RangePreset.CUSTOM) rememberCustomWindow()
                                    result = null
                                },
                            )
                        }
                        if (preset == RangePreset.CUSTOM) {
                            item {
                                ExportDateRow(
                                    title = stringResource(R.string.chat_history_export_start_date),
                                    epochDay = customStartDay,
                                    enabled = !exporting,
                                ) {
                                    customStartDay = it
                                    exportCustomStartDay = it
                                    result = null
                                }
                            }
                            item {
                                ExportDateRow(
                                    title = stringResource(R.string.chat_history_export_end_date),
                                    epochDay = customEndDay,
                                    enabled = !exporting,
                                ) {
                                    customEndDay = it
                                    exportCustomEndDay = it
                                    result = null
                                }
                            }
                        }
                        item {
                            DropDownMenuWidget(
                                icon = MaterialSymbols.Outlined.Person,
                                title = stringResource(R.string.chat_history_export_senders),
                                description = null,
                                value = senders,
                                options = SenderFilter.entries
                                    .filter { isGroupChat || it != SenderFilter.MEMBER }
                                    .map { DropdownOption(it, stringResource(it.labelRes)) },
                                enabled = !exporting,
                                onValueChange = {
                                    senders = it
                                    // 指定成员只对当前群有效, 不写入跨会话记忆。
                                    if (it != SenderFilter.MEMBER) exportSenders = it.ordinal
                                    result = null
                                },
                            )
                        }
                        if (isGroupChat && senders == SenderFilter.MEMBER) {
                            item {
                                BaseWidget(
                                    icon = MaterialSymbols.Outlined.Person,
                                    title = stringResource(R.string.chat_history_export_member),
                                    description = memberName.ifBlank {
                                        stringResource(R.string.chat_history_export_member_placeholder)
                                    },
                                    enabled = !exporting && groupMembers != null,
                                    onClick = {
                                        val members = groupMembers ?: return@BaseWidget
                                        showComposeDialog(context) {
                                            SingleContactSelector(
                                                title = context.localizedChatString(R.string.chat_history_export_member),
                                                contacts = members,
                                                initialSelectedWxId = memberWxId,
                                                onDismiss = onDismiss,
                                            ) { pickedWxId ->
                                                val picked = members.firstOrNull { it.wxId == pickedWxId }
                                                memberWxId = pickedWxId
                                                memberName = picked?.displayName.orEmpty()
                                                    .ifBlank { pickedWxId }
                                                result = null
                                                onDismiss()
                                            }
                                        }
                                    },
                                )
                            }
                        }
                        item {
                            SwitchWidget(
                                icon = MaterialSymbols.Outlined.Text_fields,
                                title = stringResource(R.string.chat_history_export_only_text),
                                description = stringResource(R.string.chat_history_export_only_text_description),
                                enabled = !exporting,
                                checked = textOnly,
                                onCheckedChange = {
                                    textOnly = it
                                    exportTextOnly = it
                                    result = null
                                },
                            )
                        }
                        item {
                            SwitchWidget(
                                icon = MaterialSymbols.Outlined.Calendar_today,
                                title = stringResource(R.string.chat_history_export_group_by_date),
                                description = stringResource(R.string.chat_history_export_group_by_date_description),
                                enabled = !exporting,
                                checked = groupByDate,
                                onCheckedChange = {
                                    groupByDate = it
                                    exportGroupByDate = it
                                    result = null
                                },
                            )
                        }
                        item {
                            BaseSupportingWidget(
                                title = stringResource(R.string.chat_history_export_keyword),
                            ) {
                                OutlinedTextField(
                                    value = keyword,
                                    onValueChange = {
                                        keyword = it
                                        result = null
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp),
                                    enabled = !exporting,
                                    singleLine = true,
                                    placeholder = {
                                        Text(stringResource(R.string.chat_history_export_keyword_placeholder))
                                    },
                                )
                            }
                        }
                    }

                    Column(Modifier.padding(top = 12.dp)) {
                        val currentPreview = preview
                        val count = currentPreview?.count
                        val statusText = when {
                            exporting -> stringResource(
                                R.string.chat_history_export_progress,
                                progress,
                                count ?: progress,
                            )
                            !window.isValid -> stringResource(R.string.chat_history_export_invalid_range)
                            count == null -> stringResource(R.string.chat_history_export_counting)
                            count == 0L -> stringResource(R.string.chat_history_export_empty)
                            else -> stringResource(R.string.chat_history_export_message_count, count)
                        }
                        if (exporting) {
                            LinearProgressIndicator(
                                progress = {
                                    val total = count ?: 0L
                                    if (total <= 0L) 0f
                                    else (progress.toFloat() / total).coerceIn(0f, 1f)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (currentPreview != null && currentPreview.count > 0 && !exporting) {
                            Text(
                                text = stringResource(
                                    R.string.chat_history_export_coverage,
                                    coverageDateFormat.format(Date(currentPreview.firstMillis)),
                                    coverageDateFormat.format(Date(currentPreview.lastMillis)),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        result?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !exporting && window.isValid &&
                            preview?.count != null && preview?.count != 0L &&
                            (senders != SenderFilter.MEMBER || memberWxId != null),
                    onClick = {
                        exporting = true
                        progress = 0
                        result = null
                        val options = ExportOptions(
                            window = window,
                            preset = preset,
                            textOnly = textOnly,
                            senders = senders,
                            groupByDate = groupByDate,
                            keyword = keyword.trim(),
                            senderMemberWxId = if (senders == SenderFilter.MEMBER) memberWxId else null,
                            senderMemberName = if (senders == SenderFilter.MEMBER) memberName else null,
                        )
                        scope.launch {
                            val exported = withContext(Dispatchers.IO) {
                                exportChatHistory(
                                    context = context,
                                    wxId = wxId,
                                    displayName = displayName,
                                    isGroupChat = isGroupChat,
                                    options = options,
                                ) { done ->
                                    scope.launch { progress = done }
                                }
                            }
                            exporting = false
                            val text = if (exported == null) {
                                context.localizedChatString(R.string.chat_history_export_failed)
                            } else {
                                context.localizedChatString(
                                    R.string.chat_history_export_success,
                                    exported.first,
                                    exported.second,
                                )
                            }
                            result = text
                            showToastSuspend(context, text)
                        }
                    },
                ) {
                    Text(
                        stringResource(
                            if (exporting) R.string.chat_history_export_in_progress
                            else R.string.chat_history_export_button
                        )
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss, enabled = !exporting) {
                    Text(stringResource(R.string.dialog_close))
                }
            },
        )
    }
}

@Composable
private fun ExportDateRow(
    title: String,
    epochDay: Long,
    enabled: Boolean,
    onPick: (Long) -> Unit,
) {
    val context = LocalContext.current
    val description = if (epochDay >= 0) {
        formatEpochDay(epochDay)
    } else {
        stringResource(R.string.chat_history_export_date_unset)
    }

    BaseWidget(
        icon = MaterialSymbols.Outlined.Calendar_today,
        title = title,
        description = description,
        enabled = enabled,
        onClick = {
            val calendar = Calendar.getInstance().apply {
                timeInMillis = if (epochDay >= 0) dayStartMillis(epochDay) else System.currentTimeMillis()
            }
            DatePickerDialog(
                context,
                { _, year, month, dayOfMonth ->
                    onPick(LocalDate.of(year, month + 1, dayOfMonth).toEpochDay())
                },
                calendar.get(Calendar.YEAR),
                calendar.get(Calendar.MONTH),
                calendar.get(Calendar.DAY_OF_MONTH),
            ).show()
        },
    )
}

/** Epoch values below this magnitude are seconds; anything above is milliseconds. */
private const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L

/**
 * The `message.createTime` column is seconds on some supported hosts and milliseconds on others.
 * The scale is a property of the database, so it is detected once and cached for the process.
 */
@Volatile
private var createTimeScale: Long? = null

private fun createTimeScale(wxId: String): Long {
    createTimeScale?.let { return it }
    val latest = WeDatabaseApi.rawQuery(
        "SELECT MAX(createTime) FROM message WHERE talker = ?",
        arrayOf<Any>(wxId),
    ).use { cursor ->
        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else 0L
    }
    if (latest <= 0L) return 1000L
    val scale = if (latest < EPOCH_MILLIS_THRESHOLD) 1000L else 1L
    createTimeScale = scale
    return scale
}

/** Bounds of the selected window in the database's own time unit. */
private fun ExportWindow.bounds(scale: Long): Pair<Long?, Long?> =
    startMillis?.div(scale) to endMillisExclusive?.div(scale)

/** Messages matching the current selection, for the dialog preview. */
private fun loadPreview(
    wxId: String,
    window: ExportWindow,
    senders: SenderFilter,
    textOnly: Boolean,
    keyword: String,
    senderMemberWxId: String? = null,
): ExportPreview {
    val scale = createTimeScale(wxId)
    val (since, until) = window.bounds(scale)
    val sql = buildString {
        append("SELECT COUNT(*), MIN(createTime), MAX(createTime) FROM message WHERE talker = ?")
        appendExportConditions(since, until, senders, textOnly, keyword, senderMemberWxId)
    }
    // Only a single row is read here; going through rawQuery avoids building a result map.
    return WeDatabaseApi.rawQuery(sql, arrayOf<Any>(wxId)).use { cursor ->
        if (cursor.moveToFirst()) {
            // Normalize both bounds to milliseconds so the dialog does not need the scale.
            ExportPreview(
                cursor.getLong(0),
                cursor.getLong(1) * scale,
                cursor.getLong(2) * scale,
            )
        } else {
            ExportPreview(0, 0, 0)
        }
    }
}

/** Escapes LIKE wildcards and the SQL string quote for inline `content LIKE` conditions. */
private fun escapeSqlLike(value: String): String =
    value.replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")
        .replace("'", "''")

/**
 * Conditions shared by the count preview and the export so both always select the same rows.
 * [since] and [until] are computed values in the database's time unit, so they are written
 * directly: a numeric bind argument was not reliably applied to `message.createTime` comparisons
 * on device.
 */
private fun StringBuilder.appendExportConditions(
    since: Long?,
    until: Long?,
    senders: SenderFilter,
    textOnly: Boolean,
    keyword: String,
    senderMemberWxId: String? = null,
) {
    if (since != null) append(" AND createTime >= $since")
    if (until != null) append(" AND createTime < $until")
    when (senders) {
        SenderFilter.ALL -> Unit
        SenderFilter.FRIEND -> append(" AND isSend = 0")
        SenderFilter.SELF -> append(" AND isSend = 1")
        // 群消息的发送者写在 content 的 `wxid:\n` 前缀里, 只能按前缀过滤。
        SenderFilter.MEMBER -> {
            if (senderMemberWxId.isNullOrBlank()) {
                append(" AND 0")
            } else {
                append(" AND isSend = 0 AND content LIKE '${escapeSqlLike(senderMemberWxId)}:%' ESCAPE '\\'")
            }
        }
    }
    if (textOnly) append(" AND type IN (${TEXT_MESSAGE_TYPES.joinToString(",")})")
    if (keyword.isNotEmpty()) {
        val escaped = keyword.replace("'", "''")
        append(" AND content LIKE '%$escaped%'")
    }
}

private class ExportTarget(
    val path: String,
    val stream: OutputStream,
    val onSuccess: () -> Unit,
    val onFailure: () -> Unit,
)

/**
 * Opens the destination file. Android 10+ goes through MediaStore Downloads so no runtime storage
 * permission is needed; Android 9 falls back to the app's own external files directory.
 */
private fun openExportTarget(context: Context, fileName: String): ExportTarget {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/XiaoFeng")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
        return ExportTarget(
            path = "${Environment.DIRECTORY_DOWNLOADS}/XiaoFeng/$fileName",
            stream = resolver.openOutputStream(uri)!!,
            onSuccess = {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
            },
            onFailure = { resolver.delete(uri, null, null) },
        )
    }

    val dir = File(context.getExternalFilesDir(null), "XiaoFeng").apply { mkdirs() }
    val file = File(dir, fileName)
    return ExportTarget(
        path = file.absolutePath,
        stream = FileOutputStream(file),
        onSuccess = {},
        onFailure = { file.delete() },
    )
}

/** Writes the chat history and returns the visible path and exported message count, or null. */
private fun exportChatHistory(
    context: Context,
    wxId: String,
    displayName: String,
    isGroupChat: Boolean,
    options: ExportOptions,
    onProgress: (Int) -> Unit,
): Pair<String, Int>? {
    val scale = createTimeScale(wxId)
    val (since, until) = options.window.bounds(scale)
    val displayNameOrId = displayName.ifBlank { wxId }
    // Group messages carry the sender's wxId in the content prefix; resolve it to a display name.
    val senderNames = if (isGroupChat) loadGroupSenderNames(wxId) else emptyMap()
    val formatter = MessageBodyFormatter(context, isGroupChat, displayNameOrId, senderNames)

    val sql = buildString {
        append("SELECT type, content, createTime, isSend FROM message WHERE talker = ?")
        appendExportConditions(
            since = since,
            until = until,
            senders = options.senders,
            textOnly = options.textOnly,
            keyword = options.keyword,
            senderMemberWxId = options.senderMemberWxId,
        )
        append(" ORDER BY createTime ASC")
    }

    val fullTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    val clockFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val safeName = displayNameOrId.replace(Regex("[\\\\/:*?\"<>|\\s]"), "_").take(40)
    val fileName = "${safeName}_$stamp.txt"

    val target = try {
        openExportTarget(context, fileName)
    } catch (ex: Exception) {
        WeLogger.e(TAG, "failed to create export target; wxid=$wxId", ex)
        return null
    }
    var count = 0
    try {
        // Explicit UTF-8 and a larger buffer: a long history is written in a single pass.
        target.stream.writer(Charsets.UTF_8).buffered(EXPORT_BUFFER_SIZE).use { writer ->
            writer.write(
                buildString {
                    appendLine(context.localizedChatString(R.string.chat_history_export_header_title))
                    appendLine(
                        context.localizedChatString(
                            if (isGroupChat) R.string.chat_history_export_header_group
                            else R.string.chat_history_export_header_contact,
                            displayNameOrId,
                            wxId,
                        )
                    )
                    appendLine(
                        context.localizedChatString(
                            R.string.chat_history_export_header_time,
                            fullTimeFormat.format(Date()),
                        )
                    )
                    appendLine(
                        context.localizedChatString(
                            R.string.chat_history_export_header_range,
                            exportWindowLabel(context, options),
                        )
                    )
                    if (options.senders == SenderFilter.MEMBER) {
                        appendLine(
                            context.localizedChatString(
                                R.string.chat_history_export_header_member,
                                options.senderMemberName
                                    ?: options.senderMemberWxId.orEmpty(),
                            )
                        )
                    } else if (options.senders != SenderFilter.ALL) {
                        appendLine(
                            context.localizedChatString(
                                R.string.chat_history_export_header_sender,
                                context.localizedChatString(options.senders.labelRes),
                            )
                        )
                    }
                    if (options.textOnly) {
                        appendLine(
                            context.localizedChatString(R.string.chat_history_export_header_text_only)
                        )
                    }
                    if (options.keyword.isNotEmpty()) {
                        appendLine(
                            context.localizedChatString(
                                R.string.chat_history_export_header_keyword,
                                options.keyword,
                            )
                        )
                    }
                    appendLine()
                }
            )

            // One Date instance is reused: formatting a fresh Date per message allocates on
            // every row of a potentially long history.
            val date = Date()
            var currentDay: String? = null
            WeDatabaseApi.rawQuery(sql, arrayOf<Any>(wxId)).use { cursor ->
                while (cursor.moveToNext()) {
                    date.time = cursor.getLong(2) * scale
                    val rendered = formatter.format(
                        type = cursor.getInt(0),
                        rawContent = cursor.getString(1).orEmpty(),
                        isSend = cursor.getInt(3),
                    )
                    if (options.groupByDate) {
                        val day = dateFormat.format(date)
                        if (day != currentDay) {
                            currentDay = day
                            writer.write(if (count == 0) "$day\n" else "\n$day\n")
                        }
                        writer.write("[${clockFormat.format(date)}] ${rendered.sender}: ${rendered.body}\n")
                    } else {
                        writer.write("[${fullTimeFormat.format(date)}] ${rendered.sender}: ${rendered.body}\n")
                    }
                    count++
                    if (count % PROGRESS_REPORT_INTERVAL == 0) onProgress(count)
                }
            }
        }
        target.onSuccess()
    } catch (ex: Exception) {
        WeLogger.e(TAG, "failed to export chat history; wxid=$wxId", ex)
        runCatching { target.stream.close() }
        runCatching { target.onFailure() }
        return null
    }

    return target.path to count
}

/** Human-readable description of the selected window for the file header. */
private fun exportWindowLabel(context: Context, options: ExportOptions): String {
    if (options.preset != RangePreset.CUSTOM) {
        return context.localizedChatString(options.preset.labelRes)
    }
    val startDay = options.window.startMillis?.let(::millisToEpochDay)
    // The exclusive bound is the start of the next day, so the last included day is just before it.
    val endDay = options.window.endMillisExclusive?.let { millisToEpochDay(it - 1) }
    return when {
        startDay != null && endDay != null -> context.localizedChatString(
            R.string.chat_history_export_custom_range,
            formatEpochDay(startDay),
            formatEpochDay(endDay),
        )
        startDay != null -> context.localizedChatString(
            R.string.chat_history_export_range_from,
            formatEpochDay(startDay),
        )
        endDay != null -> context.localizedChatString(
            R.string.chat_history_export_range_until,
            formatEpochDay(endDay),
        )
        else -> context.localizedChatString(R.string.chat_history_export_range_all)
    }
}

/** Resolves group member wxIds to their in-group display names for the exported lines. */
private fun loadGroupSenderNames(groupId: String): Map<String, String> {
    val displayNames = WeDatabaseApi.getGroupMemberDisplayNames(groupId)
    return WeDatabaseApi.getGroupMembers(groupId).associate { contact ->
        contact.wxId to displayNames[contact.wxId].orEmpty()
            .ifEmpty { contact.remarkName }
            .ifEmpty { contact.nickname }
            .ifEmpty { contact.wxId }
    }
}

/**
 * Turns one `message` row into the sender name and body written to the file.
 *
 * Quoted messages (`type 49` app messages with a `refermsg` block) are rendered as the reply text
 * followed by an indented quote line, so the quoted sender and original text are preserved instead
 * of showing up as a generic card label. Group rows carry a `wxid:` prefix that is resolved to the
 * member's display name.
 */
private class MessageBodyFormatter(
    private val context: Context,
    private val isGroupChat: Boolean,
    private val peerDisplayName: String,
    private val senderNames: Map<String, String>,
) {
    private val selfLabel = context.localizedChatString(R.string.chat_history_export_self)
    private val memberLabel = context.localizedChatString(R.string.chat_history_export_group_member)
    private val otherLabel = context.localizedChatString(R.string.chat_history_export_other_message)
    private val leftGroupLabel = context.localizedChatText(R.string.chat_history_export_left_group)
    private val quoteWithAuthor = context.localizedChatText(R.string.chat_history_export_quote_line)
    private val quoteAnonymous = context.localizedChatText(R.string.chat_history_export_quote_line_anonymous)

    /** Non-text message types repeat the same handful of labels; resolve each one once. */
    private val typeLabels = HashMap<Int, String>()

    /** Names of senders who already left the group, resolved lazily and cached per wxId. */
    private val leftSenderNames = HashMap<String, String>()

    fun format(type: Int, rawContent: String, isSend: Int): RenderedMessage {
        val (prefixedSender, content) = splitSenderPrefix(rawContent, isSend)
        val sender = when {
            isSend == 1 -> selfLabel
            isGroupChat -> prefixedSender?.let(::groupSenderLabel) ?: memberLabel
            else -> peerDisplayName
        }

        return RenderedMessage(sender, body(type, content))
    }

    /**
     * Current members already come with a display name; anyone missing has left the group, so fall
     * back to the contact profile and mark them instead of printing a bare wxId.
     */
    private fun groupSenderLabel(wxid: String): String {
        senderNames[wxid]?.let { return it }
        return leftSenderNames.getOrPut(wxid) {
            val name = WeDatabaseApi.getDisplayName(wxid).takeIf { it != wxid } ?: wxid
            leftGroupLabel.format(name)
        }
    }

    private fun splitSenderPrefix(raw: String, isSend: Int): Pair<String?, String> {
        if (!isGroupChat || isSend == 1) return null to raw
        val colon = raw.indexOf(':')
        if (colon <= 0) return null to raw
        val prefix = raw.substring(0, colon)
        if (!GROUP_SENDER_PREFIX.matches(prefix)) return null to raw
        return prefix to raw.substring(colon + 1).trimStart()
    }

    private fun body(type: Int, content: String): String {
        if (type == MessageType.QUOTE.code) return quoteBody(content)
        if (type == MessageType.TEXT.code) return textBody(content)

        if (type == MessageType.APP.code) {
            val title = XmlUtils.extractXmlTag(content, "title").trim()
            val description = XmlUtils.extractXmlTag(content, "des").trim()
            if (title.isNotEmpty()) return if (description.isNotEmpty()) "$title — $description" else title
            if (description.isNotEmpty()) return description
        }

        // System notices (red packets, group changes and the like) are stored as markup; strip the
        // tags so the file shows the notice text instead of raw XML.
        val xml = if (content.startsWith("&lt;")) unescapeXml(content) else content
        return plainText(xml).ifEmpty { typeLabel(type) }
    }

    private fun textBody(content: String): String {
        val xml = if (content.startsWith("&lt;")) unescapeXml(content) else content
        if (xml.startsWith("<msg")) {
            val title = XmlUtils.extractXmlTag(xml, "title").trim()
            if (title.isNotEmpty()) return title
        }
        if (!xml.startsWith("<")) return xml
        return plainText(xml).ifEmpty { typeLabel(MessageType.TEXT.code) }
    }

    /** Removes every markup tag (including custom links and inline images) and collapses spaces. */
    private fun plainText(raw: String): String {
        val xml = if (raw.startsWith("&lt;")) unescapeXml(raw) else raw
        return unescapeXml(xml.replace(MARKUP_TAG_REGEX, " "))
            .replace(COLLAPSE_SPACE_REGEX, " ")
            .trim()
    }

    private fun quoteBody(content: String): String {
        val reference = XmlUtils.extractXmlTag(content, "refermsg")
        val reply = XmlUtils.extractXmlTag(content, "title").trim()
        if (reference.isEmpty()) return reply.ifEmpty { typeLabel(MessageType.QUOTE.code) }

        val author = XmlUtils.extractXmlTag(reference, "displayname").trim()
        val quotedType = XmlUtils.extractXmlTag(reference, "type").trim().toIntOrNull()
        val quoted = describeReferenced(quotedType, XmlUtils.extractXmlTag(reference, "content"))
        val line = if (author.isNotEmpty()) {
            quoteWithAuthor.format(author, quoted)
        } else {
            quoteAnonymous.format(quoted)
        }

        return if (reply.isEmpty()) line else "$reply\n$line"
    }

    /** Text for the referenced (quoted) part; nested app messages expose only their title. */
    private fun describeReferenced(type: Int?, raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return typeLabel(type)

        if (text.startsWith("&lt;msg")) {
            val xml = unescapeXml(text)
            val title = XmlUtils.extractXmlTag(xml, "title").trim()
            if (title.isNotEmpty()) return title
            val description = XmlUtils.extractXmlTag(xml, "des").trim()
            if (description.isNotEmpty()) return description
            return typeLabel(type)
        }

        return when (type) {
            null, MessageType.TEXT.code -> text
            MessageType.SYSTEM.code, MessageType.SYSTEM_NOTICE.code ->
                plainText(text).ifEmpty { typeLabel(type) }
            else -> if (text.startsWith("<msg")) {
                XmlUtils.extractXmlTag(text, "title").trim().ifEmpty { typeLabel(type) }
            } else if (text.startsWith("<")) {
                plainText(text).ifEmpty { typeLabel(type) }
            } else {
                typeLabel(type)
            }
        }
    }

    private fun typeLabel(type: Int?): String {
        if (type == null) return otherLabel
        return typeLabels.getOrPut(type) {
            val label = MessageType.fromCode(type)
                ?.let { context.localizedChatString(it.displayNameRes) }
                ?: otherLabel
            "[$label]"
        }
    }

    private fun unescapeXml(value: String): String = value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&amp;", "&")
}

// ── statistics report ────────────────────────────────────────────────────────

/** Number of days covered by a weekly report, including today. */
private const val WEEKLY_REPORT_DAYS = 7L

/** How long a freshly joined member keeps the "newly joined" marker, counted back from the report's last day. */
private const val RECENT_JOIN_DAYS = 7L

/** The join notice XML lists every joiner under a "names" link. */
private val MARKUP_TAG_REGEX = Regex("<[^>]*>")

private val COLLAPSE_SPACE_REGEX = Regex("\\s+")

private val JOIN_NAMES_LINK =
    Regex("""<link\s+name=["']names["'][^>]*>.*?</link>""", RegexOption.DOT_MATCHES_ALL)

/** QR-code join notices name the joiner in the "username" link instead. */
private val JOIN_SINGLE_LINK =
    Regex("""<link\s+name=["']username["'][^>]*>.*?</link>""", RegexOption.DOT_MATCHES_ALL)

private val JOIN_MEMBER_WXID = Regex("""<username>(?:<!\[CDATA\[)?(.+?)(?:\]\]>)?</username>""")

private val JOIN_MEMBER_NICKNAME = Regex("""<nickname>(?:<!\[CDATA\[)?(.+?)(?:\]\]>)?</nickname>""")

private val JOIN_MEMBER_BLOCK = Regex("""<member>.*?</member>""", RegexOption.DOT_MATCHES_ALL)

/** The notice wording varies between "加入了群聊", "加入群聊" and "被邀请加入群聊". */
private val JOIN_NOTICE_TEXT = Regex("""加入[了的]?群聊""")

/** Inclusive epoch-day bounds of a report. */
private data class ReportRange(val startDay: Long, val endDay: Long) {
    val window: ExportWindow
        get() = ExportWindow(dayStartMillis(startDay), dayStartMillis(endDay + 1))
}

private fun reportRange(period: ReportPeriod, customStartDay: Long, customEndDay: Long): ReportRange {
    val today = todayEpochDay()
    return when (period) {
        ReportPeriod.DAILY -> ReportRange(today, today)
        ReportPeriod.WEEKLY -> ReportRange(today - WEEKLY_REPORT_DAYS + 1, today)
        // An unset or reversed custom range falls back to the weekly window.
        ReportPeriod.CUSTOM -> if (customStartDay >= 0 && customEndDay >= 0) {
            ReportRange(minOf(customStartDay, customEndDay), maxOf(customStartDay, customEndDay))
        } else {
            ReportRange(today - WEEKLY_REPORT_DAYS + 1, today)
        }
    }
}

/** One recent joiner: how many days back from the report's last day they joined, plus the notice nickname. */
private data class RecentJoin(val days: Int, val nickname: String)

/** One member's contribution: messages in the range, days they spoke, and their latest date. */
private data class MemberReport(
    val label: String,
    val messages: Long,
    val activeDays: Int,
    val lastDay: Long?,
    /** Days since joining when the member is new enough for a marker, else null. */
    val joinDays: Int? = null,
)

/** One day of activity: how many messages arrived and how many members sent them. */
private data class DailyActivity(val day: Long, val messages: Long, val activeMembers: Int)

/**
 * Numbers behind one report. [ranking] already carries display names and includes the user's own
 * messages; [typeCounts] keeps the raw message type codes so the labels stay localized at render
 * time, and [activity] breaks the covered days down into message and sender counts.
 */
private class StatisticsReport(
    val total: Long,
    val sent: Long,
    val ranking: List<MemberReport>,
    val typeCounts: List<Pair<Int, Long>>,
    val activity: List<DailyActivity>,
    val isGroupReport: Boolean,
    val coveredDays: Int,
) {
    val received: Long get() = total - sent
}

private fun Map<String, Any?>?.reportLong(key: String): Long =
    (this?.get(key) as? Number)?.toLong() ?: 0L

/** Stand-in code that merges every message type this module does not know into one line. */
private const val UNKNOWN_MESSAGE_TYPE = -1

private fun loadStatisticsReport(
    wxId: String,
    range: ReportRange,
    isGroupChat: Boolean,
    peerDisplayName: String,
    selfLabel: String,
    leftGroupLabel: String,
    includeLeftGroup: Boolean,
): StatisticsReport {
    val scale = createTimeScale(wxId)
    val (since, until) = range.window.bounds(scale)
    val timeCondition = buildString {
        appendExportConditions(since, until, SenderFilter.ALL, false, "")
    }

    val summary = WeDatabaseApi.executeQuery(
        """SELECT COUNT(*) AS msg_count,
                  SUM(CASE WHEN isSend = 1 THEN 1 ELSE 0 END) AS sent_count
           FROM message WHERE talker = ?$timeCondition""",
        arrayOf<Any>(wxId),
    ).firstOrNull()
    val total = summary.reportLong("msg_count")
    val sent = summary.reportLong("sent_count")

    val typeCounts = WeDatabaseApi.executeQuery(
        """SELECT type, COUNT(*) AS msg_count FROM message
           WHERE talker = ?$timeCondition
           GROUP BY type ORDER BY msg_count DESC""",
        arrayOf<Any>(wxId),
    ).map { row -> (row["type"] as Number).toInt() to row.reportLong("msg_count") }
        // Several host-only type codes share the "other message" label; merge them into one line.
        .groupBy { (code, _) -> if (MessageType.fromCode(code) == null) UNKNOWN_MESSAGE_TYPE else code }
        .map { (code, rows) -> code to rows.sumOf { it.second } }
        .sortedByDescending { it.second }

    // Per-member "active days" need a local-time day bucket, which the sender GROUP BY query
    // cannot provide, so they come from a second pass over the same range.
    val activeDaysBySender = HashMap<String, MutableSet<Long>>()
    val selfActiveDays = HashSet<Long>()
    val peerActiveDays = HashSet<Long>()
    WeDatabaseApi.rawQuery(
        "SELECT createTime, isSend, content FROM message WHERE talker = ?$timeCondition",
        arrayOf<Any>(wxId),
    ).use { cursor ->
        while (cursor.moveToNext()) {
            val day = millisToEpochDay(cursor.getLong(0) * scale)
            if (cursor.getInt(1) == 1) {
                selfActiveDays += day
                if (isGroupChat) activeDaysBySender.getOrPut(WeApi.selfWxId) { HashSet() } += day
                continue
            }
            if (!isGroupChat) {
                peerActiveDays += day
                continue
            }
            val sender = cursor.getString(2).substringBefore(':', "")
            if (GROUP_SENDER_PREFIX.matches(sender)) {
                activeDaysBySender.getOrPut(sender) { HashSet() } += day
            }
        }
    }

    val ranking = mutableListOf<MemberReport>()
    val recentJoins = if (isGroupChat) loadRecentJoinDays(wxId, range.endDay, scale) else emptyMap()
    if (isGroupChat) {
        val names = loadGroupSenderNames(wxId)
        val selfWxId = WeApi.selfWxId
        val spokenMembers = HashSet<String>()
        WeDatabaseApi.executeQuery(
            """SELECT substr(content, 1, instr(content, ':') - 1) AS sender, COUNT(*) AS msg_count
               FROM message
               WHERE talker = ? AND isSend = 0 AND instr(content, ':') > 0$timeCondition
               GROUP BY sender""",
            arrayOf<Any>(wxId),
        ).forEach { row ->
            val sender = row["sender"] as String
            // System notices have no wxId prefix, and their markup contains colons inside URLs, so
            // the substring before the first colon is garbage rather than a sender.
            if (!GROUP_SENDER_PREFIX.matches(sender)) return@forEach
            val memberName = names[sender]
            val joinInfo = recentJoins[sender]
            // A member missing from the member table is normally skipped, but a recent join notice
            // proves they are in the group, so fresh joiners stay in the ranking.
            if (memberName == null && joinInfo == null && !includeLeftGroup) return@forEach
            val fallbackName = WeDatabaseApi.getDisplayName(sender).takeIf { it != sender } ?: sender
            val label = when {
                memberName != null -> memberName
                joinInfo != null && joinInfo.nickname.isNotEmpty() -> joinInfo.nickname
                joinInfo != null -> fallbackName
                // The sender already left the group: use the contact profile and mark it.
                else -> leftGroupLabel.format(fallbackName)
            }
            spokenMembers += sender
            ranking += MemberReport(
                label = label,
                messages = row.reportLong("msg_count"),
                activeDays = activeDaysBySender[sender]?.size ?: 0,
                lastDay = activeDaysBySender[sender]?.maxOrNull(),
                joinDays = joinInfo?.days,
            )
        }

        // Members who sent nothing in the range still belong in the report, so the ranking also
        // lists the silent ones with a count of zero.
        val silentMembers = names.entries
            .filter { (memberWxId, _) -> memberWxId != selfWxId && memberWxId !in spokenMembers }
            .sortedBy { it.value }
        silentMembers.forEach { (memberWxId, label) ->
            ranking += MemberReport(label, 0, 0, null, recentJoins[memberWxId]?.days)
        }
        // A join notice can name members the member table does not expose yet, so the notice itself
        // also feeds the ranking; otherwise fresh joiners would never show up.
        recentJoins.entries
            .filter { (memberWxId, _) ->
                memberWxId != selfWxId && memberWxId !in spokenMembers && memberWxId !in names
            }
            .sortedBy { it.key }
            .forEach { (memberWxId, joinInfo) ->
                val name = joinInfo.nickname.ifEmpty {
                    WeDatabaseApi.getDisplayName(memberWxId).takeIf { it != memberWxId } ?: memberWxId
                }
                ranking += MemberReport(name, 0, 0, null, joinInfo.days)
            }
    } else if (total > sent) {
        ranking += MemberReport(peerDisplayName, total - sent, peerActiveDays.size, peerActiveDays.maxOrNull())
    }
    if (sent > 0) {
        ranking += MemberReport(
            selfLabel,
            sent,
            selfActiveDays.size,
            selfActiveDays.maxOrNull(),
            recentJoins[WeApi.selfWxId]?.days,
        )
    } else if (isGroupChat) {
        ranking += MemberReport(selfLabel, 0, 0, null, recentJoins[WeApi.selfWxId]?.days)
    }

    // A single-day report still benefits from a trend, so it covers the latest week instead.
    val activityRange = if (range.endDay > range.startDay) {
        range
    } else {
        ReportRange(range.endDay - WEEKLY_REPORT_DAYS + 1, range.endDay)
    }
    val (activitySince, activityUntil) = activityRange.window.bounds(scale)
    val activityCondition = buildString {
        appendExportConditions(activitySince, activityUntil, SenderFilter.ALL, false, "")
    }
    val dayMessages = HashMap<Long, Long>()
    val daySenders = HashMap<Long, MutableSet<String>>()
    val activitySql = if (isGroupChat) {
        "SELECT createTime, isSend, content FROM message WHERE talker = ?$activityCondition"
    } else {
        "SELECT createTime FROM message WHERE talker = ?$activityCondition"
    }
    WeDatabaseApi.rawQuery(activitySql, arrayOf<Any>(wxId)).use { cursor ->
        while (cursor.moveToNext()) {
            // SQLite has no reliable local-time day bucketing, so group by epoch day in Kotlin.
            val day = millisToEpochDay(cursor.getLong(0) * scale)
            dayMessages[day] = (dayMessages[day] ?: 0L) + 1
            if (!isGroupChat) continue
            val sender = if (cursor.getInt(1) == 1) {
                WeApi.selfWxId
            } else {
                cursor.getString(2).substringBefore(':', "")
            }
            if (GROUP_SENDER_PREFIX.matches(sender)) {
                daySenders.getOrPut(day) { HashSet() } += sender
            }
        }
    }
    val activity = (activityRange.startDay..activityRange.endDay).map { day ->
        DailyActivity(
            day = day,
            messages = dayMessages[day] ?: 0L,
            activeMembers = daySenders[day]?.size ?: 0,
        )
    }

    return StatisticsReport(
        total = total,
        sent = sent,
        ranking = ranking.sortedByDescending { it.messages },
        typeCounts = typeCounts,
        activity = activity,
        isGroupReport = isGroupChat,
        coveredDays = (range.endDay - range.startDay + 1).toInt(),
    )
}

private fun statisticsTypeLabel(context: Context, code: Int): String =
    MessageType.fromCode(code)?.let { context.localizedChatString(it.displayNameRes) }
        ?: context.localizedChatString(R.string.chat_history_export_other_message)

/**
 * Finds the members who joined within [RECENT_JOIN_DAYS] of [endDay]. Join notices only exist as
 * system-message XML in the history, so only the latest week is read.
 */
private fun loadRecentJoinDays(wxId: String, endDay: Long, scale: Long): Map<String, RecentJoin> {
    val startDay = endDay - RECENT_JOIN_DAYS + 1
    val (since, until) = ReportRange(startDay, endDay).window.bounds(scale)
    val condition = buildString {
        appendExportConditions(since, until, SenderFilter.ALL, false, "")
    }
    val joinDays = HashMap<String, RecentJoin>()
    WeDatabaseApi.rawQuery(
        """SELECT createTime, content FROM message WHERE talker = ?
           AND (instr(content, 'sysmsg') > 0 OR instr(content, '加入') > 0)$condition""",
        arrayOf<Any>(wxId),
    ).use { cursor ->
        while (cursor.moveToNext()) {
            val content = cursor.getString(1) ?: continue
            val day = millisToEpochDay(cursor.getLong(0) * scale)
            val days = (endDay - day + 1).toInt()
            joinNoticeMembers(content).forEach { (memberWxId, nickname) ->
                // A member who left and rejoined appears again; the latest join notice wins.
                val known = joinDays[memberWxId]
                joinDays[memberWxId] = if (known != null && known.days < days) {
                    RecentJoin(known.days, known.nickname)
                } else {
                    RecentJoin(days, nickname)
                }
            }
        }
    }
    return joinDays
}

/** Reads the joining members' wxIds and nicknames from a join notice, or nothing when it is not one. */
private fun joinNoticeMembers(content: String): List<Pair<String, String>> {
    // Some clients store the notice markup HTML-escaped, so decode before looking for the XML.
    val markup = content
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
    if (!JOIN_NOTICE_TEXT.containsMatchIn(markup)) return emptyList()
    val sysmsgStart = markup.indexOf("<sysmsg")
    if (sysmsgStart < 0) return emptyList()
    val body = markup.substring(sysmsgStart)
    // Invites list every joiner under "names"; QR-code joins only name the joiner.
    val joinerLink = if (body.contains("通过扫描")) {
        JOIN_SINGLE_LINK.find(body)?.value
    } else {
        JOIN_NAMES_LINK.find(body)?.value
    }
    val block = joinerLink ?: return emptyList()
    return JOIN_MEMBER_BLOCK.findAll(block).mapNotNull { member ->
        val memberWxId = JOIN_MEMBER_WXID.find(member.value)?.groupValues?.get(1)?.trim().orEmpty()
        if (!GROUP_SENDER_PREFIX.matches(memberWxId)) return@mapNotNull null
        val nickname = JOIN_MEMBER_NICKNAME.find(member.value)?.groupValues?.get(1)?.trim().orEmpty()
        memberWxId to nickname
    }.toList()
}

/**
 * Renders one ranking entry as two lines: the rank with totals first, then the pace underneath.
 * Phone-width export viewers wrap a single long line, so the numbers get their own indented line.
 */
private fun statisticsMemberLine(
    context: Context,
    member: MemberReport,
    coveredDays: Int,
    rank: Int,
): String {
    val joinSuffix = member.joinDays?.let {
        context.localizedChatString(R.string.chat_statistics_report_member_new_join, it)
    }.orEmpty()
    if (member.messages == 0L) {
        return context.localizedChatString(
            R.string.chat_statistics_report_member_silent,
            rank,
            member.label,
        ) + joinSuffix
    }
    val dailyAverage = "%.1f".format(member.messages.toDouble() / coveredDays)
    val head = context.localizedChatString(
        R.string.chat_statistics_report_member_stats,
        rank,
        member.label,
        member.messages,
        member.activeDays,
    )
    val detail = context.localizedChatString(
        R.string.chat_statistics_report_member_detail,
        dailyAverage,
        formatEpochDay(member.lastDay!!),
    )
    return head + "\n" + detail + joinSuffix
}

private fun buildStatisticsReportText(
    context: Context,
    wxId: String,
    displayName: String,
    period: ReportPeriod,
    range: ReportRange,
    report: StatisticsReport,
): String {
    val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    val rangeLabel = if (range.startDay == range.endDay) {
        formatEpochDay(range.startDay)
    } else {
        context.localizedChatString(
            R.string.chat_history_export_custom_range,
            formatEpochDay(range.startDay),
            formatEpochDay(range.endDay),
        )
    }
    fun line(label: String, count: Long) =
        context.localizedChatString(R.string.chat_statistics_report_line, label, count)

    return buildString {
        appendLine(
            context.localizedChatString(
                R.string.chat_statistics_report_header,
                context.localizedChatString(period.labelRes),
            )
        )
        appendLine(
            context.localizedChatString(R.string.chat_statistics_report_conversation, displayName, wxId)
        )
        appendLine(context.localizedChatString(R.string.chat_statistics_report_range, rangeLabel))
        appendLine(
            context.localizedChatString(
                R.string.chat_statistics_report_generated,
                timeFormat.format(Date()),
            )
        )
        appendLine()
        appendLine(
            context.localizedChatString(
                R.string.chat_statistics_report_totals,
                report.total,
                report.sent,
                report.received,
            )
        )
        appendLine(
            context.localizedChatString(
                R.string.chat_statistics_report_ranking,
                report.ranking.size,
                report.ranking.count { it.messages == 0L },
            )
        )
        report.ranking.forEachIndexed { index, member ->
            appendLine(statisticsMemberLine(context, member, report.coveredDays, index + 1))
        }
        appendLine()
        appendLine(context.localizedChatString(R.string.chat_statistics_report_types))
        report.typeCounts.forEach { (code, count) ->
            appendLine(line(statisticsTypeLabel(context, code), count))
        }
        appendLine()
        appendLine(
            context.localizedChatString(
                R.string.chat_statistics_report_activity,
                report.activity.size,
            )
        )
        report.activity.forEach { day ->
            if (report.isGroupReport) {
                appendLine(
                    context.localizedChatString(
                        R.string.chat_statistics_report_activity_line,
                        formatEpochDay(day.day),
                        day.messages,
                        day.activeMembers,
                    )
                )
            } else {
                appendLine(line(formatEpochDay(day.day), day.messages))
            }
        }
    }
}

/** Writes the report and returns the visible path and message count, or null. */
private fun exportStatisticsReport(
    context: Context,
    wxId: String,
    displayName: String,
    period: ReportPeriod,
    range: ReportRange,
    report: StatisticsReport,
): Pair<String, Int>? {
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val safeName = displayName.replace(Regex("[\\\\/:*?\"<>|\\s]"), "_").take(40)
    val kind = when (period) {
        ReportPeriod.DAILY -> "daily"
        ReportPeriod.WEEKLY -> "weekly"
        ReportPeriod.CUSTOM -> "custom"
    }
    val fileName = "${safeName}_${kind}_$stamp.txt"

    val target = try {
        openExportTarget(context, fileName)
    } catch (ex: Exception) {
        WeLogger.e(TAG, "failed to create statistics report target; wxid=$wxId", ex)
        return null
    }
    try {
        target.stream.writer(Charsets.UTF_8).buffered(EXPORT_BUFFER_SIZE).use { writer ->
            writer.write(buildStatisticsReportText(context, wxId, displayName, period, range, report))
        }
        target.onSuccess()
    } catch (ex: Exception) {
        WeLogger.e(TAG, "failed to export statistics report; wxid=$wxId", ex)
        runCatching { target.stream.close() }
        runCatching { target.onFailure() }
        return null
    }

    return target.path to report.total.toInt()
}

/** Per-conversation daily/weekly statistics report entry on the profile screen. */
object ChatStatisticsReport : SwitchFeature(), WeContactPrefsScreenApi.IContactInfoProvider {

    override val technicalId = "统计报表导出"
    override val nameRes = R.string.feature_chat_statistics_report_name
    override val categoryIds = listOf(FeatureCategoryIds.CONTACTS_GROUPS, FeatureCategoryIds.CONTACT_DETAILS)
    override val descriptionRes = R.string.feature_chat_statistics_report_description

    override val defaultEnabled = true

    override fun onEnable() {
        WeContactPrefsScreenApi.addProvider(this)
    }

    override fun onDisable() {
        WeContactPrefsScreenApi.removeProvider(this)
    }

    override fun getContactInfoItem(activity: Activity): List<WeContactPrefsScreenApi.PreferenceItem> {
        if (!WeDatabaseApi.isReady) return emptyList()
        val wxId = activity.currentWxId ?: return emptyList()

        val isGroupChat = wxId.isGroupChatWxId
        if (isGroupChat) {
            if (activity.javaClass.name != ChatroomInfoUI::class.java.name) return emptyList()
        } else {
            if (activity.javaClass.name != ContactInfoUI::class.java.name) return emptyList()
            // Official accounts cannot be reported on from this screen.
            if (wxId.startsWith("gh_")) return emptyList()
            if (WeDatabaseApi.getFriend(wxId) == null) return emptyList()
        }

        return listOf(
            WeContactPrefsScreenApi.PreferenceItem(
                title = activity.localizedContactsString(R.string.feature_chat_statistics_report_name),
                summary = activity.localizedContactsString(R.string.feature_chat_statistics_report_description),
                position = if (isGroupChat) 5 else 2,
                onClick = onClick@{ itemActivity ->
                    showChatStatisticsReportDialog(itemActivity, wxId)
                },
            )
        )
    }
}

fun showChatStatisticsReportDialog(context: Context, wxId: String) {
    showComposeDialog(context) {
        val hostDialog = dialog
        val isGroupChat = wxId.isGroupChatWxId
        var period by remember { mutableStateOf(rememberedReportPeriod()) }
        var customStartDay by remember {
            mutableStateOf(reportCustomStartDay.takeIf { it >= 0 } ?: (todayEpochDay() - WEEKLY_REPORT_DAYS + 1))
        }
        var customEndDay by remember {
            mutableStateOf(reportCustomEndDay.takeIf { it >= 0 } ?: todayEpochDay())
        }
        val range = remember(period, customStartDay, customEndDay) {
            reportRange(period, customStartDay, customEndDay)
        }
        var includeLeftGroup by remember { mutableStateOf(reportIncludeLeftGroup) }
        var displayName by remember(wxId) { mutableStateOf("") }
        var report by remember(wxId, range, includeLeftGroup) {
            mutableStateOf<StatisticsReport?>(null)
        }
        var exporting by remember { mutableStateOf(false) }
        var result by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()

        LaunchedEffect(wxId, range, includeLeftGroup) {
            report = null
            result = null
            val name = withContext(Dispatchers.IO) { WeDatabaseApi.getDisplayName(wxId) }
            displayName = name
            val selfLabel = context.localizedChatString(R.string.chat_history_export_self)
            val leftGroupLabel = context.localizedChatText(R.string.chat_history_export_left_group)
            report = withContext(Dispatchers.IO) {
                loadStatisticsReport(
                    wxId,
                    range,
                    isGroupChat,
                    name.ifBlank { wxId },
                    selfLabel,
                    leftGroupLabel,
                    includeLeftGroup,
                )
            }
        }
        // Dismissing mid-export would leave a partially written file behind.
        LaunchedEffect(exporting) { hostDialog.setCancelable(!exporting) }

        AlertDialogContent(
            modifier = Modifier.fillMaxWidth(),
            title = { Text(stringResource(R.string.chat_statistics_report_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SegmentedColumn(
                        title = stringResource(R.string.chat_statistics_report_period),
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        item {
                            RadioButtonWidget(
                                title = stringResource(R.string.chat_statistics_report_daily),
                                iconPlaceholder = false,
                                selected = period == ReportPeriod.DAILY,
                                enabled = !exporting,
                                trailingDivider = true,
                                onClick = {
                                    period = ReportPeriod.DAILY
                                    reportPeriod = ReportPeriod.DAILY.ordinal
                                },
                            )
                        }
                        item {
                            RadioButtonWidget(
                                title = stringResource(R.string.chat_statistics_report_weekly),
                                iconPlaceholder = false,
                                selected = period == ReportPeriod.WEEKLY,
                                enabled = !exporting,
                                trailingDivider = true,
                                onClick = {
                                    period = ReportPeriod.WEEKLY
                                    reportPeriod = ReportPeriod.WEEKLY.ordinal
                                },
                            )
                        }
                        item {
                            RadioButtonWidget(
                                title = stringResource(R.string.chat_statistics_report_custom),
                                iconPlaceholder = false,
                                selected = period == ReportPeriod.CUSTOM,
                                enabled = !exporting,
                                onClick = {
                                    period = ReportPeriod.CUSTOM
                                    reportPeriod = ReportPeriod.CUSTOM.ordinal
                                },
                            )
                        }
                        if (period == ReportPeriod.CUSTOM) {
                            item {
                                ExportDateRow(
                                    title = stringResource(R.string.chat_history_export_start_date),
                                    epochDay = customStartDay,
                                    enabled = !exporting,
                                ) {
                                    customStartDay = it
                                    reportCustomStartDay = it
                                    result = null
                                }
                            }
                            item {
                                ExportDateRow(
                                    title = stringResource(R.string.chat_history_export_end_date),
                                    epochDay = customEndDay,
                                    enabled = !exporting,
                                ) {
                                    customEndDay = it
                                    reportCustomEndDay = it
                                    result = null
                                }
                            }
                        }
                    }

                    if (isGroupChat) {
                        SegmentedColumn(
                            modifier = Modifier.padding(top = 12.dp),
                            title = stringResource(R.string.chat_statistics_report_ranking_group),
                            contentPadding = PaddingValues(0.dp),
                        ) {
                            item {
                                SwitchWidget(
                                    title = stringResource(R.string.chat_statistics_report_include_left_group),
                                    description = stringResource(
                                        R.string.chat_statistics_report_include_left_group_description
                                    ),
                                    enabled = !exporting,
                                    checked = includeLeftGroup,
                                    onCheckedChange = {
                                        includeLeftGroup = it
                                        reportIncludeLeftGroup = it
                                        result = null
                                    },
                                )
                            }
                        }
                    }

                    Column(Modifier.padding(top = 12.dp)) {
                        val current = report
                        val statusText = when {
                            current == null -> stringResource(R.string.chat_history_export_counting)
                            current.total == 0L -> stringResource(R.string.chat_history_export_empty)
                            else -> stringResource(
                                R.string.chat_history_export_message_count,
                                current.total,
                            )
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        result?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !exporting && (report?.total ?: 0L) > 0L,
                    onClick = {
                        val current = report ?: return@Button
                        exporting = true
                        result = null
                        scope.launch {
                            val exported = withContext(Dispatchers.IO) {
                                exportStatisticsReport(
                                    context = context,
                                    wxId = wxId,
                                    displayName = displayName.ifBlank { wxId },
                                    period = period,
                                    range = range,
                                    report = current,
                                )
                            }
                            exporting = false
                            val text = if (exported == null) {
                                context.localizedChatString(R.string.chat_history_export_failed)
                            } else {
                                context.localizedChatString(
                                    R.string.chat_history_export_success,
                                    exported.first,
                                    exported.second,
                                )
                            }
                            result = text
                            showToastSuspend(context, text)
                        }
                    },
                ) {
                    Text(
                        stringResource(
                            if (exporting) R.string.chat_history_export_in_progress
                            else R.string.chat_history_export_button
                        )
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss, enabled = !exporting) {
                    Text(stringResource(R.string.dialog_close))
                }
            },
        )
    }
}
