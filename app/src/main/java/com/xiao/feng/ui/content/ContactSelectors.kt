package com.xiao.feng.ui.content

import android.icu.text.Transliterator
import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Chat
import com.composables.icons.materialsymbols.outlined.Compare_arrows
import com.composables.icons.materialsymbols.outlined.Deselect
import com.composables.icons.materialsymbols.outlined.Expand_less
import com.composables.icons.materialsymbols.outlined.Expand_more
import com.composables.icons.materialsymbols.outlined.Folder
import com.composables.icons.materialsymbols.outlined.Groups
import com.composables.icons.materialsymbols.outlined.Label
import com.composables.icons.materialsymbols.outlined.Person
import com.composables.icons.materialsymbols.outlined.Schedule
import com.composables.icons.materialsymbols.outlined.Search
import com.composables.icons.materialsymbols.outlined.Select_all
import com.composables.icons.materialsymbols.outlined.Sort_by_alpha
import com.composables.icons.materialsymbols.outlined.Swap_vert
import com.composables.icons.materialsymbols.outlined.Tag
import com.xiao.feng.R
import com.xiao.feng.i18n.LocalXiaoFengLocalizedContext
import com.xiao.feng.features.api.core.WeApi
import com.xiao.feng.features.api.core.WeContactLabelApi
import com.xiao.feng.features.api.core.WeDatabaseApi
import com.xiao.feng.features.api.core.models.IWeContact
import com.xiao.feng.features.api.core.models.WeContact
import com.xiao.feng.features.api.core.models.WeGroup
import com.xiao.feng.features.api.core.models.WeOfficialAccount
import com.xiao.feng.features.items.chat.ConversationAggregation
import com.xiao.feng.features.items.chat.ConversationGrouping
import com.xiao.feng.data.KvStore
import com.xiao.feng.utils.WeLogger
import com.xiao.feng.utils.android.showToast
import com.xiao.feng.utils.strings.isGroupChatWxId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.CollationKey
import java.text.Collator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private const val SELECTED_SECTION_KEY = "\u0000selected"
private const val NEWEST_SECTION_KEY = "\u0000newest"
private const val OLDEST_SECTION_KEY = "\u0000oldest"

enum class FilterType(@StringRes val displayNameRes: Int) {
    ALL(R.string.contact_filter_all),
    FRIENDS(R.string.contact_filter_friends),
    GROUPS(R.string.contact_filter_groups),
    OFFICIAL_ACCOUNTS(R.string.contact_filter_official_accounts),
    OTHERS(R.string.contact_filter_others),
}

private enum class ContactFilterMode(val icon: ImageVector, @StringRes val nameRes: Int) {
    LABELS(MaterialSymbols.Outlined.Label, R.string.contact_filter_mode_labels),
    AGGREGATION(MaterialSymbols.Outlined.Folder, R.string.contact_filter_mode_aggregation),
    GROUPING(MaterialSymbols.Outlined.Groups, R.string.contact_filter_mode_grouping),
}

private var persistedContactFilterMode by KvStore.prefOption(
    "contact_selector_filter_mode",
    ContactFilterMode.LABELS.name,
)

private data class ContactFilterOption(
    val id: String,
    val name: String,
    val wxIds: Set<String>,
)

enum class SortMode(val icon: ImageVector) {
    ALPHABETICAL(MaterialSymbols.Outlined.Sort_by_alpha),
    LAST_MESSAGE_TIME(MaterialSymbols.Outlined.Schedule);

    @StringRes
    fun displayNameRes(reversed: Boolean): Int = when (this) {
        ALPHABETICAL -> if (reversed) R.string.contact_sort_alphabetical_descending
        else R.string.contact_sort_alphabetical_ascending
        LAST_MESSAGE_TIME -> if (reversed) R.string.contact_sort_oldest_first
        else R.string.contact_sort_newest_first
    }
}

