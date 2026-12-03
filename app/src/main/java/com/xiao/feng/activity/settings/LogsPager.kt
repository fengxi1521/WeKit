
package com.xiao.feng.activity.settings

import com.xiao.feng.utils.fs.copyTo
import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Delete_sweep
import com.composables.icons.materialsymbols.outlined.Expand_more
import com.composables.icons.materialsymbols.outlined.Keyboard_double_arrow_down
import com.composables.icons.materialsymbols.outlined.Keyboard_double_arrow_up
import com.composables.icons.materialsymbols.outlined.More_vert
import com.composables.icons.materialsymbols.outlined.Refresh
import com.composables.icons.materialsymbols.outlined.Save
import com.composables.icons.materialsymbols.outlined.Share
import com.xiao.feng.R
import com.xiao.feng.activity.TransparentActivity
import com.xiao.feng.i18n.LocalXiaoFengLocalizedContext
import com.xiao.feng.ui.content.m3.BaseItemContainer
import com.xiao.feng.ui.content.m3.DropDownMenuWidget
import com.xiao.feng.ui.content.m3.DropdownOption
import com.xiao.feng.ui.content.m3.xfPageBackground
import com.xiao.feng.utils.HostInfo
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.android.showToastSuspend
import com.xiao.feng.utils.crash.CrashLogsManager
import com.xiao.feng.utils.formatBytesSize
import com.xiao.feng.utils.formatEpoch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.name
import kotlin.io.path.readText
import androidx.compose.animation.core.tween as animTween

private const val LOGS_TAG = "SettingsActivity"

/** Which log kind a page is showing. */
private enum class LogKind { RUN, FEATURE, CRASH }

private data class LogRefreshRequest(
    val generation: Int,
    val kind: LogKind,
    val ownsPullIndicator: Boolean,
)

// ---------------------------------------------------------------------------
//  Parsed models
// ---------------------------------------------------------------------------

/** One run-log entry: a header line plus any continuation (stack-trace) lines folded into [message]. */
private data class RunLogEntry(
    val time: String?,
    val level: Char?,
    val tag: String?,
    val message: String,
)

/** One crash-report section: a "==== Title ====" block and the body lines beneath it. */
private data class CrashSection(
    val title: String,
    val body: String,
)

// WeLogger writes each entry as: "$ts $level/$TAG $tag: $msg"
//   ts    = yyyy-MM-dd HH:mm:ss.SSS
//   level = one of V D I W E A
//   $TAG  = BuildConfig.TAG (the module tag), $tag = caller tag
// e.g. "2026-07-05 14:30:22.123 E/XiaoFeng AggregateChats: something failed"
// Groups: 1=date 2=time(+ms) 3=level 4=moduleTag 5=callerTag 6=message
private val RUN_LOG_REGEX = Regex(
    """^(\d{4}-\d{2}-\d{2}) (\d{2}:\d{2}:\d{2}\.\d{3}) ([VDIWEAF])/(\S+)\s+([^:]*): (.*)$""",
)

/**
 * Parses raw run-log lines into [RunLogEntry] cards. A line matching [RUN_LOG_REGEX] starts a new
 * card; any other line (stack-trace continuation, multi-line message) folds into the previous card
 * so multi-line entries stay together. Leading orphan lines become metadata-less cards.
 */
private fun parseRunLog(text: String): List<RunLogEntry> {
    val out = ArrayList<RunLogEntry>()
    for (line in text.lineSequence()) {
        if (line.isEmpty() && out.isEmpty()) continue
        val m = RUN_LOG_REGEX.matchEntire(line)
        when {
            m != null -> {
                val (_, time, level, _, tag, msg) = m.destructured
                out.add(
                    RunLogEntry(
                        time = time,
                        level = level.firstOrNull(),
                        tag = tag.trim().ifEmpty { null },
                        message = msg,
                    ),
                )
            }

            out.isNotEmpty() -> {
                val prev = out.removeAt(out.size - 1)
                out.add(prev.copy(message = if (prev.message.isEmpty()) line else prev.message + "\n" + line))
            }

            else -> out.add(RunLogEntry(time = null, level = null, tag = null, message = line))
        }
    }
    return out
}

