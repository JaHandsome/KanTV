package com.kantv.app.ui

import android.app.Activity
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.doOnNextLayout
import androidx.core.view.setPadding
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kantv.app.catalog.ChannelDirectory
import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.epg.EpgChannelRef
import com.kantv.app.epg.EpgChannelSchedule
import com.kantv.app.epg.EpgGuide
import com.kantv.app.epg.EpgProgrammeState
import com.kantv.app.epg.EpgSourceState
import com.kantv.app.epg.toEpgChannelRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 频道浏览三页（GROUPS / CHANNELS / GUIDE）的 View 渲染层（客户端重构 2-3b）。
 *
 * 只负责渲染、焦点记忆（focusRowKey / 垂直焦点链 / 最小滚动）与 EPG 行填充；
 * 键位判定在 [ChannelBrowseNav]，播放、换源、操作面板、离开浏览等动作全部经 [Host]
 * 回调交回宿主。视觉规格与焦点行为逐字保留自原 MainActivity 私有实现，零行为变更。
 */
class ChannelBrowsePanel(
    private val activity: Activity,
    private val root: FrameLayout,
    private val ui: ScreenUi,
    private val host: Host,
) {
    /** 渲染层与宿主的通信面：只回调，不直接触碰播放、订阅或导航状态。 */
    interface Host {
        fun channels(): List<ChannelEntity>
        fun currentChannel(): ChannelEntity?
        fun play(channel: ChannelEntity, sourceIndex: Int? = null)
        fun showChannelSources(channel: ChannelEntity)
        fun showGroupChannels(groupTitle: String?)
        /** GROUPS 页首行"搜索频道"：打开电视端搜索面板。 */
        fun showSearch()
        fun showSettings()
        fun notifyProgrammeUnavailable(message: String)
        suspend fun loadEpg(refs: List<EpgChannelRef>): EpgGuide

        /** GROUPS 页再退 = 离开浏览（宿主回全屏）。 */
        fun dismissBrowse()

        /** 最近观看频道 ID（按最近播放倒序，最多 10 条）。 */
        fun recentChannelIds(): List<String>

        /** 已收藏频道 ID（保持收藏顺序）。 */
        fun favoriteChannelIds(): List<String>

        /** 返回分类页（例如当前收藏分类变空时）。 */
        fun showChannelGroups()
    }

    /** 分组行的焦点标记（GROUPS 页"确认进入该组"的判定依据）。 */
    data class GroupTarget(val title: String?)

    /** GROUPS 页首行"搜索频道"的焦点标记（确认/右键打开搜索）。 */
    object SearchTarget

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var verticalFocusButtons = emptyList<Button>()
    private var verticalFocusScroll: ScrollView? = null
    private var groupsPanel: LinearLayout? = null
    private var groupsRowsContainer: LinearLayout? = null
    private var groupsEntries: List<BrowseGroupEntry> = emptyList()
    private var groupsButtonsByTitle: Map<String?, Button> = emptyMap()
    private var channelList: RecyclerView? = null
    private var channelAdapter: ChannelAdapter? = null
    private var channelTitleView: TextView? = null
    private var pendingChannelPosition: Int? = null
    private var focusLayoutListenerArmed = false
    private var focusRowKey: String? = null
    private var selectedGroupTitle: String? = null
    private var hasBrowsedGroup = false
    private var guideGeneration = 0L
    private var guideChannelId: String? = null
    /** 宿主切走（clearOverlay）时为 true 的反面：用于作废未完成的 GUIDE EPG 填充。 */
    private var showingGuide = false

    /** 所选组（GUIDE 回退到 CHANNELS 的落点；解冻路径也用）。 */
    val currentGroupTitle: String?
        get() = selectedGroupTitle

    /** 仅在搜索结果打开的节目单中保留焦点落点。 */
    var guideSearchChannelId: String? = null
        private set

    fun retreat(page: ChannelBrowseNav.Page) =
        ChannelBrowseNav.retreat(page, guideFromSearch = guideSearchChannelId != null)

    /**
     * GROUPS 页。[resetGroupMemory] 由宿主按"进入本页前的屏幕"传入：
     * 从 CHANNELS/GUIDE 回退进来时保留组记忆，从其他页进来时清零。
     */
    fun showGroups(resetGroupMemory: Boolean) {
        if (resetGroupMemory) hasBrowsedGroup = false
        showingGuide = false
        val channels = host.channels()
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(28))
            background = ui.rounded(0xB31A1E25.toInt(), 0)
        }
        panel.addView(ui.title("选择分类"))
        panel.addView(ui.body("每个频道只列一次 · 确认/右键查看频道"))
        if (channels.isEmpty()) {
            groupsPanel = null
            groupsRowsContainer = null
            groupsEntries = emptyList()
            groupsButtonsByTitle = emptyMap()
            panel.addView(ui.body("还没有频道"))
            val settingsButton = ui.tvButton("前往设置", onRowFocused = ::rememberRowFocus) { host.showSettings() }
            verticalFocusButtons = listOf(settingsButton)
            verticalFocusScroll = null
            panel.addView(settingsButton)
            panel.post { settingsButton.requestFocus() }
        } else {
            val entries = buildBrowseGroupEntries(channels, host.recentChannelIds(), host.favoriteChannelIds())
            val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val scroll = ScrollView(activity).apply { addView(rows) }
            val focusTarget = populateGroupRows(rows, scroll, entries, host.currentChannel())
            groupsPanel = panel
            groupsRowsContainer = rows
            groupsEntries = entries
            panel.addView(scroll, LinearLayout.LayoutParams(matchSize, 0, 1f))
            panel.post {
                focusTarget?.let {
                    it.requestFocus()
                    it.requestRectangleOnScreen(android.graphics.Rect(0, 0, it.width, it.height), false)
                }
            }
        }
        root.addView(panel, FrameLayout.LayoutParams(ui.dp(520), matchSize, Gravity.START))
    }

    /**
     * 后台枢纽同步更新目录时原位刷新分类页，避免整层清场和焦点丢失。
     * 返回 true 表示已完成原位更新；返回 false 时由宿主做完整重建。
     */
    fun updateGroupsInPlace(): Boolean {
        val panel = groupsPanel ?: return false
        val rows = groupsRowsContainer ?: return false
        val scroll = verticalFocusScroll ?: return false
        if (!panel.isAttachedToWindow) return false
        val channels = host.channels()
        if (channels.isEmpty()) return false
        val newEntries = buildBrowseGroupEntries(channels, host.recentChannelIds(), host.favoriteChannelIds())
        if (newEntries == groupsEntries) return true
        val sameKeys = newEntries.map { it.title } == groupsEntries.map { it.title }
        if (sameKeys) {
            newEntries.forEach { entry ->
                groupsButtonsByTitle[entry.title]?.text = groupRowLabel(entry)
            }
            groupsEntries = newEntries
            return true
        }
        val focusedKey = focusKeyOf(activity.currentFocus?.tag) ?: focusRowKey
        val savedScrollY = scroll.scrollY
        val focusTarget = populateGroupRows(rows, scroll, newEntries, host.currentChannel(), preferredFocusKey = focusedKey)
        groupsEntries = newEntries
        panel.post {
            scroll.scrollTo(0, savedScrollY)
            focusTarget?.requestFocus()
        }
        return true
    }

    private fun populateGroupRows(
        rows: LinearLayout,
        scroll: ScrollView,
        entries: List<BrowseGroupEntry>,
        current: ChannelEntity?,
        preferredFocusKey: String? = null,
    ): View? {
        rows.removeAllViews()
        val searchButton = ui.tvButton("搜索频道", onRowFocused = ::rememberRowFocus) { host.showSearch() }
        searchButton.tag = SearchTarget
        rows.addView(searchButton)
        val groupButtons = mutableListOf(searchButton)
        val byTitle = linkedMapOf<String?, Button>()
        val currentCategory = current?.let { ChannelDirectory.category(it) }
        var focusTarget: View? = null
        entries.forEach { entry ->
            val button = ui.tvButton(groupRowLabel(entry), onRowFocused = ::rememberRowFocus) {
                host.showGroupChannels(entry.title)
            }
            button.tag = GroupTarget(entry.title)
            if (focusTarget == null) focusTarget = button
            if (hasBrowsedGroup && selectedGroupTitle == entry.title) {
                focusTarget = button
            } else if (!hasBrowsedGroup && currentCategory != null && entry.title == currentCategory) {
                focusTarget = button
            }
            rows.addView(button)
            groupButtons += button
            byTitle[entry.title] = button
        }
        val keyToRestore = preferredFocusKey ?: focusRowKey
        keyToRestore?.let { remembered ->
            groupButtons.firstOrNull { focusKeyOf(it.tag) == remembered }?.let { focusTarget = it }
        }
        groupsButtonsByTitle = byTitle
        linkVerticalFocus(groupButtons, scroll)
        return focusTarget
    }

    /** CHANNELS 页：所选组的频道行 + EPG 行填充（异步，面板被移除时自动作废）。 */
    fun showChannels(groupTitle: String?) {
        showingGuide = false
        selectedGroupTitle = groupTitle
        hasBrowsedGroup = true
        val channels = host.channels()
        val favoriteIds = host.favoriteChannelIds()
        val groupChannels = resolveBrowseGroupChannels(channels, groupTitle, host.recentChannelIds(), favoriteIds)
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(28))
            background = ui.rounded(0xB31A1E25.toInt(), 0)
        }
        val titleView = ui.title("${groupTitle ?: "全部频道"} · ${groupChannels.size} 台")
        channelTitleView = titleView
        panel.addView(titleView)
        panel.addView(ui.body("确认播放 · 右键查看节目单与收藏 · 左键返回"))
        if (groupChannels.isEmpty()) {
            channelList = null
            channelAdapter = null
            panel.addView(ui.body(if (groupTitle == GROUP_FAVORITES) "还没有收藏频道，按频道右键可加入收藏" else "当前分类暂无频道"))
            val backButton = ui.tvButton("返回分类", onRowFocused = ::rememberRowFocus) { host.showChannelGroups() }
            verticalFocusButtons = listOf(backButton)
            verticalFocusScroll = null
            panel.addView(backButton)
            root.addView(panel, FrameLayout.LayoutParams(ui.channelPanelWidth(), matchSize, Gravity.START))
            panel.post { backButton.requestFocus() }
            return
        }
        val currentId = host.currentChannel()?.id
        val initial = initialChannelFocusIndex(groupChannels, focusRowKey, guideChannelId, currentId)
        val rows = ChannelAdapter(groupChannels, currentId, favoriteIds.toSet())
        val list = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            itemAnimator = null
            setHasFixedSize(true)
            adapter = rows
        }
        channelList = list
        channelAdapter = rows
        panel.addView(list, LinearLayout.LayoutParams(matchSize, 0, 1f))
        root.addView(panel, FrameLayout.LayoutParams(ui.channelPanelWidth(), matchSize, Gravity.START))
        if (initial >= 0) focusChannel(list, initial)
        scope.launch {
            val guide = host.loadEpg(channels.map { it.toEpgChannelRef() })
            if (channelList === list) rows.updateGuide(guide, host.currentChannel()?.id)
        }
    }

    /**
     * 后台枢纽同步或收藏变更时原位差量更新频道列表（DiffUtil），
     * 不拆重建面板，也不夺走用户当前焦点。
     */
    fun updateChannelsInPlace(restoreFocusIfLost: Boolean = false): Boolean {
        val list = channelList ?: return false
        val adapter = channelAdapter ?: return false
        if (!list.isAttachedToWindow) return false
        val channels = host.channels()
        val favoriteIds = host.favoriteChannelIds()
        val groupChannels = resolveBrowseGroupChannels(channels, selectedGroupTitle, host.recentChannelIds(), favoriteIds)
        if (groupChannels.isEmpty()) return false
        val focusedChannel = activity.currentFocus?.tag as? ChannelEntity
        val focusedPos = list.focusedChild?.let(list::getChildAdapterPosition) ?: RecyclerView.NO_POSITION
        channelTitleView?.text = "${selectedGroupTitle ?: "全部频道"} · ${groupChannels.size} 台"
        pendingChannelPosition = pendingPositionInList(pendingChannelPosition, groupChannels.size)
        adapter.updateChannels(groupChannels, host.currentChannel()?.id, favoriteIds.toSet())
        if (focusedChannel != null) {
            val newIndex = groupChannels.indexOfFirst { it.id == focusedChannel.id }
                .takeIf { it >= 0 }
                ?: focusedPos.coerceIn(0, groupChannels.lastIndex)
            val currentFocusedId = (activity.currentFocus?.tag as? ChannelEntity)?.id
            if (currentFocusedId != groupChannels[newIndex].id) {
                focusChannel(list, newIndex)
            }
        } else if (restoreFocusIfLost) {
            val targetIndex = initialChannelFocusIndex(groupChannels, focusRowKey, guideChannelId, host.currentChannel()?.id)
            if (targetIndex >= 0) focusChannel(list, targetIndex)
        }
        scope.launch {
            val guide = host.loadEpg(channels.map { it.toEpgChannelRef() })
            if (channelList === list) adapter.updateGuide(guide, host.currentChannel()?.id)
        }
        return true
    }

    private class ChannelHolder(val button: Button) : RecyclerView.ViewHolder(button)

    private inner class ChannelAdapter(
        private var channels: List<ChannelEntity>,
        private var currentId: String?,
        private var favoriteIds: Set<String>,
    ) : RecyclerView.Adapter<ChannelHolder>() {
        private var guide: EpgGuide? = null
        private var programmeTimeMs = 0L

        fun updateChannels(
            updated: List<ChannelEntity>,
            newCurrentId: String?,
            newFavoriteIds: Set<String>,
        ) {
            val oldItems = channels
            val oldCurrent = currentId
            val oldFavorites = favoriteIds
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldItems.size
                override fun getNewListSize(): Int = updated.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                    oldItems[oldItemPosition].id == updated[newItemPosition].id

                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                    val oldItem = oldItems[oldItemPosition]
                    val newItem = updated[newItemPosition]
                    return oldItem.name == newItem.name &&
                        (oldItem.id == oldCurrent) == (newItem.id == newCurrentId) &&
                        (oldItem.id in oldFavorites) == (newItem.id in newFavoriteIds)
                }
            }, false)
            channels = updated
            currentId = newCurrentId
            favoriteIds = newFavoriteIds
            diff.dispatchUpdatesTo(this)
        }

        fun updateGuide(guide: EpgGuide, currentId: String?) {
            this.guide = guide
            this.currentId = currentId
            programmeTimeMs = System.currentTimeMillis()
            notifyItemRangeChanged(0, itemCount, ProgrammePayload)
        }

        override fun getItemCount() = channels.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelHolder {
            lateinit var button: Button
            button = ui.tvButton("", onRowFocused = ::rememberRowFocus) {
                host.play(button.tag as ChannelEntity)
            }.apply {
                layoutParams = RecyclerView.LayoutParams(layoutParams as ViewGroup.MarginLayoutParams).apply {
                    height = ui.dp(84)
                }
                maxLines = 2
                includeFontPadding = false
                setLineSpacing(ui.dp(3).toFloat(), 1f)
                ellipsize = TextUtils.TruncateAt.END
            }
            return ChannelHolder(button)
        }

        override fun onBindViewHolder(holder: ChannelHolder, position: Int) {
            val channel = channels[position]
            holder.button.tag = channel
            bindText(holder.button, channel)
        }

        override fun onBindViewHolder(holder: ChannelHolder, position: Int, payloads: MutableList<Any>) {
            if (ProgrammePayload in payloads) bindText(holder.button, channels[position])
            else onBindViewHolder(holder, position)
        }

        private fun bindText(button: Button, channel: ChannelEntity) {
            val programme = guide?.let { programmeLabel(it.schedules[channel.id], programmeTimeMs) }
            button.text = channelRowText(channel.name, programme, channel.id == currentId, channel.id in favoriteIds)
        }
    }

    private object ProgrammePayload

    // Resolve by position after layout. Key repeats can replace the pending target before the next frame.
    private fun focusChannel(list: RecyclerView, position: Int) {
        val row = list.findViewHolderForAdapterPosition(position)?.itemView
        if (row != null && pendingChannelPosition == null) {
            val margin = ui.dp(5)
            val delta = channelScrollDelta(row.top - margin, row.bottom + margin, list.height)
            if (delta != 0) list.scrollBy(0, delta)
            row.requestFocus()
            return
        }
        pendingChannelPosition = position
        if (!focusLayoutListenerArmed) {
            focusLayoutListenerArmed = true
            list.doOnNextLayout {
                if (channelList !== list) return@doOnNextLayout
                focusLayoutListenerArmed = false
                if (pendingChannelPosition == null || list.height <= 0) return@doOnNextLayout
                list.post {
                    if (channelList !== list) return@post
                    val latest = pendingChannelPosition ?: return@post
                    if (list.height <= 0) return@post
                    val item = list.findViewHolderForAdapterPosition(latest)?.itemView
                    if (item == null) {
                        focusChannel(list, latest)
                        return@post
                    }
                    pendingChannelPosition = null
                    val margin = ui.dp(5)
                    val delta = channelScrollDelta(item.top - margin, item.bottom + margin, list.height)
                    if (delta != 0) list.scrollBy(0, delta)
                    item.requestFocus()
                }
            }
        }
        list.scrollToPosition(position)
    }

    /** GUIDE 页：底部浮窗节目表（EPG 异步填充，换页/重复进入按代际作废）。 */
    fun showGuide(channel: ChannelEntity, fromSearch: Boolean, onBack: () -> Unit) {
        guideSearchChannelId = if (fromSearch) channel.id else null
        if (!fromSearch) guideChannelId = channel.id
        val generation = ++guideGeneration
        showingGuide = true
        val panel = ui.playbackPanel("${channel.name} · 节目表", root)
        val live = ui.tvButton("观看直播") { host.play(channel) }
        panel.addView(live)
        panel.addView(ui.tvButton("切换线路") { host.showChannelSources(channel) })
        val message = ui.body("正在加载节目表…直播不受影响。")
        panel.addView(message)
        val programmes = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(programmes)
        panel.addView(ui.tvButton(if (fromSearch) "返回搜索" else "返回频道", action = onBack))
        panel.post { live.requestFocus() }
        scope.launch {
            val guide = host.loadEpg(host.channels().map { it.toEpgChannelRef() })
            if (!showingGuide || generation != guideGeneration || !panel.isAttachedToWindow) return@launch
            val schedule = guide.schedules[channel.id]
            val now = System.currentTimeMillis()
            val startFormat = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
            val endFormat = java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
            message.text = when {
                schedule?.programmes.isNullOrEmpty() -> "暂未找到这个频道的节目单，可以正常观看直播。"
                guide.status.state == EpgSourceState.STALE_CACHE -> "更新暂未成功，显示上次缓存节目单，请以实际播出为准。"
                else -> "节目时间按电视本地时区显示，请以实际播出为准。"
            }
            var currentProgrammeButton: Button? = null
            val canMoveInitialFocus = activity.currentFocus === live
            schedule?.programmes?.forEach { programme ->
                val state = programme.stateAt(now)
                val label = when (state) {
                    EpgProgrammeState.PAST -> "已播 · 暂无回看"
                    EpgProgrammeState.CURRENT -> "正在播出 · 确认看直播"
                    EpgProgrammeState.FUTURE -> "即将播出"
                }
                val text = "${startFormat.format(java.util.Date(programme.startAtMs))} – ${endFormat.format(java.util.Date(programme.endAtMs))}\n${programme.title}\n$label"
                programmes.addView(ui.tvButton(text) {
                    val currentState = programme.stateAt(System.currentTimeMillis())
                    if (currentState == EpgProgrammeState.CURRENT) host.play(channel)
                    else host.notifyProgrammeUnavailable(
                        if (currentState == EpgProgrammeState.PAST) "这个节目暂未接入回看资源" else "这个节目尚未播出",
                    )
                }.apply {
                    layoutParams.height = ui.dp(112)
                    textSize = 19f
                    if (state == EpgProgrammeState.CURRENT) currentProgrammeButton = this
                })
            }
            if (canMoveInitialFocus) panel.post { currentProgrammeButton?.requestFocus() }
        }
    }

    /** 上下键焦点移动：焦点优先 + 按需最小滚动（目标已在可视区时列表完全不动）。 */
    fun moveVerticalFocus(offset: Int): Boolean {
        channelList?.let { list ->
            val focused = list.focusedChild?.let(list::getChildAdapterPosition) ?: RecyclerView.NO_POSITION
            val count = list.adapter?.itemCount ?: return false
            val target = verticalChannelTarget(focused, offset, count, pendingChannelPosition) ?: return false
            if (target != (pendingChannelPosition ?: focused)) focusChannel(list, target)
            return true
        }
        val buttons = verticalFocusButtons
        val currentIndex = buttons.indexOf(activity.currentFocus)
        if (currentIndex < 0) return false
        val target = buttons.getOrNull(currentIndex + offset) ?: return true
        if (!target.isAttachedToWindow) return false
        val scroll = verticalFocusScroll
        if (scroll == null) {
            target.requestFocus()
            return true
        }
        target.requestFocus()
        scroll.post {
            val top = target.top
            val bottom = top + target.height
            when {
                top - ui.dp(5) < scroll.scrollY -> scroll.smoothScrollTo(0, (top - ui.dp(5)).coerceAtLeast(0))
                bottom + ui.dp(5) > scroll.scrollY + scroll.height ->
                    scroll.smoothScrollTo(0, (bottom + ui.dp(5) - scroll.height).coerceAtLeast(0))
                else -> Unit
            }
        }
        return true
    }

    /** 宿主 clearOverlay 时调用：断开垂直焦点链并作废未完成的 GUIDE EPG 填充。 */
    fun onHidden() {
        showingGuide = false
        guideSearchChannelId = null
        groupsPanel = null
        groupsRowsContainer = null
        groupsEntries = emptyList()
        groupsButtonsByTitle = emptyMap()
        channelList = null
        channelAdapter = null
        channelTitleView = null
        pendingChannelPosition = null
        focusLayoutListenerArmed = false
        verticalFocusButtons = emptyList()
        verticalFocusScroll = null
    }

    fun release() = scope.cancel()

    private fun rememberRowFocus(tag: Any?) {
        focusKeyOf(tag)?.let { focusRowKey = it }
    }

    private fun focusKeyOf(tag: Any?): String? = when (tag) {
        is SearchTarget -> "search"
        is GroupTarget -> "group:${tag.title}"
        is ChannelEntity -> "channel:${tag.id}"
        else -> null
    }

    private fun linkVerticalFocus(buttons: List<Button>, scroll: ScrollView) {
        verticalFocusButtons = buttons
        verticalFocusScroll = scroll
        buttons.forEach { if (it.id == View.NO_ID) it.id = View.generateViewId() }
        buttons.forEachIndexed { index, button ->
            if (index > 0) button.nextFocusUpId = buttons[index - 1].id
            if (index < buttons.lastIndex) button.nextFocusDownId = buttons[index + 1].id
        }
    }

    companion object {
        const val GROUP_RECENTS = "最近观看"
        const val GROUP_FAVORITES = "我的收藏"
        private const val matchSize = ViewGroup.LayoutParams.MATCH_PARENT
    }
}

