package com.kantv.app.ui

import android.app.Activity
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kantv.app.R
import com.kantv.app.catalog.ChannelDirectory
import com.kantv.app.catalog.ChannelEntity

/** 单层频道条。切组和目录更新复用同一列表，保留每个组上次聚焦的频道。 */
class ChannelBrowsePanel(
    private val activity: Activity,
    private val root: FrameLayout,
    private val ui: ScreenUi,
    private val host: Host,
) {
    interface Host {
        fun channels(): List<ChannelEntity>
        fun currentChannel(): ChannelEntity?
        fun play(channel: ChannelEntity)
        fun showSettings()
        fun recentChannelIds(): List<String>
        fun favoriteChannelIds(): List<String>
    }

    private var panel: LinearLayout? = null
    private var channelList: RecyclerView? = null
    private var channelAdapter: ChannelAdapter? = null
    private var heading: TextView? = null
    private var counter: TextView? = null
    private var groups = emptyList<BrowseGroupEntry>()
    private var groupIndex = -1
    private val focusRowKey = mutableMapOf<String?, String>()
    private var pendingChannelPosition: Int? = null
    private var focusLayoutListenerArmed = false

    fun showChannels() {
        val card = ui.cardPanel(paddingHDp = 16, paddingVDp = 18)
        panel = card
        root.addView(card, FrameLayout.LayoutParams(ui.channelPanelWidth(), MATCH_PARENT, Gravity.START).apply {
            setMargins(ui.dp(28), ui.dp(28), 0, ui.dp(28))
        })
        updateChannelsInPlace()
    }

    fun updateChannelsInPlace() {
        val card = panel ?: return
        val previous = groups.getOrNull(groupIndex)
        val current = host.currentChannel()
        groups = buildBrowseGroupEntries(host.channels(), host.recentChannelIds(), host.favoriteChannelIds())
        if (groups.isEmpty()) {
            clearList()
            card.removeAllViews()
            card.addView(ui.body("还没有频道"))
            val manage = ui.tvButton("前往管理") { host.showSettings() }
            card.addView(manage)
            manage.requestFocus()
            return
        }
        if (channelList == null) {
            card.removeAllViews()
            val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            heading = ui.title("").apply {
                textSize = 16f
                maxLines = 1
                setPadding(0, 0, 0, 0)
            }
            counter = ui.body("").apply {
                textSize = 12.5f
                setPadding(ui.dp(3), 0, 0, 0)
                isSingleLine = true
            }
            header.addView(heading, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            header.addView(counter, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            card.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            card.addView(ui.divider(topDp = 12, bottomDp = 10))
            val rows = ChannelAdapter()
            channelAdapter = rows
            val list = RecyclerView(activity).apply {
                layoutManager = LinearLayoutManager(activity)
                itemAnimator = null
                setHasFixedSize(true)
                adapter = rows
            }
            channelList = list
            card.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        val title = if (previous != null) previous.title else current?.let(ChannelDirectory::category)
        val index = groups.indexOfFirst { it.title == title }
        displayGroup(if (index >= 0) index else groups.indexOfFirst { it.title == null })
    }

    private fun displayGroup(index: Int) {
        val list = channelList ?: return
        val group = groups[index]
        groupIndex = index
        heading?.text = groupHeading(group.title, groups.size)
        val currentId = host.currentChannel()?.id
        val target = initialChannelFocusIndex(group.channels, focusRowKey[group.title], currentId)
        channelAdapter?.updateChannels(group.channels, currentId, host.favoriteChannelIds().toSet())
        rememberFocus(target)
        focusChannel(list, target)
    }

    private fun rememberFocus(position: Int) {
        val group = groups.getOrNull(groupIndex) ?: return
        val channel = group.channels.getOrNull(position) ?: return
        focusRowKey[group.title] = channel.id
        counter?.text = activity.getString(R.string.channel_index, position + 1, group.channels.size)
    }

    fun handleKey(keyCode: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (groups.size > 1) {
                    val step = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                    displayGroup(ChannelBrowseNav.cycleGroup(groupIndex, step, groups.size))
                }
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val list = channelList ?: return true
                val focused = list.focusedChild?.let(list::getChildAdapterPosition) ?: RecyclerView.NO_POSITION
                val offset = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                val count = groups[groupIndex].channels.size
                val target = verticalChannelTarget(focused, offset, count, pendingChannelPosition) ?: return true
                if (target != (pendingChannelPosition ?: focused)) focusChannel(list, target)
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val pending = pendingChannelPosition
                if (pending == null) return false
                groups[groupIndex].channels.getOrNull(pending)?.let(host::play)
            }
            else -> return false
        }
        return true
    }

    private class ChannelHolder(val button: Button) : RecyclerView.ViewHolder(button)

    private inner class ChannelAdapter : RecyclerView.Adapter<ChannelHolder>() {
        private var channels = emptyList<ChannelEntity>()
        private var currentId: String? = null
        private var favoriteIds = emptySet<String>()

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
                    return oldItem == newItem &&
                        (oldItem.id == oldCurrent) == (newItem.id == newCurrentId) &&
                        (oldItem.id in oldFavorites) == (newItem.id in newFavoriteIds)
                }
            }, false)
            channels = updated
            currentId = newCurrentId
            favoriteIds = newFavoriteIds
            diff.dispatchUpdatesTo(this)
        }

        override fun getItemCount() = channels.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelHolder {
            lateinit var button: Button
            button = ui.pillRow(
                label = "",
                heightDp = ROW_HEIGHT_DP,
                radiusDp = 12,
                paddingHDp = 14,
                marginVDp = ROW_MARGIN_DP,
                textSp = ROW_TEXT_SP,
                onRowFocused = {
                    val list = channelList
                    if (list != null && pendingChannelPosition == null && button.parent === list) {
                        rememberFocus(list.getChildAdapterPosition(button))
                    }
                },
                onFocusChanged = { row, focused ->
                    (row.tag as? ChannelEntity)?.let { row.text = label(it, focused) }
                },
            ) {
                (button.tag as? ChannelEntity)?.let(host::play)
            }.apply {
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, ui.dp(ROW_HEIGHT_DP)).apply {
                    setMargins(0, ui.dp(ROW_MARGIN_DP), 0, ui.dp(ROW_MARGIN_DP))
                }
                setHorizontallyScrolling(false)
            }
            return ChannelHolder(button)
        }

        override fun onBindViewHolder(holder: ChannelHolder, position: Int) {
            val channel = channels[position]
            holder.button.tag = channel
            holder.button.text = label(channel, holder.button.hasFocus())
        }

        /** 焦点进出时重排 ● / ★ 的颜色：聚焦行必须用深色高对比版本。 */
        private fun label(channel: ChannelEntity, focused: Boolean) =
            ui.channelLabel(channel.name, channel.id == currentId, channel.id in favoriteIds, focused)
    }

    // Resolve by position after layout. Key repeats can replace the pending target before the next frame.
    private fun focusChannel(list: RecyclerView, position: Int) {
        val row = list.findViewHolderForAdapterPosition(position)?.itemView
        if (row != null && pendingChannelPosition == null && !list.hasPendingAdapterUpdates()) {
            focusVisibleRow(list, row, position)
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
                    focusVisibleRow(list, item, latest)
                }
            }
        }
        list.scrollToPosition(position)
    }

    private fun focusVisibleRow(list: RecyclerView, row: View, position: Int) {
        val margin = ui.dp(3)
        val delta = channelScrollDelta(row.top - margin, row.bottom + margin, list.height)
        if (delta != 0) list.scrollBy(0, delta)
        if (row.hasFocus()) rememberFocus(position) else row.requestFocus()
    }

    fun onHidden() {
        panel = null
        focusRowKey.clear()
        clearList()
    }

    private fun clearList() {
        channelList = null
        channelAdapter = null
        heading = null
        counter = null
        groups = emptyList()
        groupIndex = -1
        pendingChannelPosition = null
        focusLayoutListenerArmed = false
    }

    companion object {
        const val GROUP_RECENTS = "最近观看"
        const val GROUP_FAVORITES = "我的收藏"
        private const val ROW_HEIGHT_DP = 52
        private const val ROW_MARGIN_DP = 3
        private const val ROW_TEXT_SP = 17f
    }
}