/**
 * Splits a crash report into [CrashSection] cards. The report format (see CrashInfoCollector) is a
 * sequence of `"===="` fenced blocks: a fence line, a title line, a fence line, then the body up to
 * the next fence. Any preamble before the first section becomes its own untitled card.
 */
private fun parseCrashLog(text: String): List<CrashSection> {
    val lines = text.lines()
    val fence = "========================================"
    val out = ArrayList<CrashSection>()

    var i = 0
    val preamble = StringBuilder()
    // Collect anything before the first fenced title as a preamble card.
    while (i < lines.size && !(lines[i] == fence && i + 2 < lines.size && lines[i + 2] == fence)) {
        preamble.appendLine(lines[i]); i++
    }
    val pre = preamble.toString().trim()
    if (pre.isNotEmpty()) out.add(CrashSection(title = "", body = pre))

    while (i < lines.size) {
        // Expect: fence / title / fence / body...
        if (lines[i] == fence && i + 2 < lines.size && lines[i + 2] == fence) {
            val title = lines[i + 1].trim()
            i += 3
            val body = StringBuilder()
            while (i < lines.size && !(lines[i] == fence && i + 2 < lines.size && lines[i + 2] == fence)) {
                body.appendLine(lines[i]); i++
            }
            out.add(CrashSection(title = title, body = body.toString().trim()))
        } else {
            i++
        }
    }
    return out
}

// ---------------------------------------------------------------------------
//  File operations: share (FileProvider) + save (SAF)
// ---------------------------------------------------------------------------

/**
 * Shares a log file as a text/plain attachment. Uses WeChat's built-in FileProvider authority
 * (`<host>.external.fileprovider`, whose paths cover external + root storage) since this activity
 * runs inside the host process. Falls back to sharing the file's text inline if the provider throws.
 */
private fun shareLogFile(context: Context, localizedContext: Context, file: Path) {
    val f = file.toFile()
    val authority = "${HostInfo.packageName}.external.fileprovider"
    val sendIntent = runCatching {
        val uri = FileProvider.getUriForFile(context, authority, f)
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, f.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }.getOrElse {
        WeLogger.w(LOGS_TAG, "FileProvider share failed, falling back to inline text", it)
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, f.name)
            putExtra(Intent.EXTRA_TEXT, runCatching { file.readText() }.getOrDefault(""))
        }
    }
    val chooser = Intent.createChooser(
        sendIntent,
        localizedContext.getString(R.string.logs_share_chooser),
    )
        .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
    runCatching { context.startActivity(chooser) }
        .onFailure { WeLogger.e(LOGS_TAG, "failed to launch share chooser", it) }
}

/**
 * Opens the system document creator so the user can save a copy of [file] wherever they choose,
 * mirroring the config-export flow in SettingsActivity.
 */
private fun saveLogFile(context: Context, localizedContext: () -> Context, file: Path) {
    TransparentActivity.launch(context) {
        val launcher = registerForActivityResult(
            ActivityResultContracts.CreateDocument("text/plain"),
        ) { uri ->
            if (uri == null) {
                finish(); return@registerForActivityResult
            }
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri, "w")!!.use { out ->
                        file.copyTo(out)
                    }
                }.onFailure {
                    WeLogger.e(LOGS_TAG, "failed to save log", it)
                    showToastSuspend(localizedContext().getString(R.string.logs_save_failed))
                }.onSuccess {
                    showToastSuspend(localizedContext().getString(R.string.logs_save_success))
                }
                withContext(Dispatchers.Main) { finish() }
            }
        }
        launcher.launch(file.name)
    }
}

private val LOGS_BOTTOM_BAR_INSET = 88.dp
private val LOGS_CONTENT_BOTTOM_INSET = 96.dp
private const val LOG_SCROLL_ANIMATION_THRESHOLD = 500

private val LOG_TABS = listOf(LogKind.RUN, LogKind.FEATURE, LogKind.CRASH)