internal data class BrowseGroupEntry(
    val title: String?,
    val label: String,
    val count: Int,
)

internal fun groupRowLabel(entry: BrowseGroupEntry): String = "${entry.label}    ${entry.count}"

internal fun buildBrowseGroupEntries(
    channels: List<ChannelEntity>,
    recentIds: List<String>,
    favoriteIds: List<String>,
): List<BrowseGroupEntry> {
    if (channels.isEmpty()) return emptyList()
    val byId = channels.associateBy { it.id }
    val recents = recentIds.mapNotNull { byId[it] }.distinctBy { it.id }
    val favorites = favoriteIds.mapNotNull { byId[it] }.distinctBy { it.id }
    return buildList {
        if (recents.isNotEmpty()) {
            add(BrowseGroupEntry(ChannelBrowsePanel.GROUP_RECENTS, ChannelBrowsePanel.GROUP_RECENTS, recents.size))
        }
        if (favorites.isNotEmpty()) {
            add(BrowseGroupEntry(ChannelBrowsePanel.GROUP_FAVORITES, ChannelBrowsePanel.GROUP_FAVORITES, favorites.size))
        }
        add(BrowseGroupEntry(null, "全部频道", channels.size))
        channels.groupBy { ChannelDirectory.category(it) }.forEach { (group, groupChannels) ->
            add(BrowseGroupEntry(group, group, groupChannels.size))
        }
    }
}