@Composable
fun BaseContactSelector(
    title: String,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    // 传原始会话列表即可: 搜索过滤、分类筛选和排序都在这里按当前选中的分类懒做,
    // 避免一打开对话框就对几万条会话全量排序。
    contacts: List<IWeContact>,
    confirmButtonText: String,
    confirmButtonEnabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    selectionKey: Any,
    isSelected: (IWeContact) -> Boolean,
    showConfirmButton: Boolean = true,
    dismissButtonText: String? = null,
    avatarModelProvider: ((IWeContact) -> Any)? = { it.avatarUrl },
    subtitleProvider: ((IWeContact) -> String)? = { it.wxId },
    leadingControl: @Composable (LazyItemScope.(IWeContact) -> Unit)? = null,
    trailingControl: @Composable (LazyItemScope.(IWeContact) -> Unit)? = null,
    onItemClick: (IWeContact) -> Unit,
    onSelectAll: ((List<IWeContact>) -> Unit)? = null,
    onDeselectAll: ((List<IWeContact>) -> Unit)? = null,
    onInvertSelection: ((List<IWeContact>) -> Unit)? = null,
    onCleanupUnjoinedGroups: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val localizedContext = LocalXiaoFengLocalizedContext.current
    val currentLocalizedContext = rememberUpdatedState(localizedContext)
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val alphabet = remember { listOf(SELECTED_SECTION_KEY) + ('A'..'Z').map { it.toString() } + "#" }

    val transliterator = remember {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Transliterator.getInstance("Han-Latin; Any-Latin; Latin-ASCII")
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    // 分组字母缓存 (首字符 -> A-Z / #)。
    // ICU 的 Transliterator 很慢, 而 groupedContacts 会在每次搜索按键时对整个列表重跑一遍;
    // 不同的首字符数量远小于联系人数量, 按首字符缓存后主线程基本只是查表。
    val initialCache = remember { ConcurrentHashMap<Char, String>() }

    fun initialOf(displayName: String): String {
        val name = displayName.trim()
        if (name.isEmpty()) return "#"
        val firstChar = name.first()
        initialCache[firstChar]?.let { return it }

        val upper = firstChar.uppercaseChar()
        val initial = if (upper in 'A'..'Z') {
            upper.toString()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && transliterator != null) {
            // ICU Transliterator 不是线程安全的, 预热协程与主线程可能同时进来。
            val pinyin = synchronized(transliterator) { transliterator.transliterate(firstChar.toString()) }
            val c = pinyin.firstOrNull()?.uppercaseChar() ?: '#'
            if (c in 'A'..'Z') c.toString() else "#"
        } else {
            "#"
        }
        initialCache[firstChar] = initial
        return initial
    }

    var friendWxIds by remember { mutableStateOf(emptySet<String>()) }
    var groupWxIds by remember { mutableStateOf(emptySet<String>()) }
    var officialAccountWxIds by remember { mutableStateOf(emptySet<String>()) }
    var allLabels by remember { mutableStateOf(emptyList<WeContactLabelApi.ContactLabel>()) }
    // 标签成员、归拢/分组选项都按需加载: 打开时只取标签名, 用户真正选中之后才去查对应数据。
    var labelContactsMap by remember { mutableStateOf(emptyMap<String, Set<String>>()) }
    var isLoadingLabelMembers by remember { mutableStateOf(false) }
    var aggregationOptions by remember { mutableStateOf(emptyList<ContactFilterOption>()) }
    var groupingOptions by remember { mutableStateOf(emptyList<ContactFilterOption>()) }
    var isAggregationLoaded by remember { mutableStateOf(false) }
    var isGroupingLoaded by remember { mutableStateOf(false) }
    // 类型集合 (好友/群聊/公众号) 只查一次, 用来给每条会话归类并算 chip 计数。
    var isTypeSetsLoaded by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            // 先在 IO 线程把分组字母算好, 主线程之后每次按键都只命中缓存。
            // (之后新增的联系人会在 initialOf 里按需补算, 结果一致。)
            runCatching { contacts.forEach { initialOf(it.displayName) } }

            if (!WeDatabaseApi.isReady) {
                withContext(Dispatchers.Main) {
                    showToast(
                        context,
                        currentLocalizedContext.value.getString(R.string.contact_filter_database_unavailable),
                    )
                    isTypeSetsLoaded = true
                }
                return@withContext
            }

            try {
                val friends = WeDatabaseApi.getFriends().map { it.wxId }.toSet()
                val groups = WeDatabaseApi.getGroups().map { it.wxId }.toSet()
                val officialAccounts = WeDatabaseApi.getOfficialAccounts().map { it.wxId }.toSet()
                val labels = WeContactLabelApi.getAllLabels()

                withContext(Dispatchers.Main) {
                    friendWxIds = friends
                    groupWxIds = groups
                    officialAccountWxIds = officialAccounts
                    allLabels = labels
                    isTypeSetsLoaded = true
                }
            } catch (e: Exception) {
                WeLogger.e("ContactSelectors", "Failed to load filters in coroutine", e)
                withContext(Dispatchers.Main) {
                    isTypeSetsLoaded = true
                }
            }
        }
    }

    // null 表示跟随默认分类 (第一个可用分类, 好友优先), 用户点过 chip 之后才固定下来。
    var selectedType by remember { mutableStateOf<FilterType?>(null) }
    var filterMode by remember {
        val persistedMode = ContactFilterMode.entries.firstOrNull {
            it.name == persistedContactFilterMode
        }
        mutableStateOf(
            when (persistedMode) {
                ContactFilterMode.AGGREGATION -> if (ConversationAggregation.isEnabled) persistedMode else ContactFilterMode.LABELS
                ContactFilterMode.GROUPING -> if (ConversationGrouping.isEnabled) persistedMode else ContactFilterMode.LABELS
                ContactFilterMode.LABELS, null -> ContactFilterMode.LABELS
            }
        )
    }
    var selectedLabelName by remember { mutableStateOf<String?>(null) }
    var selectedAggregationId by remember { mutableStateOf<String?>(null) }
    var selectedGroupingId by remember { mutableStateOf<String?>(null) }

    var filtersExpanded by remember { mutableStateOf(true) }

    // 选中某个标签时才去查它的成员, 查到的结果缓存下来, 再次选中直接命中。
    LaunchedEffect(filterMode, selectedLabelName) {
        if (filterMode != ContactFilterMode.LABELS) return@LaunchedEffect
        val labelName = selectedLabelName ?: return@LaunchedEffect
        if (labelContactsMap.containsKey(labelName)) return@LaunchedEffect
        val labelId = allLabels.firstOrNull { it.labelName == labelName }?.labelId ?: return@LaunchedEffect
        if (!WeDatabaseApi.isReady) return@LaunchedEffect
        isLoadingLabelMembers = true
        val wxIds = withContext(Dispatchers.IO) {
            runCatching { WeContactLabelApi.getContactsByLabelId(labelId).toSet() }
                .onFailure { WeLogger.e("ContactSelectors", "Failed to load label members", it) }
                .getOrDefault(emptySet())
        }
        labelContactsMap = labelContactsMap + (labelName to wxIds)
        isLoadingLabelMembers = false
    }

    // 归拢/分组选项同样按需加载: 切到对应模式才去算。
    LaunchedEffect(filterMode) {
        when (filterMode) {
            ContactFilterMode.LABELS -> Unit
            ContactFilterMode.AGGREGATION -> {
                if (isAggregationLoaded || !ConversationAggregation.isEnabled) return@LaunchedEffect
                val options = withContext(Dispatchers.IO) {
                    ConversationAggregation.aggregationFolders().map { folder ->
                        ContactFilterOption(
                            id = folder.id,
                            name = folder.name,
                            wxIds = ConversationAggregation.folderMembers(folder.id).toSet(),
                        )
                    }
                }
                aggregationOptions = options
                isAggregationLoaded = true
            }
            ContactFilterMode.GROUPING -> {
                if (isGroupingLoaded || !ConversationGrouping.isEnabled) return@LaunchedEffect
                val options = withContext(Dispatchers.IO) {
                    ConversationGrouping.groupFilterOptions(currentLocalizedContext.value).map { group ->
                        ContactFilterOption(group.id, group.name, group.members.toSet())
                    }
                }
                groupingOptions = options
                isGroupingLoaded = true
            }
        }
    }

    var sortMode by remember { mutableStateOf(SortMode.ALPHABETICAL) }
    var sortReversed by remember { mutableStateOf(false) }
    var lastMessageTimes by remember { mutableStateOf<Map<String, Long>?>(null) }
    var isSortLoading by remember { mutableStateOf(false) }

    fun switchSortMode(target: SortMode) {
        if (target == sortMode || isSortLoading) return
        if (target == SortMode.ALPHABETICAL) {
            sortMode = SortMode.ALPHABETICAL
            return
        }
        // 切换到按最近消息时间排序
        if (lastMessageTimes != null) {
            sortMode = SortMode.LAST_MESSAGE_TIME
            return
        }
        isSortLoading = true
        coroutineScope.launch {
            val times = withContext(Dispatchers.IO) {
                if (WeDatabaseApi.isReady) WeDatabaseApi.getLastMessageTimes() else null
            }
            // getLastMessageTimes() 内部吞掉异常后返回空表, 所以空结果也当作失败:
            // 否则会静默按"所有会话时间相同"排出一个随意的顺序, 而且缓存住之后再也不会重试。
            if (times.isNullOrEmpty()) {
                val currentResources = currentLocalizedContext.value
                showToast(
                    context,
                    currentResources.getString(R.string.contact_sort_database_unavailable),
                )
            } else {
                lastMessageTimes = times
                sortMode = SortMode.LAST_MESSAGE_TIME
            }
            isSortLoading = false
        }
    }

    // 搜索只在原始列表上做一次字符串过滤, 排序留给真正要展示的那个分类。
    val matchedContacts = remember(contacts, searchQuery) { filterContacts(contacts, searchQuery) }

    val typeCounts = remember(matchedContacts, friendWxIds, groupWxIds, officialAccountWxIds) {
        var friends = 0
        var groups = 0
        var officialAccounts = 0
        var others = 0
        for (contact in matchedContacts) {
            val isGroup = contact is WeGroup || contact.wxId.endsWith("@chatroom") || contact.wxId in groupWxIds
            val isOfficial = contact is WeOfficialAccount || contact.wxId.startsWith("gh_") || contact.wxId in officialAccountWxIds
            val isFriend = contact.wxId in friendWxIds || contact is WeContact && !isGroup && !isOfficial && contact.type and 1 != 0
            when {
                isGroup -> groups++
                isOfficial -> officialAccounts++
                isFriend -> friends++
                else -> others++
            }
        }
        mapOf(
            FilterType.ALL to matchedContacts.size,
            FilterType.FRIENDS to friends,
            FilterType.GROUPS to groups,
            FilterType.OFFICIAL_ACCOUNTS to officialAccounts,
            FilterType.OTHERS to others
        )
    }

    // Row visibility is decided from the full contact list so that filter rows do not
    // disappear while a search query is active (the filters still apply, hiding them is confusing).
    val allTypeCounts = remember(contacts, friendWxIds, groupWxIds, officialAccountWxIds) {
        var friends = 0
        var groups = 0
        var officialAccounts = 0
        var others = 0
        for (contact in contacts) {
            val isGroup = contact is WeGroup || contact.wxId.endsWith("@chatroom") || contact.wxId in groupWxIds
            val isOfficial = contact is WeOfficialAccount || contact.wxId.startsWith("gh_") || contact.wxId in officialAccountWxIds
            val isFriend = contact.wxId in friendWxIds || contact is WeContact && !isGroup && !isOfficial && contact.type and 1 != 0
            when {
                isGroup -> groups++
                isOfficial -> officialAccounts++
                isFriend -> friends++
                else -> others++
            }
        }
        mapOf(
            FilterType.ALL to contacts.size,
            FilterType.FRIENDS to friends,
            FilterType.GROUPS to groups,
            FilterType.OFFICIAL_ACCOUNTS to officialAccounts,
            FilterType.OTHERS to others
        )
    }

    // 好友排第一, 「全部」永远排最后: 打开对话框时不希望一上来就渲染几万条会话。
    val availableTypes = remember(allTypeCounts) {
        listOf(
            FilterType.FRIENDS,
            FilterType.GROUPS,
            FilterType.OFFICIAL_ACCOUNTS,
            FilterType.OTHERS,
            FilterType.ALL,
        ).filter { type -> type == FilterType.ALL || allTypeCounts[type] ?: 0 > 0 }
    }
    // 默认落在第一个可用分类上, 用户点过 chip 之后才固定。
    val currentType = selectedType ?: availableTypes.firstOrNull() ?: FilterType.ALL
    val showTypeFilterRow = remember(availableTypes, isTypeSetsLoaded) {
        isTypeSetsLoaded && availableTypes.size > 2
    }


    val labelCounts = remember(matchedContacts, labelContactsMap) {
        labelContactsMap.mapValues { (_, wxIds) ->
            matchedContacts.count { it.wxId in wxIds }
        }
    }
    // 成员还没加载的标签先照常显示 (选中时才查), 已经查过且一条都没命中的直接隐藏;
    // 正在选中的那个始终保留, 否则 chip 会自己消失。
    val availableLabels = remember(contacts, allLabels, labelContactsMap, selectedLabelName) {
        allLabels.filter { label ->
            if (label.labelName == selectedLabelName) return@filter true
            val wxIds = labelContactsMap[label.labelName] ?: return@filter true
            contacts.any { it.wxId in wxIds }
        }
    }
    val availableAggregationOptions = remember(contacts, aggregationOptions) {
        aggregationOptions.filter { option -> contacts.any { it.wxId in option.wxIds } }
    }
    val availableGroupingOptions = remember(contacts, groupingOptions) {
        groupingOptions.filter { option -> contacts.any { it.wxId in option.wxIds } }
    }
    val availableFilterModes = remember(isTypeSetsLoaded) {
        if (!isTypeSetsLoaded) emptyList()
        else ContactFilterMode.entries.filter { mode ->
            mode == ContactFilterMode.LABELS || when (mode) {
                ContactFilterMode.AGGREGATION -> ConversationAggregation.isEnabled
                ContactFilterMode.GROUPING -> ConversationGrouping.isEnabled
                ContactFilterMode.LABELS -> true
            }
        }
    }
    val showFilterModeRow = availableFilterModes.isNotEmpty()

    val displayedContacts = remember(matchedContacts, currentType, filterMode, selectedLabelName, selectedAggregationId, selectedGroupingId, friendWxIds, groupWxIds, officialAccountWxIds, labelContactsMap, aggregationOptions, groupingOptions) {
        matchedContacts.filter { contact ->
            val isGroup = contact is WeGroup || contact.wxId.endsWith("@chatroom") || contact.wxId in groupWxIds
            val isOfficial = contact is WeOfficialAccount || contact.wxId.startsWith("gh_") || contact.wxId in officialAccountWxIds
            val isFriend = contact.wxId in friendWxIds || contact is WeContact && !isGroup && !isOfficial && contact.type and 1 != 0

            val matchesType = when (currentType) {
                FilterType.ALL -> true
                FilterType.FRIENDS -> isFriend
                FilterType.GROUPS -> isGroup
                FilterType.OFFICIAL_ACCOUNTS -> isOfficial
                FilterType.OTHERS -> !isFriend && !isGroup && !isOfficial
            }

            val matchesMode = when (filterMode) {
                ContactFilterMode.LABELS -> selectedLabelName == null || contact.wxId in (labelContactsMap[selectedLabelName] ?: emptySet())
                ContactFilterMode.AGGREGATION -> selectedAggregationId == null || contact.wxId in (aggregationOptions.firstOrNull { it.id == selectedAggregationId }?.wxIds ?: emptySet())
                ContactFilterMode.GROUPING -> selectedGroupingId == null || contact.wxId in (groupingOptions.firstOrNull { it.id == selectedGroupingId }?.wxIds ?: emptySet())
            }

            matchesType && matchesMode
        }
    }

    // 排序放到后台线程: 选中「全部」时要排几万条会话, 主线程排会直接卡住对话框。
    var sortedDisplayedContacts by remember { mutableStateOf<List<IWeContact>?>(null) }
    var isSortingContacts by remember { mutableStateOf(false) }
    LaunchedEffect(displayedContacts, sortMode) {
        if (sortMode == SortMode.LAST_MESSAGE_TIME) {
            sortedDisplayedContacts = displayedContacts
            return@LaunchedEffect
        }
        // 小列表几十条排序几乎瞬完成, 不必为每一帧转圈; 只有「全部」这种量级才显示加载态。
        isSortingContacts = displayedContacts.size >= 500
        sortedDisplayedContacts = withContext(Dispatchers.Default) {
            sortContactsByDisplayName(displayedContacts)
        }
        isSortingContacts = false
    }

    val groupedContacts = remember(sortedDisplayedContacts, initialCache, selectionKey, sortMode, sortReversed, lastMessageTimes) {
        val ordered = sortedDisplayedContacts ?: emptyList()
        if (sortMode == SortMode.LAST_MESSAGE_TIME) {
            val times = lastMessageTimes ?: emptyMap()
            val sorted = if (sortReversed) {
                ordered.sortedBy { times[it.wxId] ?: Long.MIN_VALUE }
            } else {
                ordered.sortedByDescending { times[it.wxId] ?: Long.MIN_VALUE }
            }
            val (selected, rest) = sorted.partition { isSelected(it) }
            linkedMapOf<String, List<IWeContact>>().apply {
                if (selected.isNotEmpty()) put(SELECTED_SECTION_KEY, selected)
                if (rest.isNotEmpty()) {
                    put(if (sortReversed) OLDEST_SECTION_KEY else NEWEST_SECTION_KEY, rest)
                }
            }
        } else {
            ordered.groupBy { contact ->
                if (isSelected(contact)) SELECTED_SECTION_KEY else initialOf(contact.displayName)
            }.toSortedMap { c1, c2 ->
                when {
                    c1 == c2 -> 0
                    c1 == SELECTED_SECTION_KEY -> -1
                    c2 == SELECTED_SECTION_KEY -> 1
                    c1 == "#" -> 1
                    c2 == "#" -> -1
                    else -> if (sortReversed) c2.compareTo(c1) else c1.compareTo(c2)
                }
            } as Map<String, List<IWeContact>>
        }
    }

    val sectionIndices = remember(groupedContacts) {
        val mapping = mutableMapOf<String, Int>()
        var currentFlatIndex = 0
        groupedContacts.forEach { (letter, contactsInGroup) ->
            mapping[letter] = currentFlatIndex
            currentFlatIndex += 1
            currentFlatIndex += contactsInGroup.size
        }
        mapping
    }

    AlertDialogContent(
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight(),
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = onSearchQueryChange,
                        modifier = Modifier.weight(1f),
                        placeholder = { Text(stringResource(R.string.contact_search_hint)) },
                        leadingIcon = {
                            Icon(
                                MaterialSymbols.Outlined.Search,
                                contentDescription = stringResource(R.string.contact_search_content_description),
                            )
                        },
                        singleLine = true
                    )
                    IconButton(onClick = { filtersExpanded = !filtersExpanded }) {
                        Icon(
                            imageVector = if (filtersExpanded) {
                                MaterialSymbols.Outlined.Expand_less
                            } else {
                                MaterialSymbols.Outlined.Expand_more
                            },
                            contentDescription = stringResource(
                                if (filtersExpanded) R.string.contact_filters_collapse
                                else R.string.contact_filters_expand,
                            ),
                        )
                    }
                }

                AnimatedVisibility(
                    visible = filtersExpanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (showTypeFilterRow) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                items(availableTypes) { type ->
                                    val isSelected = currentType == type
                                    val count = typeCounts[type] ?: 0
                                    val displayName = stringResource(type.displayNameRes)
                                    FilterChip(
                                        selected = isSelected,
                                        onClick = { selectedType = type },
                                        label = {
                                            Text(
                                                stringResource(
                                                    R.string.contact_filter_with_count,
                                                    displayName,
                                                    count,
                                                ),
                                            )
                                        },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = when (type) {
                                                    FilterType.ALL -> MaterialSymbols.Outlined.Search
                                                    FilterType.FRIENDS -> MaterialSymbols.Outlined.Person
                                                    FilterType.GROUPS -> MaterialSymbols.Outlined.Groups
                                                    FilterType.OFFICIAL_ACCOUNTS -> MaterialSymbols.Outlined.Chat
                                                    FilterType.OTHERS -> MaterialSymbols.Outlined.Tag
                                                },
                                                contentDescription = displayName,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    )
                                }
                            }
                        }

                        if (showFilterModeRow) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                item {
                                    val modeIndex = availableFilterModes.indexOf(filterMode).coerceAtLeast(0)
                                    val hasMoreModes = availableFilterModes.size > 1
                                    FilterChip(
                                        selected = true,
                                        onClick = {
                                            if (!hasMoreModes) {
                                                showToast(
                                                    context,
                                                    localizedContext.getString(R.string.contact_filter_mode_enable_more),
                                                )
                                            } else {
                                                filterMode = availableFilterModes[(modeIndex + 1) % availableFilterModes.size]
                                                persistedContactFilterMode = filterMode.name
                                                selectedLabelName = null
                                                selectedAggregationId = null
                                                selectedGroupingId = null
                                            }
                                        },
                                        label = { Text(stringResource(filterMode.nameRes)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = filterMode.icon,
                                                contentDescription = stringResource(filterMode.nameRes),
                                                modifier = Modifier.size(16.dp),
                                            )
                                        },
                                    )
                                }

                                if (filterMode == ContactFilterMode.LABELS) {
                                    item {
                                        val isSelected = selectedLabelName == null
                                        FilterChip(
                                            selected = isSelected,
                                            onClick = { selectedLabelName = null },
                                            label = { Text(stringResource(R.string.contact_label_filter_all)) }
                                        )
                                    }

                                    items(availableLabels) { label ->
                                        val isSelected = selectedLabelName == label.labelName
                                        // 成员还没查过就不显示计数, 选中时按需加载。
                                        val labelCount = labelCounts[label.labelName]
                                        FilterChip(
                                            selected = isSelected,
                                            onClick = { selectedLabelName = if (isSelected) null else label.labelName },
                                            label = {
                                                Text(
                                                    if (labelCount == null) label.labelName
                                                    else stringResource(R.string.contact_label_with_count, label.labelName, labelCount)
                                                )
                                            }
                                        )
                                    }
                                } else {
                                    val options = if (filterMode == ContactFilterMode.AGGREGATION) {
                                        availableAggregationOptions
                                    } else {
                                        availableGroupingOptions
                                    }
                                    item {
                                        val isSelected = if (filterMode == ContactFilterMode.AGGREGATION) {
                                            selectedAggregationId == null
                                        } else {
                                            selectedGroupingId == null
                                        }
                                        FilterChip(
                                            selected = isSelected,
                                            onClick = {
                                                if (filterMode == ContactFilterMode.AGGREGATION) {
                                                    selectedAggregationId = null
                                                } else {
                                                    selectedGroupingId = null
                                                }
                                            },
                                            label = { Text(stringResource(R.string.contact_label_filter_all)) },
                                        )
                                    }
                                    items(options, key = { it.id }) { option ->
                                        val selectedId = if (filterMode == ContactFilterMode.AGGREGATION) selectedAggregationId else selectedGroupingId
                                        val isSelected = selectedId == option.id
                                        val count = matchedContacts.count { it.wxId in option.wxIds }
                                        FilterChip(
                                            selected = isSelected,
                                            onClick = {
                                                if (filterMode == ContactFilterMode.AGGREGATION) {
                                                    selectedAggregationId = if (isSelected) null else option.id
                                                } else {
                                                    selectedGroupingId = if (isSelected) null else option.id
                                                }
                                            },
                                            label = { Text(stringResource(R.string.contact_label_with_count, option.name, count)) },
                                        )
                                    }
                                }
                            }
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                                .padding(bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            SortMode.entries.forEach { mode ->
                                val displayName = stringResource(mode.displayNameRes(sortReversed))
                                FilterChip(
                                    selected = sortMode == mode,
                                    enabled = !isSortLoading,
                                    onClick = { switchSortMode(mode) },
                                    label = { Text(displayName) },
                                    leadingIcon = {
                                        if (isSortLoading && mode == SortMode.LAST_MESSAGE_TIME) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp
                                            )
                                        } else {
                                            Icon(
                                                imageVector = mode.icon,
                                                contentDescription = displayName,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                )
                            }

                            FilterChip(
                                selected = sortReversed,
                                enabled = !isSortLoading,
                                onClick = { sortReversed = !sortReversed },
                                label = {
                                    Icon(
                                        imageVector = MaterialSymbols.Outlined.Swap_vert,
                                        contentDescription = stringResource(R.string.contact_sort_direction_toggle),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            )
                        }

                        if (onSelectAll != null || onDeselectAll != null || onInvertSelection != null) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp)
                                    .padding(bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                onSelectAll?.let {
                                    FilterChip(
                                        selected = false,
                                        onClick = { it(displayedContacts) },
                                        label = { Text(stringResource(R.string.contact_select_all)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = MaterialSymbols.Outlined.Select_all,
                                                contentDescription = stringResource(R.string.contact_select_all),
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    )
                                }
                                onDeselectAll?.let {
                                    FilterChip(
                                        selected = false,
                                        onClick = { it(displayedContacts) },
                                        label = { Text(stringResource(R.string.contact_deselect_all)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = MaterialSymbols.Outlined.Deselect,
                                                contentDescription = stringResource(R.string.contact_deselect_all),
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    )
                                }
                                onInvertSelection?.let {
                                    FilterChip(
                                        selected = false,
                                        onClick = { it(displayedContacts) },
                                        label = { Text(stringResource(R.string.contact_invert_selection)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = MaterialSymbols.Outlined.Compare_arrows,
                                                contentDescription = stringResource(R.string.contact_invert_selection),
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    )
                                }
                            }
                        }
                        if (onCleanupUnjoinedGroups != null) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp)
                                    .padding(bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilterChip(
                                    selected = false,
                                    onClick = onCleanupUnjoinedGroups,
                                    label = { Text(stringResource(R.string.contact_cleanup_unjoined_groups)) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = MaterialSymbols.Outlined.Deselect,
                                            contentDescription = stringResource(R.string.contact_cleanup_unjoined_groups),
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))

                if (!isTypeSetsLoaded || isLoadingLabelMembers || isSortingContacts) {
                    // 分类数据还没就绪 / 标签成员或大列表正在加载: 先转圈, 不要一上来就渲染整张会话表。
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                } else if (displayedContacts.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.contact_no_matches),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(vertical = 4.dp)
                        ) {
                            groupedContacts.forEach { (letter, contactsInGroup) ->
                                stickyHeader(key = "header_$letter") {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        color = MaterialTheme.colorScheme.surfaceContainerHighest
                                    ) {
                                        Text(
                                            text = when (letter) {
                                                SELECTED_SECTION_KEY -> stringResource(R.string.contact_selected_section)
                                                NEWEST_SECTION_KEY -> stringResource(R.string.contact_sort_newest_first)
                                                OLDEST_SECTION_KEY -> stringResource(R.string.contact_sort_oldest_first)
                                                else -> letter
                                            },
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }

                                items(
                                    items = contactsInGroup,
                                    key = { it.wxId }
                                ) { contact ->
                                    Row(
                                        modifier = Modifier
                                            .animateItem()
                                            .fillMaxWidth()
                                            .clickable { onItemClick(contact) }
                                            .padding(vertical = 12.dp, horizontal = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (leadingControl != null) {
                                            leadingControl(contact)
                                            Spacer(modifier = Modifier.width(12.dp))
                                        }

                                        AsyncImage(
                                            model = avatarModelProvider?.invoke(contact) ?: contact.avatarUrl,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(32.dp)
                                                .clip(RoundedCornerShape(6.dp)),
                                            imageLoader = GlobalImageLoader
                                        )
                                        Spacer(modifier = Modifier.width(12.dp))

                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = contact.displayName,
                                                style = MaterialTheme.typography.bodyLarge
                                            )
                                            Text(
                                                text = subtitleProvider?.invoke(contact) ?: contact.wxId,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }

                                        if (trailingControl != null) {
                                            Spacer(modifier = Modifier.width(8.dp))
                                            trailingControl(contact)
                                        }
                                    }
                                }
                            }
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxHeight()
                                .padding(start = 8.dp, end = 4.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            val displayAlphabet = if (sortReversed) {
                                listOf(SELECTED_SECTION_KEY) + ('A'..'Z').map { it.toString() }.reversed() + "#"
                            } else {
                                alphabet
                            }
                            if (sortMode == SortMode.ALPHABETICAL) displayAlphabet.forEach { letter ->
                                val isAvailable = groupedContacts.containsKey(letter)
                                Text(
                                    text = if (letter == SELECTED_SECTION_KEY) "✓" else letter,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isAvailable) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                                    },
                                    modifier = Modifier
                                        .clickable {
                                            val targetIndex = if (letter == SELECTED_SECTION_KEY) {
                                                sectionIndices[SELECTED_SECTION_KEY]
                                            } else {
                                                val letterKeys = sectionIndices.keys.filter { it != SELECTED_SECTION_KEY }
                                                val targetLetter = if (sortReversed) {
                                                    letterKeys.firstOrNull { it.first() <= letter.first() }
                                                } else {
                                                    letterKeys.firstOrNull { it.first() >= letter.first() }
                                                } ?: sectionIndices.keys.lastOrNull()
                                                targetLetter?.let { sectionIndices[it] }
                                            }
                                            targetIndex?.let { index ->
                                                coroutineScope.launch {
                                                    listState.scrollToItem(index)
                                                }
                                            }
                                        }
                                        .padding(vertical = 2.dp, horizontal = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onDismiss) {
                Text(dismissButtonText ?: stringResource(R.string.dialog_cancel))
            }
        },
        confirmButton = if (showConfirmButton) {
            {
                Button(
                    onClick = onConfirm,
                    enabled = confirmButtonEnabled
                ) {
                    Text(confirmButtonText)
                }
            }
        } else null
    )
}

@Composable
fun SingleContactSelector(
    title: String,
    contacts: List<IWeContact>,
    initialSelectedWxId: String?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var selectedWxId by remember { mutableStateOf(initialSelectedWxId) }

    BaseContactSelector(
        title = title,
        searchQuery = searchQuery,
        onSearchQueryChange = { searchQuery = it },
        contacts = contacts,
        confirmButtonText = stringResource(R.string.dialog_confirm),
        confirmButtonEnabled = selectedWxId != null,
        onDismiss = onDismiss,
        onConfirm = { onConfirm(selectedWxId!!) },
        selectionKey = selectedWxId ?: "",
        isSelected = { it.wxId == selectedWxId },
        leadingControl = { contact ->
            RadioButton(
                selected = contact.wxId == selectedWxId,
                onClick = null
            )
        },
        onItemClick = { contact ->
            selectedWxId = contact.wxId
        }
    )
}

@Composable
fun ContactsSelector(
    title: String,
    contacts: List<IWeContact>,
    initialSelectedWxIds: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var selectedWxIds by remember { mutableStateOf(initialSelectedWxIds) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 列表全是群聊时, 允许一键清理「已退出/未加入」的群, 避免把不存在的群当成生效群。
    val isGroupSelector = contacts.isNotEmpty() && contacts.all { it.wxId.isGroupChatWxId }

    BaseContactSelector(
        title = title,
        searchQuery = searchQuery,
        onSearchQueryChange = { searchQuery = it },
        contacts = contacts,
        confirmButtonText = stringResource(R.string.contact_confirm_selected_count, selectedWxIds.size),
        confirmButtonEnabled = true,
        onDismiss = onDismiss,
        onConfirm = { onConfirm(selectedWxIds) },
        selectionKey = selectedWxIds,
        isSelected = { it.wxId in selectedWxIds },
        leadingControl = { contact ->
            Checkbox(
                checked = contact.wxId in selectedWxIds,
                onCheckedChange = null
            )
        },
        onItemClick = { contact ->
            selectedWxIds = if (contact.wxId in selectedWxIds) {
                selectedWxIds - contact.wxId
            } else {
                selectedWxIds + contact.wxId
            }
        },
        onSelectAll = { displayed ->
            selectedWxIds = selectedWxIds + displayed.map { it.wxId }
        },
        onDeselectAll = { displayed ->
            selectedWxIds = selectedWxIds - displayed.map { it.wxId }.toSet()
        },
        onInvertSelection = { displayed ->
            val displayedWxIds = displayed.map { it.wxId }.toSet()
            val newSelection = selectedWxIds.toMutableSet()
            for (wxId in displayedWxIds) {
                if (wxId in newSelection) {
                    newSelection.remove(wxId)
                } else {
                    newSelection.add(wxId)
                }
            }
            selectedWxIds = newSelection
        },
        onCleanupUnjoinedGroups = if (isGroupSelector) {
            {
                scope.launch {
                    val joined = withContext(Dispatchers.IO) {
                        runCatching {
                            WeDatabaseApi.getGroupsContainingMember(WeApi.selfWxId)
                                .map { it.wxId }
                                .toSet()
                        }.getOrNull()
                    }
                    if (joined.isNullOrEmpty()) {
                        showToast(
                            context,
                            context.getString(R.string.contact_cleanup_unjoined_groups_failed),
                        )
                        return@launch
                    }
                    val removed = selectedWxIds.count { it !in joined }
                    selectedWxIds = selectedWxIds.intersect(joined)
                    showToast(
                        context,
                        context.getString(R.string.contact_cleanup_unjoined_groups_done, removed),
                    )
                }
            }
        } else null
    )
}

private class SortableContact(
    val contact: IWeContact,
    val isBlankName: Boolean,
    val key: CollationKey,
)

/**
 * 按显示名排序 (与 `Collator.compare` 的顺序完全一致)。
 *
 * ICU 的 [Collator] 每次 compare 都要重新分析两个字符串, 排序过程里同一个名字会被反复分析;
 * 这里先给每个不同的显示名各算一份 [CollationKey] (每个名字只分析一次), 排序时只比较键。
 * `displayName` 是 getter (WeContact 每次都会重新拼字符串), 所以也只取一次。
 *
 * 只对当前分类真正要展示的列表调用, 所以点开「全部」之前不会为几万条会话算排序键。
 */
private fun sortContactsByDisplayName(contacts: List<IWeContact>): List<IWeContact> {
    if (contacts.size < 2) return contacts
    val collator = Collator.getInstance(Locale.CHINA)
    val keyCache = HashMap<String, CollationKey>()
    return contacts
        .map { contact ->
            val name = contact.displayName
            SortableContact(
                contact = contact,
                isBlankName = name.isBlank(),
                key = keyCache.getOrPut(name) { collator.getCollationKey(name) },
            )
        }
        .sortedWith(compareBy<SortableContact> { it.isBlankName }.thenBy { it.key })
        .map { it.contact }
}

/**
 * 搜索过滤 (保序)。在排序之前调用, 所以每敲一个字只需要一次字符串包含判断。
 */
private fun filterContacts(contacts: List<IWeContact>, query: String): List<IWeContact> {
    if (query.isEmpty()) return contacts
    return contacts.filter {
        it.displayName.contains(query, ignoreCase = true) ||
                it.wxId.contains(query, ignoreCase = true)
    }
}
