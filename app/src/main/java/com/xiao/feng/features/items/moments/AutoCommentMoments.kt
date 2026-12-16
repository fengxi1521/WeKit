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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    // 去重池要能装下保留期内所有处理过的帖子: 池子满了会随机淘汰旧记录, 被淘汰的帖子下一轮
    // 又会被当成新帖再评论一次 (就是"同一帖被评论十几遍"的来源)。
    private const val MAX_HANDLED_IDS = 5_000
    private const val MAX_AI_COMMENT_META = 200
    private const val MAX_AI_TEXTS_PER_POST = 20
    private const val CACHE_CLEANUP_INTERVAL_MS = 60L * 60_000L

    private var commentText by prefOption("moments_auto_comment_text", "")
    private var intervalSeconds by prefOption("moments_auto_comment_interval_seconds", 3)
    private var commentWhenBrowsing by prefOption("moments_auto_comment_when_browsing", false)
    private var whitelistRaw by prefOption("moments_auto_comment_whitelist", "")
    private var blacklistRaw by prefOption("moments_auto_comment_blacklist", "")
    private var savedHandledIds by prefOption("moments_auto_comment_handled", emptySet<String>())
    private var savedHandledAt by prefOption("moments_auto_comment_handled_at", "")

    /** 去重缓存被清理到的时间点 (秒)；更早的帖子永不自动评论，避免调大保留天数后重复评论。 */
    private var prunedBeforeSeconds by prefOption("moments_auto_comment_pruned_before", 0L)

    private var aiEnabled by prefOption("moments_auto_comment_ai_enabled", false)
    private var aiApiKey by prefOption("moments_auto_comment_ai_api_key", "")
    private var aiBaseUrl by prefOption("moments_auto_comment_ai_base_url", "https://api.deepseek.com")
    private var aiModel by prefOption("moments_auto_comment_ai_model", "deepseek-flash")
    private var aiPersona by prefOption("moments_auto_comment_ai_persona", AutoCommentAi.DEFAULT_PERSONA)
    private var aiMaxImages by prefOption("moments_auto_comment_ai_max_images", 3)

    private var savedAiCommentTexts by prefOption("moments_auto_comment_ai_texts", "")
    private var savedAiCommentHistory by prefOption("moments_auto_comment_ai_history", "")
    private var savedAiCommentIds by prefOption("moments_auto_comment_ai_comment_ids", "")
    private var savedAiHistoryAt by prefOption("moments_auto_comment_ai_history_at", "")

    private val handledSnsIds = ConcurrentHashMap.newKeySet<String>()
    private val handledAt = ConcurrentHashMap<String, Long>()
    private val lastAttemptAt = ConcurrentHashMap<String, Long>()
    private val actionLock = Any()

    /** owner wxId -> 是否好友, 避免同一作者的多条朋友圈反复查库。 */
    private val friendCache = ConcurrentHashMap<String, Boolean>()

    /** snsTableId -> 最近一次记录 AI 评论的时间, 用于按保留期清理 AI 回复状态。 */
    private val aiHistoryAt = ConcurrentHashMap<String, Long>()

    /** snsTableId -> the exact text of the latest comment we posted, used to recognise our rows. */
    private val aiCommentTexts = ConcurrentHashMap<String, String>()

    /**
     * snsTableId -> every text the AI has written on that post. Matching a stored comment row
     * against this set is how a parent comment is proven to be ours, so the check still works when
     * the server id was never observed while the host wrote the row.
     */
    private val aiCommentHistory = ConcurrentHashMap<String, MutableSet<String>>()

    /**
     * snsTableId -> svrIds of the comments the AI wrote on that post, so the post's own rows can be
     * recognised when the host wrote them without a usable talker/isSend combination.
     */
    private val aiCommentIds = ConcurrentHashMap<String, MutableSet<Long>>()

    private val aiReplyLock = Any()

    @Volatile
    private var lastActionSentAt = 0L

    @Volatile
    private var lastCacheCleanupAt = 0L

    override fun onEnable() {
        startAutomation()
        val now = System.currentTimeMillis()
        handledSnsIds.clear()
        handledAt.clear()
        handledSnsIds.addAll(savedHandledIds)
        val restoredTimes = runCatching {
            DefaultJson.decodeFromString<Map<String, Long>>(savedHandledAt)
        }.getOrNull().orEmpty()
        handledSnsIds.forEach { handledAt[it] = restoredTimes[it] ?: now }
        lastAttemptAt.clear()
        loadAiReplyState()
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
        var handledChanged = false
        val handledIterator = handledAt.entries.iterator()
        while (handledIterator.hasNext()) {
            val entry = handledIterator.next()
            if (entry.value < cutoff) {
                handledSnsIds.remove(entry.key)
                handledIterator.remove()
                handledChanged = true
            }
        }
        if (handledChanged) {
            savedHandledIds = handledSnsIds.toSet()
            savedHandledAt = DefaultJson.encodeToString(handledAt.toMap())
        }
        MomentsCacheRetention.prune(lastAttemptAt, { it }, now)

        synchronized(aiReplyLock) {
            var aiChanged = false
            val historyIterator = aiHistoryAt.entries.iterator()
            while (historyIterator.hasNext()) {
                val entry = historyIterator.next()
                if (entry.value >= cutoff) continue
                val key = entry.key
                aiCommentTexts.remove(key)
                aiCommentHistory.remove(key)
                aiCommentIds.remove(key)
                historyIterator.remove()
                aiChanged = true
            }
            if (aiChanged) {
                savedAiCommentIds = DefaultJson.encodeToString(aiCommentIds.mapValues { it.value.toList() })
                savedAiHistoryAt = DefaultJson.encodeToString(aiHistoryAt.toMap())
                persistAiCommentState()
            }
        }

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

        val snsTableId = WeMomentsApi.getSnsTableId(snsInfo) ?: return
        val snsId = WeMomentsApi.getSnsIdLong(snsInfo)
        // 数字 snsId 是同一条朋友圈在各入口下唯一稳定的标识; table id 在不同入口可能不一致。
        val handledKey = snsId?.toString() ?: snsTableId
        // 作者 + 发布时间是另一种稳定标识, 即使两种 id 都拿不到同一形态也能命中同一条帖子。
        val postKey = "$owner:$createTimeSeconds"
        if (isIntercepted(snsInfo)) return
        if (handledKey in handledSnsIds || postKey in handledSnsIds || snsTableId in handledSnsIds) return
        if (!canAttempt(postKey)) return
        // 本地评论表是最权威的去重依据: 即使内存标记丢失(重启、清缓存、超过 500 条被淘汰),
        // 只要这条朋友圈下已经有自己发出的评论, 就绝不能再评论一次。
        if (snsId != null && hasOwnComment(snsId)) {
            rememberHandled(handledKey, postKey)
            return
        }

        val template = commentText.trim()
        val result = sendWithDelay(intervalSeconds * 1000L) {
            if (!isAutomationCurrent(scope)) {
                return@sendWithDelay WeMomentsApi.ActionResult(
                    success = true, sent = false, message = "automation stopped",
                )
            }
            if (handledKey in handledSnsIds || postKey in handledSnsIds || snsTableId in handledSnsIds) {
                return@sendWithDelay WeMomentsApi.ActionResult(
                    success = true, sent = false, message = "already handled",
                )
            }
            // 排队等延迟的这段时间里可能已经发过一条 (多入口并发), 发送前再核对一次评论表。
            if (snsId != null && hasOwnComment(snsId)) {
                rememberHandled(handledKey, postKey)
                return@sendWithDelay WeMomentsApi.ActionResult(
                    success = true, sent = false, message = "already commented",
                )
            }
            if (WeMomentsApi.isDeleted(snsInfo)) {
                return@sendWithDelay WeMomentsApi.ActionResult(
                    success = true, sent = false, message = "deleted/recalled",
                )
            }
            val generated = if (aiEnabled) {
                AutoCommentAi.generate(snsInfo = snsInfo, config = aiConfig())
            } else {
                null
            }
            // Generation waits on the CDN and the model, so the feature may have been switched off.
            if (!isAutomationCurrent(scope)) {
                return@sendWithDelay WeMomentsApi.ActionResult(
                    success = true, sent = false, message = "automation stopped",
                )
            }
            // AI 生成失败(例如视频无法识别)时退回固定文案, 保证这类朋友圈也能被评论;
            // rememberHandled 会在发送前记账, 所以不会因生成失败而反复刷同一句固定评论。
            val text = generated?.takeIf { it.isNotBlank() } ?: template
            if (text.isBlank()) {
                // AI 没生成内容且没配置固定文案, 没有内容可发, 记为已处理避免反复重试。
                rememberHandled(handledKey, postKey)
                return@sendWithDelay WeMomentsApi.ActionResult(
                    success = true, sent = false, message = "no comment text available",
                )
            }
            // 先记账再发送: 宿主即使在发送后抛出异常(评论其实已经发出), 也不会在下一轮扫描
            // 再发一条同样的评论。
            rememberHandled(handledKey, postKey)
            val snsKey = snsId?.toString()
            if (snsKey != null) rememberAiComment(snsKey, text)
            val action = WeMomentsApi.comment(snsInfo, text)
            if (!action.sent && snsKey != null) forgetAiComment(snsKey, text)
            action
        }

        if (result.success) {
            WeLogger.i(TAG, "auto-comment $source sent=${result.sent}, owner=$owner, sns=$snsTableId")
        } else {
            val message = "auto-comment $source failed, owner=$owner, sns=$snsTableId, message=${result.message}"
            result.error?.let { WeLogger.w(TAG, message, it) } ?: WeLogger.w(TAG, message)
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

    private fun rememberHandled(vararg snsIds: String) {
        val now = System.currentTimeMillis()
        var touched = false
        snsIds.forEach {
            if (it.isBlank()) return@forEach
            handledSnsIds.add(it)
            handledAt[it] = now
            touched = true
        }
        if (!touched) return
        if (handledSnsIds.size > MAX_HANDLED_IDS) {
            val iterator = handledSnsIds.iterator()
            while (handledSnsIds.size > MAX_HANDLED_IDS && iterator.hasNext()) {
                handledAt.remove(iterator.next())
                iterator.remove()
            }
        }
        // 与已持久化的记录取并集: 进程刚启动时 KvStore 可能还没就绪 (读出来是空集), 直接覆盖
        // 会把历史记录清空, 于是重启后把所有旧帖再评论一遍。
        savedHandledIds = savedHandledIds + handledSnsIds
        savedHandledAt = DefaultJson.encodeToString(
            runCatching { DefaultJson.decodeFromString<Map<String, Long>>(savedHandledAt) }
                .getOrDefault(emptyMap()) + handledAt.toMap()
        )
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
        val snsKey = snsId.toString()
        if (WeMomentsApi.rawQuerySnsInfo(
                "SELECT 1 FROM SnsComment WHERE snsID = ? AND (isSend = 1 OR talker = ?) LIMIT 1",
                arrayOf(snsKey, WeApi.selfWxId),
            ).use { it.moveToFirst() }
        ) return true
        if (!hasAiCommentHistory(snsKey)) return false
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
                if (content.isNotEmpty() && isOurAiText(snsKey, content)) return@use true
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
    fun rememberPostedComment(snsKey: String, text: String) = rememberAiComment(snsKey, text)

    /** 记录已处理的朋友圈, 避免自动评论对同一条再发一次。 */
    fun markCommentHandled(snsTableId: String) = rememberHandled(snsTableId)

    /**
     * 清空 AI 评论的持久化缓存及内存镜像。
     *
     * 这些标记保存在 KvStore(即微信内部存储)中, 清理后模块会忘记评论过哪些朋友圈,
     * 相当于重新开始。
     */
    fun clearAiCaches() {
        synchronized(aiReplyLock) {
            aiCommentTexts.clear()
            aiCommentHistory.clear()
            aiCommentIds.clear()
            aiHistoryAt.clear()
            savedAiCommentIds = ""
            savedAiHistoryAt = ""
            persistAiCommentState()
        }
        handledSnsIds.clear()
        handledAt.clear()
        lastAttemptAt.clear()
        savedHandledIds = emptySet()
        savedHandledAt = ""
        WeLogger.i(TAG, "cleared AI comment caches")
    }

    /** Remembers the comment we posted so its own DB row can be recognised later. */
    private fun rememberAiComment(snsTableId: String, text: String) {
        val normalized = text.trim()
        if (normalized.isEmpty()) return
        synchronized(aiReplyLock) {
            aiCommentTexts[snsTableId] = normalized
            val texts = aiCommentHistory.getOrPut(snsTableId) { ConcurrentHashMap.newKeySet() }
            texts.add(normalized)
            while (texts.size > MAX_AI_TEXTS_PER_POST) {
                val iterator = texts.iterator()
                if (!iterator.hasNext()) break
                iterator.next()
                iterator.remove()
            }
            trimAiCommentTexts()
            aiHistoryAt[snsTableId] = System.currentTimeMillis()
            persistAiCommentState()
            savedAiHistoryAt = DefaultJson.encodeToString(aiHistoryAt.toMap())
        }
    }

    private fun forgetAiComment(snsTableId: String, text: String) {
        val normalized = text.trim()
        synchronized(aiReplyLock) {
            if (aiCommentTexts[snsTableId] == normalized) aiCommentTexts.remove(snsTableId)
            aiCommentHistory[snsTableId]?.let { texts ->
                texts.remove(normalized)
                if (texts.isEmpty()) aiCommentHistory.remove(snsTableId)
            }
            persistAiCommentState()
        }
    }

    /** Caller must hold [aiReplyLock]. */
    private fun persistAiCommentState() {
        savedAiCommentTexts = DefaultJson.encodeToString(aiCommentTexts.toMap())
        savedAiCommentHistory = DefaultJson.encodeToString(aiCommentHistory.mapValues { it.value.toList() })
    }

    private fun isOurAiText(snsTableId: String, text: String): Boolean {
        val normalized = text.trim()
        if (normalized.isEmpty()) return false
        if (aiCommentTexts[snsTableId]?.trim() == normalized) return true
        return aiCommentHistory[snsTableId]?.any { it.trim() == normalized } == true
    }

    private fun hasAiCommentHistory(snsTableId: String): Boolean =
        aiCommentTexts.containsKey(snsTableId) || aiCommentHistory.containsKey(snsTableId)

    private fun loadAiReplyState() {
        synchronized(aiReplyLock) {
            aiCommentTexts.clear()
            aiCommentHistory.clear()
            aiCommentIds.clear()
            aiHistoryAt.clear()
            runCatching { DefaultJson.decodeFromString<Map<String, String>>(savedAiCommentTexts) }
                .getOrNull()?.let(aiCommentTexts::putAll)
            runCatching { DefaultJson.decodeFromString<Map<String, List<String>>>(savedAiCommentHistory) }
                .getOrNull()
                ?.forEach { (key, texts) ->
                    aiCommentHistory[key] = ConcurrentHashMap.newKeySet<String>().apply { addAll(texts) }
                }
            // Rows recorded before the per-post text history existed still need to match.
            if (aiCommentHistory.isEmpty()) {
                aiCommentTexts.forEach { (key, text) ->
                    aiCommentHistory[key] = ConcurrentHashMap.newKeySet<String>().apply { add(text) }
                }
            }
            runCatching { DefaultJson.decodeFromString<Map<String, List<Long>>>(savedAiCommentIds) }
                .getOrNull()
                ?.forEach { (key, ids) -> aiCommentIds[key] = ConcurrentHashMap.newKeySet<Long>().apply { addAll(ids) } }
                ?: runCatching { DefaultJson.decodeFromString<Map<String, Long>>(savedAiCommentIds) }
                    .getOrNull()
                    ?.forEach { (key, id) -> aiCommentIds[key] = ConcurrentHashMap.newKeySet<Long>().apply { add(id) } }
            runCatching { DefaultJson.decodeFromString<Map<String, Long>>(savedAiHistoryAt) }
                .getOrNull()?.let(aiHistoryAt::putAll)
            // 旧版本没有记录时间戳: 首次升级时以当前时间起算, 不会立即清掉仍可能需要的去重记录。
            val now = System.currentTimeMillis()
            aiCommentHistory.keys.forEach { aiHistoryAt.putIfAbsent(it, now) }
            aiCommentIds.keys.forEach { aiHistoryAt.putIfAbsent(it, now) }
        }
    }

    private fun trimAiCommentTexts() {
        val overflow = aiCommentTexts.size - MAX_AI_COMMENT_META
        if (overflow > 0) {
            aiCommentTexts.keys.asSequence().take(overflow).toList().forEach { aiCommentTexts.remove(it) }
        }
        val historyOverflow = aiCommentHistory.size - MAX_AI_COMMENT_META
        if (historyOverflow > 0) {
            aiCommentHistory.keys.asSequence().take(historyOverflow).toList()
                .forEach { aiCommentHistory.remove(it) }
        }
    }

    private fun trimAiCommentIds() {
        val overflow = aiCommentIds.size - MAX_AI_COMMENT_META
        if (overflow <= 0) return
        aiCommentIds.keys.asSequence().take(overflow).toList().forEach { aiCommentIds.remove(it) }
    }

    private fun canAttempt(snsTableId: String): Boolean = synchronized(lastAttemptAt) {
        val now = System.currentTimeMillis()
        val last = lastAttemptAt[snsTableId] ?: 0L
        if (now - last < RETRY_INTERVAL_MS) return@synchronized false
        lastAttemptAt[snsTableId] = now
        true
    }

    private fun sendWithDelay(
        delay: Long,
        block: () -> WeMomentsApi.ActionResult,
    ): WeMomentsApi.ActionResult = synchronized(actionLock) {
        if (delay > 0L) {
            val wait = delay - (System.currentTimeMillis() - lastActionSentAt)
            if (wait > 0L) Thread.sleep(wait)
        }
        val result = block()
        if (result.sent) lastActionSentAt = System.currentTimeMillis()
        result
    }
}