internal fun resolveBrowseGroupChannels(
    channels: List<ChannelEntity>,
    groupTitle: String?,
    recentIds: List<String>,
    favoriteIds: List<String>,
): List<ChannelEntity> {
    val byId = channels.associateBy { it.id }
    return when (groupTitle) {
        null -> channels
        ChannelBrowsePanel.GROUP_RECENTS -> recentIds.mapNotNull { byId[it] }.distinctBy { it.id }
        ChannelBrowsePanel.GROUP_FAVORITES -> favoriteIds.mapNotNull { byId[it] }.distinctBy { it.id }
        else -> channels.filter { ChannelDirectory.category(it) == groupTitle }
    }
}

internal fun showEmptyBrowseShowsSearch(): Boolean = false

internal fun initialChannelFocusIndex(
    channels: List<ChannelEntity>,
    focusRowKey: String?,
    guideChannelId: String?,
    currentId: String?,
): Int {
    if (channels.isEmpty()) return -1
    if (focusRowKey?.startsWith("channel:") == true) {
        val remembered = focusRowKey.removePrefix("channel:")
        val index = channels.indexOfFirst { it.id == remembered }
        if (index >= 0) return index
    }
    val anchor = guideChannelId ?: currentId
    return channels.indexOfFirst { it.id == anchor }.coerceAtLeast(0)
}