// ---------------------------------------------------------------------------
//  Page 2 — Logs
// ---------------------------------------------------------------------------

@Composable
fun LogsPager() {
    val context = LocalComponentActivity.current
    val localizedContext by rememberUpdatedState(LocalXiaoFengLocalizedContext.current)
    val scope = rememberCoroutineScope()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val kind = LOG_TABS[selectedTab]
    val pagerState = rememberPagerState(initialPage = selectedTab, pageCount = { LOG_TABS.size })

    // One LazyListState per tab, retained across refreshes so scroll position survives a reload.
    val runListState = rememberLazyListState()
    val featureListState = rememberLazyListState()
    val crashListState = rememberLazyListState()

    var refreshGeneration by remember { mutableIntStateOf(0) }
    val refreshRequests = remember { mutableStateMapOf<LogKind, LogRefreshRequest>() }
    val activePullRequests = remember { mutableStateMapOf<LogKind, LogRefreshRequest>() }
    // Keep each tab's selection independent while both pages remain composed.
    val currentFiles = remember { mutableStateMapOf<LogKind, Path?>() }
    val currentFile = currentFiles[kind]
    var menuExpanded by remember { mutableStateOf(false) }

    fun requestRefresh(targetKind: LogKind, fromPull: Boolean) {
        val ownsPullIndicator = fromPull || activePullRequests[targetKind] != null
        val request = LogRefreshRequest(++refreshGeneration, targetKind, ownsPullIndicator)
        refreshRequests[targetKind] = request
        if (ownsPullIndicator) activePullRequests[targetKind] = request
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            Column(
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .clip(RoundedCornerShape(28.dp))
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
                        .border(
                            1.dp,
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                            RoundedCornerShape(28.dp),
                        )
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.nav_logs),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = {
                        currentFile?.let { shareLogFile(context, localizedContext, it) }
                            ?: scope.launch {
                                showToastSuspend(localizedContext.getString(R.string.logs_nothing_to_share))
                            }
                    }) {
                        Icon(
                            imageVector = MaterialSymbols.Outlined.Share,
                            contentDescription = stringResource(R.string.logs_share),
                        )
                    }
                    IconButton(onClick = {
                        currentFile?.let { saveLogFile(context, { localizedContext }, it) }
                            ?: scope.launch {
                                showToastSuspend(localizedContext.getString(R.string.logs_nothing_to_save))
                            }
                    }) {
                        Icon(
                            imageVector = MaterialSymbols.Outlined.Save,
                            contentDescription = stringResource(R.string.logs_save),
                        )
                    }
                    // Overflow menu anchored to the icon, matching the Settings-page dropdown style.
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(
                            imageVector = MaterialSymbols.Outlined.More_vert,
                            contentDescription = stringResource(R.string.accessibility_overflow_menu),
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.logs_refresh)) },
                            leadingIcon = { Icon(MaterialSymbols.Outlined.Refresh, null) },
                            onClick = {
                                menuExpanded = false
                                requestRefresh(kind, fromPull = false)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.logs_clear)) },
                            leadingIcon = { Icon(MaterialSymbols.Outlined.Delete_sweep, null) },
                            onClick = {
                                menuExpanded = false
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        when (kind) {
                                            LogKind.RUN, LogKind.FEATURE -> WeLogger.allLogFiles
                                                .forEach { runCatching { it.toFile().delete() } }

                                            LogKind.CRASH -> CrashLogsManager.deleteAllCrashLogs()
                                        }
                                    }
                                    requestRefresh(kind, fromPull = false)
                                }
                            },
                        )
                    }
                }
                LogTabStrip(
                    selectedIndex = selectedTab,
                    onSelected = { index ->
                        selectedTab = index
                        scope.launch { pagerState.animateScrollToPage(index) }
                    },
                )
            }
        },
    ) { innerPadding ->
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 0,
            userScrollEnabled = false,
            key = { LOG_TABS[it] },
        ) { page ->
            val k = LOG_TABS[page]
            val request = refreshRequests[k]
            LogTabContent(
                kind = k,
                listState = when (k) {
                    LogKind.RUN -> runListState
                    LogKind.FEATURE -> featureListState
                    LogKind.CRASH -> crashListState
                },
                innerPadding = innerPadding,
                refreshRequest = request,
                isPullRefreshing = activePullRequests[k] == request && request?.ownsPullIndicator == true,
                onRefreshRequested = { requestRefresh(k, fromPull = true) },
                onRefreshFinished = { completedRequest ->
                    if (activePullRequests[k] == completedRequest) activePullRequests.remove(k)
                },
                onCurrentFileChange = { currentFiles[k] = it },
            )
        }
    }
}