internal data class BrowseGroupEntry(val title: String?, val channels: List<ChannelEntity>)

internal fun groupHeading(title: String?, count: Int): String {
    val name = title ?: "全部频道"
    return if (count > 1) "‹ $name ›" else name
}

internal fun buildBrowseGroupEntries(
    channels: List<ChannelEntity>,
    recentIds: List<String>,
    favoriteIds: List<String>,
): List<BrowseGroupEntry> {
    if (channels.isEmpty()) return emptyList()
    val byId = channels.associateBy { it.id }
    return buildList {
        fun addIfPresent(title: String, ids: List<String>) {
            val rows = ids.distinct().mapNotNull(byId::get)
            if (rows.isNotEmpty()) add(BrowseGroupEntry(title, rows))
        }
        addIfPresent(ChannelBrowsePanel.GROUP_RECENTS, recentIds)
        addIfPresent(ChannelBrowsePanel.GROUP_FAVORITES, favoriteIds)
        add(BrowseGroupEntry(null, channels))
        channels.groupBy(ChannelDirectory::category).forEach { (title, rows) ->
            add(BrowseGroupEntry(title, rows))
        }
    }
}

internal fun initialChannelFocusIndex(
    channels: List<ChannelEntity>,
    focusRowKey: String?,
    currentId: String?,
): Int {
    if (channels.isEmpty()) return -1
    val remembered = channels.indexOfFirst { it.id == focusRowKey }
    if (remembered >= 0) return remembered
    return channels.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
}

/** null delegates to the host. Returning the current index consumes a boundary key. */
internal fun verticalChannelTarget(focused: Int, offset: Int, count: Int, pending: Int? = null): Int? {
    val current = pending ?: focused
    if (current !in 0 until count) return null
    return (current.toLong() + offset).coerceIn(0L, count - 1L).toInt()
}

internal fun channelScrollDelta(top: Int, bottom: Int, height: Int): Int = when {
    top < 0 -> top
    bottom > height -> bottom - height
    else -> 0
}

internal fun channelRowText(name: String, active: Boolean, favorite: Boolean = false): String =
    (if (active) "● " else "") + PlaybackUxPolicy.channelOsdContent(name, favorite)