internal fun pendingPositionInList(pending: Int?, count: Int): Int? =
    if (count > 0) pending?.coerceIn(0, count - 1) else null

/** null delegates to the host. Returning the current index consumes a boundary key. */
internal fun verticalChannelTarget(focused: Int, offset: Int, count: Int, pending: Int? = null): Int? {
    val current = pendingPositionInList(pending, count) ?: focused
    if (current !in 0 until count) return null
    return (current.toLong() + offset).coerceIn(0L, count - 1L).toInt()
}

internal fun channelScrollDelta(top: Int, bottom: Int, height: Int): Int = when {
    top < 0 -> top
    bottom > height -> bottom - height
    else -> 0
}

internal fun programmeLabel(schedule: EpgChannelSchedule?, nowMs: Long): String {
    val window = schedule?.window(nowMs)
    return when {
        window?.current != null -> "正在播：${window.current.title}"
        window?.next != null -> "接下来：${window.next.title}"
        !schedule?.programmes.isNullOrEmpty() -> "查看节目单"
        else -> "暂无节目单"
    }
}

/**
 * 频道行双行文案：第一行频道名（观看中加"正在观看"前缀，已收藏加"★ "标记），第二行节目单（80% 字号）。
 * 纯文本组装，无 View 依赖。
 */
internal fun channelRowText(
    name: String,
    programme: String?,
    active: Boolean,
    favorite: Boolean = false,
): CharSequence {
    val firstLine = (if (active) "正在观看  " else "") + (if (favorite) "★ " else "") + name
    if (programme.isNullOrBlank()) return firstLine
    val text = android.text.SpannableString("$firstLine\n$programme")
    text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, firstLine.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    text.setSpan(android.text.style.RelativeSizeSpan(1.08f), 0, firstLine.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    text.setSpan(android.text.style.RelativeSizeSpan(0.80f), firstLine.length + 1, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    return text
}
