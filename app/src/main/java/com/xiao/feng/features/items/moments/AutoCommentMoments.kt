package com.xiao.feng.features.items.moments

import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.xiao.feng.R
import com.xiao.feng.data.KvStore.prefOption
import com.xiao.feng.features.api.core.WeApi
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.models.IWeContact
import com.xiao.feng.features.api.net.models.protobuf.SnsCommentActionProto
import com.xiao.feng.features.api.ui.WeMomentsApi
import com.xiao.feng.features.core.FeatureCategoryIds
import com.xiao.feng.ui.content.AlertDialogContent
import com.xiao.feng.ui.content.ContactsSelector
import com.xiao.feng.ui.content.TextButton
import com.xiao.feng.ui.content.m3.BaseItemContainer
import com.xiao.feng.ui.content.m3.BaseWidget
import com.xiao.feng.ui.content.m3.IntNumberPickerWidget
import com.xiao.feng.ui.content.m3.SegmentedColumn
import com.xiao.feng.ui.content.m3.SwitchWidget
import com.xiao.feng.ui.content.m3.TextFieldDialogWidget
import com.xiao.feng.ui.utils.showComposeDialog
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.serialization.DefaultJson
import dev.ujhhgtg.reflekt.reflekt
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * Posts a configured comment on newly published Moments.
 *
 * The trigger is the host writing a post into `SnsInfo` storage, so the feature also works while
 * the timeline UI is closed. Posts older than the moment the feature was enabled are never
 * touched, and every commented post is remembered so a restart does not comment twice.
 */
object AutoCommentMoments : AutoMomentsBase() {

    override val technicalId = "朋友圈自动评论"
    override val nameRes = R.string.feature_auto_comment_moments_name
    override val categoryIds = listOf(FeatureCategoryIds.MOMENTS)
    override val descriptionRes = R.string.feature_auto_comment_moments_description

    override val TAG = "AutoCommentMoments"

    private const val RETRY_INTERVAL_MS = 30_000L
    private const val MAX_RETRY_AGE_MS = 30L * 60_000L
    // 去重池要能装下保留期内所有处理过的帖子: 超出上限时优先淘汰最旧的记录，并保留评论表
    // hasOwnComment 兜底，避免“同一帖被评论十几遍”。
    private const val MAX_HANDLED_IDS = 5_000
    private const val MAX_AI_COMMENT_META = 200
    private const val MAX_AI_TEXTS_PER_POST = 20
    private const val CACHE_CLEANUP_INTERVAL_MS = 60L * 60_000L
    private const val PERSIST_DEBOUNCE_MS = 2_000L
    private const val PERSIST_FLUSH_TIMEOUT_MS = 5_000L

    private var commentText by prefOption("moments_auto_comment_text", "")
    private var intervalSeconds by prefOption("moments_auto_comment_interval_seconds", 3)
    private var commentWhenBrowsing by prefOption("moments_auto_comment_when_browsing", false)
    private var whitelistRaw by prefOption("moments_auto_comment_whitelist", "")
    private var blacklistRaw by prefOption("moments_auto_comment_blacklist", "")

    // 以下 6 个旧 key 只在首次升级迁移时读取（clearAiCaches 时清空），日常运行只写 savedCommentState。
    private var savedHandledIds by prefOption("moments_auto_comment_handled", emptySet<String>())
    private var savedHandledAt by prefOption("moments_auto_comment_handled_at", "")
    private var savedAiCommentTexts by prefOption("moments_auto_comment_ai_texts", "")
    private var savedAiCommentHistory by prefOption("moments_auto_comment_ai_history", "")
    private var savedAiCommentIds by prefOption("moments_auto_comment_ai_comment_ids", "")
    private var savedAiHistoryAt by prefOption("moments_auto_comment_ai_history_at", "")

    /** 去重与 AI 评论记录合并后的单行快照 key。 */
    private var savedCommentState by prefOption("moments_auto_comment_records_v1", "")

    /** 去重缓存被清理到的时间点 (秒)；更早的帖子永不自动评论，避免调大保留天数后重复评论。 */
    private var prunedBeforeSeconds by prefOption("moments_auto_comment_pruned_before", 0L)

    private var aiEnabled by prefOption("moments_auto_comment_ai_enabled", false)
    private var aiApiKey by prefOption("moments_auto_comment_ai_api_key", "")
    private var aiBaseUrl by prefOption("moments_auto_comment_ai_base_url", "https://api.deepseek.com")
    private var aiModel by prefOption("moments_auto_comment_ai_model", "deepseek-flash")
    private var aiPersona by prefOption("moments_auto_comment_ai_persona", AutoCommentAi.DEFAULT_PERSONA)
    private var aiMaxImages by prefOption("moments_auto_comment_ai_max_images", 3)

    @Serializable
    data class AiCommentRecord(
        val texts: List<String> = emptyList(),
        val commentIds: List<Long> = emptyList(),
        val updatedAtMs: Long = 0L,
    )

    @Serializable
    private data class PersistedCommentState(
        val records: Map<String, AiCommentRecord> = emptyMap(),
        val handledAt: Map<String, Long> = emptyMap(),
    )