/**
 * Flat two-tab strip with a short underline under the active tab. It replaces the Material
 * [PrimaryTabRow] so the log header matches the rest of the editorial chrome.
 */
@Composable
private fun LogTabStrip(
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(shape)
            .background(scheme.surface.copy(alpha = 0.70f))
            .border(1.dp, scheme.primary.copy(alpha = 0.14f), shape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        LOG_TABS.forEachIndexed { index, kind ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(shape)
                    .background(if (selected) scheme.primary else Color.Transparent)
                    .clickable { onSelected(index) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(
                        when (kind) {
                            LogKind.RUN -> R.string.logs_tab_runtime
                            LogKind.FEATURE -> R.string.logs_tab_feature
                            LogKind.CRASH -> R.string.logs_tab_crash
                        },
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) scheme.onPrimary else scheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LogTabContent(
    kind: LogKind,
    listState: LazyListState,
    innerPadding: PaddingValues,
    refreshRequest: LogRefreshRequest?,
    isPullRefreshing: Boolean,
    onRefreshRequested: () -> Unit,
    onRefreshFinished: (LogRefreshRequest) -> Unit,
    onCurrentFileChange: (Path?) -> Unit,
) {
    val localizedContext by rememberUpdatedState(LocalXiaoFengLocalizedContext.current)
    val pullToRefreshState = rememberPullToRefreshState()
    // Files available for this tab, newest first.
    var files by remember(kind) { mutableStateOf<List<Path>>(emptyList()) }
    var selectedIndex by rememberSaveable(kind) { mutableIntStateOf(0) }
    // Parsed content of the selected file (type depends on kind).
    var runEntries by remember(kind) { mutableStateOf<List<RunLogEntry>>(emptyList()) }
    var crashSections by remember(kind) { mutableStateOf<List<CrashSection>>(emptyList()) }
    var loading by remember(kind) { mutableStateOf(true) }
    // Whether the file listing has completed at least once, avoiding a transient empty state.
    var listed by remember(kind) { mutableStateOf(false) }
    var fileReadGeneration by remember(kind) { mutableIntStateOf(0) }
    var handledRefreshGeneration by remember(kind) { mutableIntStateOf(0) }
    // 「功能日志」按 tag 过滤; null 表示显示全部功能。
    var featureTag by remember(kind) { mutableStateOf<String?>(null) }
    val featureTags = remember(runEntries) {
        runEntries.mapNotNull { it.tag }.distinct().sorted()
    }
    val visibleRunEntries = if (kind == LogKind.FEATURE && featureTag != null) {
        runEntries.filter { it.tag == featureTag }
    } else {
        runEntries
    }
    val operationToken = remember(kind, refreshRequest?.generation, fileReadGeneration) { Any() }
    val currentOperationToken by rememberUpdatedState(operationToken)

    // One cancellation-keyed lifecycle owns listing, selection normalization, reading, and parsing.
    LaunchedEffect(kind, refreshRequest?.generation, fileReadGeneration) {
        val shouldRelist = !listed || refreshRequest != null && refreshRequest.generation != handledRefreshGeneration
        var completedSuccessfully = false
        loading = true
        try {
            if (shouldRelist) {
                val result = withContext(Dispatchers.IO) {
                    when (kind) {
                        LogKind.RUN, LogKind.FEATURE -> WeLogger.allLogFiles
                        LogKind.CRASH -> CrashLogsManager.allCrashLogs
                    }
                }
                files = result
                val normalizedIndex = if (result.isEmpty()) 0 else selectedIndex.coerceIn(result.indices)
                if (selectedIndex != normalizedIndex) selectedIndex = normalizedIndex
                listed = true
                refreshRequest?.let { handledRefreshGeneration = it.generation }
            }

            val selectedFile = files.getOrNull(selectedIndex)
            onCurrentFileChange(selectedFile)
            if (selectedFile == null) {
                runEntries = emptyList()
                crashSections = emptyList()
            } else {
                val text = withContext(Dispatchers.IO) { readLog(localizedContext, selectedFile) }
                when (kind) {
                    LogKind.RUN, LogKind.FEATURE -> runEntries =
                        withContext(Dispatchers.Default) { parseRunLog(text) }

                    LogKind.CRASH -> crashSections = withContext(Dispatchers.Default) { parseCrashLog(text) }
                }
            }
            completedSuccessfully = true
        } catch (e: CancellationException) {
            throw e
        } finally {
            if (currentOperationToken === operationToken) {
                loading = false
                if (completedSuccessfully) refreshRequest?.let(onRefreshFinished)
            }
        }
    }

    // 日志页打开期间自动跟随文件变化, 不必手动刷新或强杀宿主才能看到最新记录。
    LaunchedEffect(kind, files, selectedIndex) {
        val selectedFile = files.getOrNull(selectedIndex) ?: return@LaunchedEffect
        var lastSignature = -1L
        while (isActive) {
            delay(2000)
            val signature = runCatching {
                selectedFile.fileSize() * 31 + selectedFile.getLastModifiedTime().toMillis()
            }.getOrDefault(-1L)
            if (signature == lastSignature) continue
            lastSignature = signature
            val text = withContext(Dispatchers.IO) { readLog(localizedContext, selectedFile) }
            when (kind) {
                LogKind.RUN, LogKind.FEATURE -> runEntries =
                    withContext(Dispatchers.Default) { parseRunLog(text) }

                LogKind.CRASH -> crashSections =
                    withContext(Dispatchers.Default) { parseCrashLog(text) }
            }
        }
    }

    PullToRefreshBox(
        isRefreshing = isPullRefreshing,
        onRefresh = onRefreshRequested,
        modifier = Modifier.fillMaxSize(),
        state = pullToRefreshState,
        indicator = {
            PullToRefreshDefaults.LoadingIndicator(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = innerPadding.calculateTopPadding()),
                state = pullToRefreshState,
                isRefreshing = isPullRefreshing,
                color = MaterialTheme.colorScheme.primary,
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
            )
        },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .xfPageBackground()
                .padding(horizontal = 12.dp),
            contentPadding = innerPadding,
        ) {
            item(key = "picker") {
                FileSelector(
                    kind = kind,
                    files = files,
                    selectedIndex = selectedIndex.coerceIn(0, (files.size - 1).coerceAtLeast(0)),
                    onSelected = {
                        selectedIndex = it
                        fileReadGeneration++
                    },
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            if (files.isEmpty()) {
                // Only announce "no logs" once listing has finished, so it doesn't flash under the spinner.
                if (listed) {
                    item(key = "empty-files") {
                        LogsEmpty(
                            stringResource(
                                when (kind) {
                                    LogKind.RUN, LogKind.FEATURE -> R.string.logs_no_runtime
                                    LogKind.CRASH -> R.string.logs_no_crash
                                },
                            ),
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            } else when (kind) {
                LogKind.RUN -> {
                    if (runEntries.isEmpty() && !loading) {
                        item(key = "empty-run") {
                            LogsEmpty(stringResource(R.string.logs_file_empty), Modifier.padding(top = 8.dp))
                        }
                    }
                    items(runEntries.size, key = { "run-$it" }) { i ->
                        RunLogCard(
                            runEntries[i],
                            Modifier.padding(top = if (i == 0) 8.dp else 6.dp),
                        )
                    }
                }

                LogKind.FEATURE -> {
                    if (featureTags.isNotEmpty()) {
                        item(key = "feature-filter") {
                            val options = remember(featureTags) {
                                listOf(DropdownOption<String?>(null, "全部")) +
                                    featureTags.map { DropdownOption<String?>(it, it) }
                            }
                            Box(Modifier.padding(top = 8.dp)) {
                                DropDownMenuWidget(
                                    title = stringResource(R.string.logs_feature_filter_title),
                                    description = null,
                                    value = featureTag,
                                    options = options,
                                    onValueChange = { featureTag = it },
                                )
                            }
                        }
                    }
                    if (visibleRunEntries.isEmpty() && !loading) {
                        item(key = "empty-feature") {
                            LogsEmpty(stringResource(R.string.logs_file_empty), Modifier.padding(top = 8.dp))
                        }
                    }
                    items(visibleRunEntries.size, key = { "feature-$it" }) { i ->
                        RunLogCard(
                            visibleRunEntries[i],
                            Modifier.padding(top = if (i == 0) 8.dp else 6.dp),
                        )
                    }
                }

                LogKind.CRASH -> {
                    if (crashSections.isEmpty() && !loading) {
                        item(key = "empty-crash") {
                            LogsEmpty(stringResource(R.string.logs_file_empty), Modifier.padding(top = 8.dp))
                        }
                    }
                    items(crashSections.size, key = { "crash-$it" }) { i ->
                        CrashSectionCard(
                            crashSections[i],
                            Modifier.padding(top = if (i == 0) 8.dp else 6.dp),
                        )
                    }
                }
            }

            item(key = "bottom-inset") { Spacer(Modifier.height(LOGS_CONTENT_BOTTOM_INSET)) }
        }

        LogScrollButtons(
            listState = listState,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = LOGS_BOTTOM_BAR_INSET),
        )
    }
}

@Composable
private fun LogScrollButtons(
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val showScrollToTop by remember {
        derivedStateOf { listState.canScrollBackward }
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.End,
    ) {
        AnimatedVisibility(
            visible = showScrollToTop,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            SmallFloatingActionButton(
                onClick = {
                    scope.launch {
                        if (listState.firstVisibleItemIndex > LOG_SCROLL_ANIMATION_THRESHOLD) {
                            listState.scrollToItem(0)
                        } else {
                            listState.animateScrollToItem(0)
                        }
                    }
                },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = MaterialSymbols.Outlined.Keyboard_double_arrow_up,
                    contentDescription = stringResource(R.string.logs_go_top),
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        SmallFloatingActionButton(
            onClick = {
                scope.launch {
                    val end = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                    if (end - listState.firstVisibleItemIndex > LOG_SCROLL_ANIMATION_THRESHOLD) {
                        listState.scrollToItem(end)
                    } else {
                        listState.animateScrollToItem(end)
                    }
                }
            },
            modifier = Modifier.size(40.dp),
        ) {
            Icon(
                imageVector = MaterialSymbols.Outlined.Keyboard_double_arrow_down,
                contentDescription = stringResource(R.string.logs_go_bottom),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** Reads the full log file (modern devices handle multi-MB logs fine). */
private fun readLog(context: Context, file: Path): String =
    runCatching { file.readText() }
        .getOrElse { context.getString(R.string.logs_read_failed, it.message.orEmpty()) }
// ---------------------------------------------------------------------------
//  File selector + cards + empty state
// ---------------------------------------------------------------------------

@Composable
private fun FileSelector(
    kind: LogKind,
    files: List<Path>,
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (files.isEmpty()) return
    fun displayDate(file: Path): String = when (kind) {
        LogKind.RUN, LogKind.FEATURE -> formatEpoch(file.getLastModifiedTime().toMillis(), "yyyy/MM/dd")
        LogKind.CRASH -> formatEpoch(file.getLastModifiedTime().toMillis(), true)
    }
    val labels = remember(kind, files) {
        files.map {
            "${displayDate(it)}  ·  " +
                formatBytesSize(runCatching { it.fileSize() }.getOrDefault(0))
        }
    }
    Box(modifier.fillMaxWidth()) {
        DropDownMenuWidget(
            iconPlaceholder = false,
            title = stringResource(R.string.logs_select_file),
            description = files.getOrNull(selectedIndex)?.let {
                displayDate(it)
            },
            value = selectedIndex,
            options = labels.mapIndexed { index, label -> DropdownOption(index, label) },
            onValueChange = onSelected,
        )
    }
}

/** Long messages (over this many lines) collapse to a preview with an expand toggle. */
private const val RUN_LOG_COLLAPSE_LINES = 5

/** Crash sections over this many lines collapse to a preview. */
private const val CRASH_SECTION_COLLAPSE_LINES = 12

@Composable
private fun RunLogCard(entry: RunLogEntry, modifier: Modifier = Modifier) {
    // Split once; if the message runs past the threshold, show a 5-line preview + expand toggle.
    val lines = remember(entry.message) { entry.message.split("\n") }
    val isLong = lines.size > RUN_LOG_COLLAPSE_LINES
    val head = remember(lines) { lines.take(RUN_LOG_COLLAPSE_LINES).joinToString("\n") }
    val rest = remember(lines) { lines.drop(RUN_LOG_COLLAPSE_LINES).joinToString("\n") }
    var expanded by remember(entry) { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = animTween(250),
        label = "chevron",
    )

    BaseItemContainer(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                entry.level?.let { level ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(levelColor(level))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(level.toString(), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                    Spacer(Modifier.width(8.dp))
                }
                Column(Modifier.weight(1f)) {
                    entry.tag?.let {
                        Text(
                            text = it,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    entry.time?.let {
                        Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (isLong) {
                    IconButton(
                        onClick = { expanded = !expanded },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Outlined.Expand_more,
                            contentDescription = stringResource(
                                if (expanded) R.string.logs_collapse else R.string.logs_expand
                            ),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(20.dp)
                                .rotate(chevronRotation),
                        )
                    }
                }
            }
            if (entry.message.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                SelectionContainer {
                    Column {
                        Text(
                            text = if (isLong) head else entry.message,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (isLong) {
                            AnimatedVisibility(
                                visible = expanded,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut(),
                            ) {
                                Text(
                                    text = rest,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CrashSectionCard(section: CrashSection, modifier: Modifier = Modifier) {
    val lines = remember(section.body) { section.body.split("\n") }
    val isLong = lines.size > CRASH_SECTION_COLLAPSE_LINES
    val head = remember(lines) { lines.take(CRASH_SECTION_COLLAPSE_LINES).joinToString("\n") }
    val rest = remember(lines) { lines.drop(CRASH_SECTION_COLLAPSE_LINES).joinToString("\n") }
    var expanded by rememberSaveable(section.title, section.body) { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = animTween(250),
        label = "crashChevron",
    )

    BaseItemContainer(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            if (section.title.isNotEmpty() || isLong) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (section.title.isNotEmpty()) {
                        Text(
                            text = section.title,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (isLong) {
                        IconButton(
                            onClick = { expanded = !expanded },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = MaterialSymbols.Outlined.Expand_more,
                                contentDescription = stringResource(
                                    if (expanded) R.string.logs_collapse else R.string.logs_expand
                                ),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .size(20.dp)
                                    .rotate(chevronRotation),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            SelectionContainer {
                Column {
                    Text(
                        text = if (isLong) head else section.body,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (isLong) {
                        AnimatedVisibility(
                            visible = expanded,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut(),
                        ) {
                            Text(
                                text = rest,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogsEmpty(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 64.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Log-level chip background color, matching the run-log level chars WeLogger emits. */
private fun levelColor(level: Char): Color = when (level) {
    'E', 'F', 'A' -> Color(0xFFD32F2F)
    'W' -> Color(0xFFF57C00)
    'I' -> Color(0xFF388E3C)
    'D' -> Color(0xFF1976D2)
    'V' -> Color(0xFF757575)
    else -> Color(0xFF9E9E9E)
}