    /** 保护 [aiRecords]、[handledAt] 与 [stateDirty]；持锁期间只做纯内存读写，绝不访问数据库。 */
    private val aiStateLock = Any()

    /**
     * canonical post key -> 这条朋友圈上我们发过的评论文本/svrId 及最近更新时间。
     * 用整条 [AiCommentRecord] 替换旧值来做读改写，并由 [aiStateLock] 保护，裁剪时整条移除不留孤儿键。
     */
    private val aiRecords = LinkedHashMap<String, AiCommentRecord>()

    /** canonical post key -> 标记已处理的时间；key 在 map 中即代表已处理，[aiStateLock] 保护。 */
    private val handledAt = LinkedHashMap<String, Long>()

    private var stateDirty = false

    private val lastAttemptAt = ConcurrentHashMap<String, Long>()

    /** 正在生成/发送中的 canonical post key 集合，跨入口并发只放行一个执行者。 */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    private val rateLimiter = MomentActionRateLimiter()

    /** owner wxId -> 是否好友, 避免同一作者的多条朋友圈反复查库。 */
    private val friendCache = ConcurrentHashMap<String, Boolean>()

    /** 单线程执行器串行化所有快照写入，保证先旧后新落盘，不会被迟到的旧写覆盖。 */
    private val persistExecutor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "AutoCommentMomentsPersist").apply { isDaemon = true }
        }
    }

    private val persistLock = Any()
    private var pendingPersist: Future<*>? = null
    private var persistGeneration = 0L

    @Volatile
    private var lastCacheCleanupAt = 0L

    override fun onEnable() {
        startAutomation()
        val now = System.currentTimeMillis()
        loadPersistedState(now)
        lastAttemptAt.clear()
        lastCacheCleanupAt = now
        cleanupExpiredCaches(now)
        WeMomentsApi.methodReplaceUserBySnsId.hookAfter {
            if (result != true) return@hookAfter
            // 宿主在部分刷新路径上会传 null, 直接强转会 NPE 并让朋友圈页面闪退。
            val snsInfo = args[1] ?: return@hookAfter
            processSnsInfoAsync(snsInfo, "storage")
        }
        installTimelineHooks()
    }

    override fun onDisable() {
        flushPendingState()
        stopAutomation()
    }

    private fun maybeCleanupExpiredCaches() {
        val now = System.currentTimeMillis()
        if (now - lastCacheCleanupAt < CACHE_CLEANUP_INTERVAL_MS) return
        lastCacheCleanupAt = now
        cleanupExpiredCaches(now)
    }

    /**
     * 按「缓存保留天数」清理带时间戳的辅助缓存与去重记录。
     *
     * 自动评论只会处理保留期内的朋友圈 (见 [MomentsCacheRetention.isExpired])，因此删除更早的
     * 去重记录和 AI 回复状态后，这些帖子也不会被再次评论；保留期内的记录一概不动。
     */
    private fun cleanupExpiredCaches(now: Long = System.currentTimeMillis()) {
        val cutoff = MomentsCacheRetention.cutoffMillis(now)
        var changed = false
        synchronized(aiStateLock) {
            val handledIterator = handledAt.entries.iterator()
            while (handledIterator.hasNext()) {
                if (handledIterator.next().value < cutoff) {
                    handledIterator.remove()
                    changed = true
                }
            }
            val aiIterator = aiRecords.entries.iterator()
            while (aiIterator.hasNext()) {
                if (aiIterator.next().value.updatedAtMs < cutoff) {
                    aiIterator.remove()
                    changed = true
                }
            }
            if (changed) stateDirty = true
        }
        MomentsCacheRetention.prune(lastAttemptAt, { it }, now)
        if (changed) schedulePersist()

        // 只前进不后退: 即使之后把保留天数调大，已经清理过缓存的旧帖子也不会被重新处理。
        val cutoffSeconds = now / 1000L - MomentsCacheRetention.retentionSeconds()
        if (cutoffSeconds > prunedBeforeSeconds) prunedBeforeSeconds = cutoffSeconds
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var textInput by remember { mutableStateOf(commentText) }
            var intervalInput by remember { mutableIntStateOf(intervalSeconds) }
            var browsingInput by remember { mutableStateOf(commentWhenBrowsing) }
            var whitelistInput by remember { mutableStateOf(whitelistRaw) }
            var blacklistInput by remember { mutableStateOf(blacklistRaw) }
            var aiEnabledInput by remember { mutableStateOf(aiEnabled) }
            var apiKeyInput by remember { mutableStateOf(aiApiKey) }
            var baseUrlInput by remember { mutableStateOf(aiBaseUrl) }
            var modelInput by remember { mutableStateOf(aiModel) }
            var personaInput by remember { mutableStateOf(aiPersona) }
            var maxImagesInput by remember { mutableIntStateOf(aiMaxImages) }
            var retentionInput by remember { mutableIntStateOf(MomentsCacheRetention.normalizedDays()) }
            var friends by remember { mutableStateOf<List<IWeContact>?>(null) }

            LaunchedEffect(Unit) {
                friends = withContext(Dispatchers.IO) {
                    runCatching { WeDatabaseApi.getFriends().distinctBy(IWeContact::wxId) }
                        .onFailure { WeLogger.w(TAG, "failed to load friends for Moments lists", it) }
                        .getOrDefault(emptyList())
                }
            }

            AlertDialogContent(
                title = { Text(stringResource(R.string.feature_auto_comment_moments_name)) },
                text = {
                    SegmentedColumn(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        item {
                            SwitchWidget(
                                title = stringResource(R.string.moments_auto_comment_ai_title),
                                description = stringResource(R.string.moments_auto_comment_ai_description),
                                checked = aiEnabledInput,
                                onCheckedChange = {
                                    aiEnabledInput = it
                                    aiEnabled = it
                                },
                            )
                        }
                        if (aiEnabledInput) {
                            item {
                                TextFieldDialogWidget(
                                    title = stringResource(R.string.moments_auto_comment_ai_api_key_title),
                                    value = apiKeyInput,
                                    onValueChange = {
                                        apiKeyInput = it
                                        aiApiKey = it
                                    },
                                    dialogTitle = stringResource(R.string.moments_auto_comment_ai_api_key_title),
                                    confirmLabel = stringResource(R.string.dialog_confirm),
                                    dismissLabel = stringResource(R.string.dialog_cancel),
                                    valueHint = stringResource(R.string.moments_auto_comment_ai_api_key_hint),
                                    password = true,
                                )
                            }
                            item {
                                TextFieldDialogWidget(
                                    title = stringResource(R.string.moments_auto_comment_ai_base_url_title),
                                    value = baseUrlInput,
                                    onValueChange = {
                                        baseUrlInput = it
                                        aiBaseUrl = it
                                    },
                                    dialogTitle = stringResource(R.string.moments_auto_comment_ai_base_url_title),
                                    confirmLabel = stringResource(R.string.dialog_confirm),
                                    dismissLabel = stringResource(R.string.dialog_cancel),
                                    valueHint = stringResource(R.string.moments_auto_comment_ai_base_url_hint),
                                )
                            }
                            item {
                                TextFieldDialogWidget(
                                    title = stringResource(R.string.moments_auto_comment_ai_model_title),
                                    value = modelInput,
                                    onValueChange = {
                                        modelInput = it
                                        aiModel = it
                                    },
                                    dialogTitle = stringResource(R.string.moments_auto_comment_ai_model_title),
                                    confirmLabel = stringResource(R.string.dialog_confirm),
                                    dismissLabel = stringResource(R.string.dialog_cancel),
                                    valueHint = stringResource(R.string.moments_auto_comment_ai_model_hint),
                                )
                            }
                            item {
                                TextFieldDialogWidget(
                                    title = stringResource(R.string.moments_auto_comment_ai_persona_title),
                                    value = personaInput,
                                    onValueChange = {
                                        personaInput = it
                                        aiPersona = it
                                    },
                                    dialogTitle = stringResource(R.string.moments_auto_comment_ai_persona_title),
                                    confirmLabel = stringResource(R.string.dialog_confirm),
                                    dismissLabel = stringResource(R.string.dialog_cancel),
                                    valueHint = stringResource(R.string.moments_auto_comment_ai_persona_hint),
                                    singleLine = false,
                                )
                            }
                            item {
                                BaseItemContainer {
                                    IntNumberPickerWidget(
                                        title = stringResource(R.string.moments_auto_comment_ai_max_images_title),
                                        value = maxImagesInput,
                                        startInt = 0,
                                        endInt = 9,
                                        stepSize = 1,
                                        valueSuffix = "",
                                        onValueChange = {
                                            maxImagesInput = it
                                            aiMaxImages = it
                                        },
                                    )
                                }
                            }
                            val report = AutoCommentAi.lastReport
                            if (report != null) {
                                item {
                                    BaseItemContainer {
                                        Text(
                                            text = stringResource(
                                                R.string.moments_auto_comment_ai_report_title,
                                            ) + "\n" + report,
                                        )
                                    }
                                }
                            }
                        }
                        item {
                            TextFieldDialogWidget(
                                title = stringResource(R.string.moments_auto_comment_text_title),
                                value = textInput,
                                onValueChange = {
                                    textInput = it
                                    commentText = it
                                },
                                dialogTitle = stringResource(R.string.moments_auto_comment_text_title),
                                confirmLabel = stringResource(R.string.dialog_confirm),
                                dismissLabel = stringResource(R.string.dialog_cancel),
                                valueHint = stringResource(R.string.moments_auto_comment_text_hint),
                            )
                        }
                        item {
                            BaseItemContainer {
                                IntNumberPickerWidget(
                                    title = stringResource(R.string.moments_auto_comment_interval_title),
                                    value = intervalInput,
                                    startInt = 0,
                                    endInt = 60,
                                    stepSize = 1,
                                    valueSuffix = "s",
                                    onValueChange = {
                                        intervalInput = it
                                        intervalSeconds = it
                                    },
                                )
                            }
                        }
                        item {
                            BaseItemContainer {
                                IntNumberPickerWidget(
                                    title = stringResource(R.string.moments_cache_retention_title),
                                    description = stringResource(R.string.moments_cache_retention_description),
                                    value = retentionInput,
                                    startInt = MomentsCacheRetention.MIN_DAYS,
                                    endInt = MomentsCacheRetention.MAX_DAYS,
                                    stepSize = 1,
                                    valueSuffix = stringResource(R.string.moments_cache_retention_unit),
                                    onValueChange = {
                                        retentionInput = it
                                        MomentsCacheRetention.days = it
                                    },
                                )
                            }
                        }
                        item {
                            SwitchWidget(
                                title = stringResource(R.string.moments_auto_comment_browsing_title),
                                description = stringResource(R.string.moments_auto_comment_browsing_description),
                                checked = browsingInput,
                                onCheckedChange = {
                                    browsingInput = it
                                    commentWhenBrowsing = it
                                },
                            )
                        }
                        item {
                            val selected = parseWxIds(whitelistInput).size
                            BaseWidget(
                                title = stringResource(R.string.moments_auto_comment_whitelist_title),
                                description = when {
                                    selected > 0 -> pluralStringResource(
                                        R.plurals.moments_auto_comment_list_selected,
                                        selected,
                                        selected,
                                    )
                                    else -> stringResource(R.string.moments_auto_comment_list_empty_whitelist)
                                },
                                enabled = friends != null,
                                onClick = {
                                    val contacts = friends ?: return@BaseWidget
                                    showComposeDialog(context) {
                                        ContactsSelector(
                                            title = stringResource(R.string.moments_auto_comment_whitelist_title),
                                            contacts = contacts,
                                            initialSelectedWxIds = parseWxIds(whitelistInput),
                                            onDismiss = onDismiss,
                                            onConfirm = { ids ->
                                                val joined = ids.joinToString(",")
                                                whitelistInput = joined
                                                whitelistRaw = joined
                                                onDismiss()
                                            },
                                        )
                                    }
                                },
                            )
                        }
                        item {
                            val selected = parseWxIds(blacklistInput).size
                            BaseWidget(
                                title = stringResource(R.string.moments_auto_comment_blacklist_title),
                                description = when {
                                    selected > 0 -> pluralStringResource(
                                        R.plurals.moments_auto_comment_list_selected,
                                        selected,
                                        selected,
                                    )
                                    else -> stringResource(R.string.moments_auto_comment_list_empty_blacklist)
                                },
                                enabled = friends != null,
                                onClick = {
                                    val contacts = friends ?: return@BaseWidget
                                    showComposeDialog(context) {
                                        ContactsSelector(
                                            title = stringResource(R.string.moments_auto_comment_blacklist_title),
                                            contacts = contacts,
                                            initialSelectedWxIds = parseWxIds(blacklistInput),
                                            onDismiss = onDismiss,
                                            onConfirm = { ids ->
                                                val joined = ids.joinToString(",")
                                                blacklistInput = joined
                                                blacklistRaw = joined
                                                onDismiss()
                                            },
                                        )
                                    }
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

    override fun processVisibleItems(list: ViewGroup) {
        if (!commentWhenBrowsing) return
        for (index in 0 until list.childCount) {
            runCatching {
                locateSnsInfo(list.getChildAt(index))?.let { processSnsInfoAsync(it, "visible") }
            }.onFailure {
                WeLogger.w(TAG, "failed to process visible Moments item", it)
            }
        }
    }

    private fun processSnsInfoAsync(snsInfo: Any, source: String) {
        val scope = captureAutomationScope() ?: return
        submitItemWork {
            runCatching { processSnsInfo(snsInfo, source, scope) }
                .onFailure { WeLogger.w(TAG, "auto-comment processing failed", it) }
        }
    }

    private fun processSnsInfo(snsInfo: Any, source: String, scope: AutomationScope) {
        if (!isAutomationCurrent(scope)) return
        maybeCleanupExpiredCaches()

        val owner = WeMomentsApi.getOwnerWxId(snsInfo)?.trim().orEmpty()
        if (owner.isBlank() || owner == WeApi.selfWxId) return
        if (!aiEnabled && commentText.isBlank()) return
        // 只评论好友的朋友圈: 非好友(陌生人、公众号、已删除好友)直接跳过。
        if (!isOwnerFriend(owner)) return
        if (isOwnerFiltered(owner)) return
        val createTimeSeconds = WeMomentsApi.getCreateTimeSeconds(snsInfo)
        if (createTimeSeconds <= scope.publishedAfterSeconds) return
        // 超出缓存保留期的旧帖子不再自动评论，清理去重记录后也不会被重新评论。
        if (MomentsCacheRetention.isExpired(createTimeSeconds)) return
        if (createTimeSeconds < prunedBeforeSeconds) return
        if (WeMomentsApi.isDeleted(snsInfo) || WeMomentsApi.isAd(snsInfo)) return
        if (isIntercepted(snsInfo)) return

        val snsTableId = WeMomentsApi.getSnsTableId(snsInfo) ?: return
        val snsId = WeMomentsApi.getSnsIdLong(snsInfo)
        // 数字 snsId 在同一条朋友圈的各入口下稳定一致；拿不到数字 id 时才退回 table id。
        val postKey = canonicalKey(snsId, snsTableId)
        if (!inFlight.add(postKey)) return
        try {
            if (isHandled(postKey)) return
            if (!canAttempt(postKey)) return
            // 本地评论表是最权威的去重依据: 即使内存标记丢失(重启、清缓存、超过上限被淘汰),
            // 只要这条朋友圈下已经有自己发出的评论, 就绝不能再评论一次。
            if (snsId != null && hasOwnComment(snsId)) {
                rememberHandled(postKey)
                return
            }

            val template = commentText.trim()
            // AI 生成要拉取 CDN 图片并等待远端模型流式响应（可能数十秒），必须在限速锁之外完成，
            // 否则一个慢请求会卡住所有其它朋友圈评论的节奏与发送。
            val generated = if (aiEnabled) {
                runCatching { AutoCommentAi.generate(snsInfo = snsInfo, config = aiConfig()) }
                    .onFailure { WeLogger.w(TAG, "AI comment generation failed for $postKey", it) }
                    .getOrNull()
            } else {
                null
            }
            // Generation waits on the CDN and the model, so the feature may have been switched off.
            if (!isAutomationCurrent(scope)) return
            // AI 生成失败(例如视频无法识别)时退回固定文案, 保证这类朋友圈也能被评论。
            val text = generated?.takeIf { it.isNotBlank() } ?: template
            if (text.isBlank()) {
                // AI 暂时没生成内容且没配置固定文案: 不记永久已处理，仅刷新冷却时间以便稍后重试。
                handleFailedAttempt(postKey, createTimeSeconds, "no comment text available")
                return
            }

            var didCallComment = false
            val result = rateLimiter.run(intervalSeconds * 1000L) {
                if (!isAutomationCurrent(scope)) {
                    return@run WeMomentsApi.ActionResult(
                        success = true, sent = false, message = "automation stopped",
                    )
                }
                if (isHandled(postKey)) {
                    return@run WeMomentsApi.ActionResult(
                        success = true, sent = false, message = "already handled",
                    )
                }
                // 排队等延迟的这段时间里可能已经发过一条 (多入口并发), 发送前再核对一次评论表。
                if (snsId != null && hasOwnComment(snsId)) {
                    rememberHandled(postKey)
                    return@run WeMomentsApi.ActionResult(
                        success = true, sent = false, message = "already commented",
                    )
                }
                if (WeMomentsApi.isDeleted(snsInfo)) {
                    return@run WeMomentsApi.ActionResult(
                        success = true, sent = false, message = "deleted/recalled",
                    )
                }
                // 先记账再发送: 宿主即使在发送后抛出异常(评论其实已经发出), 也不会在下一轮扫描
                // 再发一条同样的评论。明确未进入宿主发送的失败会回滚这笔账并按冷却重试。
                rememberHandled(postKey)
                rememberAiComment(postKey, text)
                didCallComment = true
                WeMomentsApi.comment(snsInfo, text)
            }
            // 失败回滚与评论表核对放在限速锁外做 (inFlight 仍由本线程持有, 同帖无并发)。
            if (!result.sent && didCallComment) {
                handleUnsentComment(postKey, snsId, createTimeSeconds, text, result)
            }

            if (result.success) {
                WeLogger.i(TAG, "auto-comment $source sent=${result.sent}, owner=$owner, sns=$snsTableId")
            } else {
                val message = "auto-comment $source failed, owner=$owner, sns=$snsTableId, message=${result.message}"
                result.error?.let { WeLogger.w(TAG, message, it) } ?: WeLogger.w(TAG, message)
            }
        } finally {
            inFlight.remove(postKey)
        }
    }

    private fun isOwnerFiltered(owner: String): Boolean {
        if (owner in parseWxIds(blacklistRaw)) return true
        val whitelist = parseWxIds(whitelistRaw)
        return whitelist.isNotEmpty() && owner !in whitelist
    }

    private fun isOwnerFriend(owner: String): Boolean {
        if (owner.isBlank()) return false
        friendCache[owner]?.let { return it }
        val isFriend = runCatching { WeDatabaseApi.getFriend(owner) != null }
            .onFailure { WeLogger.w(TAG, "friend check failed for $owner", it) }
            .getOrDefault(false)
        if (friendCache.size > 2000) friendCache.clear()
        friendCache[owner] = isFriend
        return isFriend
    }

    private fun parseWxIds(raw: String): Set<String> =
        raw.split(',', '，', ';', '；', '\n', '\r', ' ', '\t')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun canonicalKey(snsId: Long?, snsTableId: String): String =
        if (snsId != null) "id:$snsId" else "tbl:$snsTableId"

    /** 与 [WeMomentsApi.getSnsIdLong] 的 tableId 兜底解析保持一致，用于把外部传入的旧形态 id 归一到 canonical key。 */
    private fun parseNumericSnsId(raw: String): Long? =
        raw.trim().let { it.toLongOrNull() ?: it.substringAfterLast('_').toLongOrNull() }?.takeIf { it != 0L }

    private fun isHandled(postKey: String): Boolean = synchronized(aiStateLock) {
        handledAt.containsKey(postKey)
    }

    private fun rememberHandled(postKey: String) {
        if (postKey.isBlank()) return
        synchronized(aiStateLock) {
            handledAt[postKey] = System.currentTimeMillis()
            trimHandledLocked()
            stateDirty = true
        }
        schedulePersist()
    }

    private fun forgetHandled(postKey: String) {
        val removed = synchronized(aiStateLock) {
            if (handledAt.remove(postKey) != null) {
                stateDirty = true
                true
            } else {
                false
            }
        }
        if (removed) schedulePersist()
    }

    /** Caller must hold [aiStateLock]. */
    private fun trimHandledLocked() {
        val overflow = handledAt.size - MAX_HANDLED_IDS
        if (overflow <= 0) return
        handledAt.entries
            .sortedBy { it.value }
            .take(overflow)
            .map { it.key }
            .forEach { handledAt.remove(it) }
    }

    /**
     * 本地评论表里是否已有自己发出的评论, 用于跨重启/跨入口的最终去重。
     *
     * 先走权威列 (isSend / talker)。但在 8.0.78 上, 通过 sendComment 发出的评论
     * isSend 可能为 0、talker 也未必能命中自己, 仅靠列判断会在每次浏览 / 重启后
     * 把同一条朋友圈再评论一遍。因此再用本模块实际发出并持久化记住的评论内容做
     * 兜底比对: 解码 SnsComment.curActionBuf, 只要该动态下有一条内容是我们记过的
     * 评论, 就视为已经评论过, 绝不再发。
     */
    private fun hasOwnComment(snsId: Long): Boolean {
        val postKey = canonicalKey(snsId, "")
        val snsKey = snsId.toString()
        if (WeMomentsApi.rawQuerySnsInfo(
                "SELECT 1 FROM SnsComment WHERE snsID = ? AND (isSend = 1 OR talker = ?) LIMIT 1",
                arrayOf(snsKey, WeApi.selfWxId),
            ).use { it.moveToFirst() }
        ) return true
        if (!hasAiCommentHistory(postKey)) return false
        return WeMomentsApi.rawQuerySnsInfo(
            "SELECT curActionBuf FROM SnsComment WHERE snsID = ?",
            arrayOf(snsKey),
        ).use { cursor ->
            val bufIndex = cursor.getColumnIndex("curActionBuf")
            if (bufIndex < 0) return@use false
            while (cursor.moveToNext()) {
                val buf = cursor.getBlob(bufIndex) ?: continue
                val content = runCatching { SnsCommentActionProto.decode(buf).content.orEmpty() }
                    .getOrDefault("")
                if (content.isNotEmpty() && isOurAiText(postKey, content)) return@use true
            }
            false
        }
    }

    fun aiConfig() = AutoCommentAi.Config(
        apiKey = aiApiKey,
        baseUrl = aiBaseUrl,
        model = aiModel,
        persona = aiPersona,
        maxImages = aiMaxImages,
    )

    /** 固定评论内容, 供「一键评论」在关闭 AI 时使用。 */
    fun fixedCommentText(): String = commentText

    /** 记录别处(一键评论)发出的评论, 让 AI 回复仍能认出并继续回复。 */
    fun rememberPostedComment(snsKey: String, text: String) =
        rememberAiComment(canonicalKey(parseNumericSnsId(snsKey), snsKey), text)

    /** 记录已处理的朋友圈, 避免自动评论对同一条再发一次。 */
    fun markCommentHandled(snsTableId: String) =
        rememberHandled(canonicalKey(parseNumericSnsId(snsTableId), snsTableId))

    /**
     * 清空 AI 评论的持久化缓存及内存镜像。
     *
     * 这些标记保存在 KvStore(即微信内部存储)中, 清理后模块会忘记评论过哪些朋友圈,
     * 相当于重新开始。
     */
    fun clearAiCaches() {
        synchronized(aiStateLock) {
            aiRecords.clear()
            handledAt.clear()
            stateDirty = false
        }
        lastAttemptAt.clear()

        // 先清掉旧格式残留，再在串行执行器里写空快照，确保任何在途的旧写入都先于空快照完成。
        savedHandledIds = emptySet()
        savedHandledAt = ""
        savedAiCommentTexts = ""
        savedAiCommentHistory = ""
        savedAiCommentIds = ""
        savedAiHistoryAt = ""
        runCatching {
            val future = synchronized(persistLock) {
                pendingPersist?.cancel(false)
                pendingPersist = null
                ++persistGeneration
                persistExecutor.submit(Runnable {
                    runCatching {
                        savedCommentState = DefaultJson.encodeToString(PersistedCommentState())
                    }.onFailure { WeLogger.w(TAG, "failed to persist cleared comment caches", it) }
                })
            }
            future.get(PERSIST_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.onFailure { WeLogger.w(TAG, "failed to flush cleared comment caches", it) }
        WeLogger.i(TAG, "cleared AI comment caches")
    }

    /** Remembers the comment we posted so its own DB row can be recognised later. */
    private fun rememberAiComment(postKey: String, text: String) {
        val normalized = text.trim()
        if (normalized.isEmpty() || postKey.isBlank()) return
        synchronized(aiStateLock) {
            val existing = aiRecords[postKey]
            val texts = LinkedHashSet(existing?.texts.orEmpty())
            texts.add(normalized)
            // 移除再插入使 LinkedHashMap 保持最近更新顺序；文本列表只保留最近 MAX_AI_TEXTS_PER_POST 条。
            aiRecords.remove(postKey)
            aiRecords[postKey] = AiCommentRecord(
                texts = texts.toList().takeLast(MAX_AI_TEXTS_PER_POST),
                commentIds = existing?.commentIds.orEmpty(),
                updatedAtMs = System.currentTimeMillis(),
            )
            trimAiRecordsLocked()
            stateDirty = true
        }
        schedulePersist()
    }

    private fun forgetAiComment(postKey: String, text: String) {
        val normalized = text.trim()
        val changed = synchronized(aiStateLock) {
            val existing = aiRecords[postKey] ?: return@synchronized false
            val remaining = existing.texts.filterNot { it.trim() == normalized }
            if (remaining.size == existing.texts.size) return@synchronized false
            if (remaining.isEmpty() && existing.commentIds.isEmpty()) {
                aiRecords.remove(postKey)
            } else {
                aiRecords[postKey] = existing.copy(
                    texts = remaining,
                    updatedAtMs = System.currentTimeMillis(),
                )
            }
            stateDirty = true
            true
        }
        if (changed) schedulePersist()
    }

    private fun isOurAiText(postKey: String, text: String): Boolean {
        val normalized = text.trim()
        if (normalized.isEmpty()) return false
        return synchronized(aiStateLock) {
            aiRecords[postKey]?.texts?.any { it.trim() == normalized } == true
        }
    }

    private fun hasAiCommentHistory(postKey: String): Boolean = synchronized(aiStateLock) {
        aiRecords[postKey]?.let { it.texts.isNotEmpty() || it.commentIds.isNotEmpty() } == true
    }

    /** Caller must hold [aiStateLock]. */
    private fun trimAiRecordsLocked() {
        val overflow = aiRecords.size - MAX_AI_COMMENT_META
        if (overflow <= 0) return
        aiRecords.entries
            .sortedBy { it.value.updatedAtMs }
            .take(overflow)
            .map { it.key }
            .forEach { aiRecords.remove(it) }
    }

    private fun loadPersistedState(now: Long) {
        val saved = savedCommentState
        val restored = if (saved.isNotBlank()) {
            runCatching { DefaultJson.decodeFromString<PersistedCommentState>(saved) }
                .onFailure { WeLogger.w(TAG, "failed to decode saved comment state, falling back to legacy", it) }
                .getOrNull()
        } else {
            null
        }

        synchronized(aiStateLock) {
            aiRecords.clear()
            handledAt.clear()
            if (restored != null) {
                restored.handledAt.forEach { (key, at) ->
                    if (key.isNotBlank() && at > 0L) handledAt[key] = at
                }
                trimHandledLocked()
                restored.records.forEach { (key, record) ->
                    if (key.isNotBlank() && (record.texts.isNotEmpty() || record.commentIds.isNotEmpty())) {
                        aiRecords[key] = record.copy(texts = record.texts.takeLast(MAX_AI_TEXTS_PER_POST))
                    }
                }
                trimAiRecordsLocked()
                stateDirty = false
            } else {
                migrateLegacyStateLocked(now)
                stateDirty = true
            }
        }
        // 迁移完成后用防抖任务写入新 key；旧 key 先保留到磁盘快照落盘，避免 2s 窗口内崩溃丢失迁移结果。
        if (restored == null) schedulePersist()
    }

    /** Caller must hold [aiStateLock]. */
    private fun migrateLegacyStateLocked(now: Long) {
        val legacyHandledTimes = LinkedHashMap<String, Long>()
        savedHandledIds.forEach { raw ->
            if (raw.isNotBlank()) legacyHandledTimes[raw] = now
        }
        runCatching { DefaultJson.decodeFromString<Map<String, Long>>(savedHandledAt) }
            .getOrNull()
            ?.forEach { (raw, at) ->
                if (raw.isBlank() || at <= 0L) return@forEach
                val previous = legacyHandledTimes[raw]
                if (previous == null || at > previous) legacyHandledTimes[raw] = at
            }
        legacyHandledTimes.forEach { (raw, at) ->
            val key = canonicalKey(parseNumericSnsId(raw), raw)
            val previous = handledAt[key]
            if (previous == null || at > previous) handledAt[key] = at
        }
        trimHandledLocked()

        val legacyTexts = runCatching { DefaultJson.decodeFromString<Map<String, String>>(savedAiCommentTexts) }
            .getOrNull().orEmpty()
        val legacyHistory = runCatching {
            DefaultJson.decodeFromString<Map<String, List<String>>>(savedAiCommentHistory)
        }.getOrNull().orEmpty()
        val legacyIds = runCatching {
            DefaultJson.decodeFromString<Map<String, List<Long>>>(savedAiCommentIds)
        }.getOrNull()
            ?: runCatching { DefaultJson.decodeFromString<Map<String, Long>>(savedAiCommentIds) }
                .getOrNull()?.mapValues { (_, id) -> listOf(id) }
            ?: emptyMap()
        val legacyAt = runCatching { DefaultJson.decodeFromString<Map<String, Long>>(savedAiHistoryAt) }
            .getOrNull().orEmpty()

        val allAiKeys = legacyTexts.keys + legacyHistory.keys + legacyIds.keys
        val mergedRecords = LinkedHashMap<String, AiCommentRecord>()
        allAiKeys.forEach { raw ->
            if (raw.isBlank()) return@forEach
            val texts = LinkedHashSet<String>()
            legacyTexts[raw]?.trim()?.takeIf { it.isNotEmpty() }?.let(texts::add)
            legacyHistory[raw]?.forEach { item ->
                item.trim().takeIf { it.isNotEmpty() }?.let(texts::add)
            }
            val ids = legacyIds[raw].orEmpty()
            if (texts.isEmpty() && ids.isEmpty()) return@forEach
            // 旧版本没有记录时间戳: 首次升级时以当前时间起算, 不会立即清掉仍可能需要的去重记录。
            val at = legacyAt[raw] ?: now
            val key = canonicalKey(parseNumericSnsId(raw), raw)
            val previous = mergedRecords[key]
            val combinedTexts = LinkedHashSet(previous?.texts.orEmpty()).apply { addAll(texts) }
            mergedRecords[key] = AiCommentRecord(
                texts = combinedTexts.toList().takeLast(MAX_AI_TEXTS_PER_POST),
                commentIds = (previous?.commentIds.orEmpty() + ids).distinct(),
                updatedAtMs = maxOf(previous?.updatedAtMs ?: 0L, at),
            )
        }
        aiRecords.putAll(mergedRecords)
        trimAiRecordsLocked()
    }

    private fun schedulePersist() {
        synchronized(persistLock) {
            pendingPersist?.cancel(false)
            val generation = ++persistGeneration
            pendingPersist = persistExecutor.schedule(
                { writeStateSnapshot(generation) },
                PERSIST_DEBOUNCE_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    /** Runs exclusively on [persistExecutor], so SQLite snapshot writes are strictly serialized. */
    private fun writeStateSnapshot(expectedGeneration: Long) {
        synchronized(persistLock) {
            if (expectedGeneration != persistGeneration) return
            pendingPersist = null
        }
        val snapshot: PersistedCommentState
        synchronized(aiStateLock) {
            if (!stateDirty) return
            stateDirty = false
            snapshot = PersistedCommentState(
                records = aiRecords.toMap(),
                handledAt = LinkedHashMap(handledAt),
            )
        }
        // JSON 编码与 SQLite 写入都在锁外执行，不阻塞读取去重状态或发送前的检查。
        runCatching { savedCommentState = DefaultJson.encodeToString(snapshot) }
            .onFailure { error ->
                WeLogger.w(TAG, "failed to persist auto-comment state", error)
                synchronized(aiStateLock) { stateDirty = true }
            }
    }

    private fun flushPendingState() {
        runCatching {
            val future = synchronized(persistLock) {
                pendingPersist?.cancel(false)
                pendingPersist = null
                val generation = ++persistGeneration
                persistExecutor.submit(Runnable { writeStateSnapshot(generation) })
            }
            future.get(PERSIST_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.onFailure { WeLogger.w(TAG, "failed to flush auto-comment state on disable", it) }
    }

    private fun handleFailedAttempt(postKey: String, createTimeSeconds: Long, reason: String) {
        val now = System.currentTimeMillis()
        if (now - createTimeSeconds * 1000L > MAX_RETRY_AGE_MS) {
            rememberHandled(postKey)
            WeLogger.i(TAG, "auto-comment give up on post older than 30min ($reason), key=$postKey")
        } else {
            lastAttemptAt[postKey] = now
            WeLogger.i(TAG, "auto-comment attempt failed ($reason), retry after cooldown, key=$postKey")
        }
    }

    private fun handleUnsentComment(
        postKey: String,
        snsId: Long?,
        createTimeSeconds: Long,
        text: String,
        action: WeMomentsApi.ActionResult,
    ) {
        // error != null 表示异常发生在宿主 sendComment 调用中，属于“可能已发出”的模糊发送后状态：
        // 保留发送前记下的已处理标记与 AI 文本，绝不重发；若评论延迟落库，AI 文本也能帮 DB 核对认出它。
        if (action.error != null) return

        // error == null 且 !sent 只会来自 WeMomentsApi.comment 的前置校验拒绝（未调用宿主发送方法），
        // 属于明确未发出的失败。再核对一次评论表兜底；查询抛异常按已处理保守处理，避免重复发送。
        val confirmedSent = snsId != null &&
            runCatching { hasOwnComment(snsId) }.getOrDefault(true)
        if (confirmedSent) return

        forgetAiComment(postKey, text)
        val now = System.currentTimeMillis()
        if (now - createTimeSeconds * 1000L <= MAX_RETRY_AGE_MS) {
            forgetHandled(postKey)
            lastAttemptAt[postKey] = now
            WeLogger.i(TAG, "auto-comment clearly unsent, retry after cooldown, key=$postKey, message=${action.message}")
        } else {
            WeLogger.i(TAG, "auto-comment unsent post older than 30min, give up, key=$postKey")
        }
    }

    private fun canAttempt(postKey: String): Boolean = synchronized(lastAttemptAt) {
        val now = System.currentTimeMillis()
        val last = lastAttemptAt[postKey] ?: 0L
        if (now - last < RETRY_INTERVAL_MS) return@synchronized false
        lastAttemptAt[postKey] = now
        true
    }
}
