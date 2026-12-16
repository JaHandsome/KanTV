package com.kantv.app.ui

import android.app.Activity
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.kantv.app.BuildConfig
import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.playback.PlaybackDiagnosticSnapshot
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.PlaybackTrackKind
import com.kantv.app.playback.trackChoiceLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class SwitchTab(val title: String) { ROUTES("线路"), AUDIO("音轨"), SUBTITLES("字幕") }

internal sealed interface SwitchChoice {
    val label: String

    data class Route(override val label: String, val target: ManualSourceSelection) : SwitchChoice
    data class Track(
        override val label: String,
        val sessionId: Long,
        val kind: PlaybackTrackKind,
        val id: String?,
    ) : SwitchChoice
}

internal fun switchChoices(
    requests: List<PlaybackRequest>,
    activeUri: String?,
    snapshot: PlaybackDiagnosticSnapshot?,
): Map<SwitchTab, List<SwitchChoice>> = buildMap {
    if (requests.size >= 2) {
        val labels = ChannelSourceLabels.labelsForRequests(requests, activeUri)
        put(SwitchTab.ROUTES, requests.mapIndexed { index, request ->
            SwitchChoice.Route(labels[index], ManualSourceSelection.from(request))
        })
    }
    if (snapshot == null) return@buildMap
    val selectable = snapshot.tracks.filter { it.supported && it.selectionId != null }
    fun addTracks(tab: SwitchTab, kind: PlaybackTrackKind, minimum: Int) {
        val tracks = selectable.filter { it.kind == kind }.distinctBy { it.selectionId }
        if (tracks.size < minimum) return
        put(tab, buildList {
            fun addTrack(label: String, id: String?, selected: Boolean) {
                add(SwitchChoice.Track(if (selected) "✓ $label" else label, snapshot.sessionId, kind, id))
            }
            if (kind == PlaybackTrackKind.SUBTITLE) {
                addTrack("关闭字幕", null, tracks.none { it.selected })
            }
            tracks.forEachIndexed { index, track ->
                addTrack(trackChoiceLabel(track, index + 1), track.selectionId, track.selected)
            }
        })
    }
    addTracks(SwitchTab.AUDIO, PlaybackTrackKind.AUDIO, 2)
    addTracks(SwitchTab.SUBTITLES, PlaybackTrackKind.SUBTITLE, 1)
}

internal fun favoriteToggleLabel(favorite: Boolean) = if (favorite) "★ 已收藏" else "☆ 收藏"

internal fun selectControlTab(
    sections: Map<SwitchTab, List<SwitchChoice>>,
    currentTab: SwitchTab?,
    favoriteFocused: Boolean,
    preferRoutes: Boolean,
): SwitchTab? = when {
    preferRoutes && SwitchTab.ROUTES in sections -> SwitchTab.ROUTES
    currentTab != null && currentTab in sections && !favoriteFocused -> currentTab
    else -> sections.keys.firstOrNull()
}

/** 右下角快捷切换。只有原生宿主提供轨道快照和选择回调。 */
internal class PlaybackControlsPanel(
    private val activity: Activity,
    private val root: FrameLayout,
    private val ui: ScreenUi,
    private val scope: CoroutineScope,
    private val host: Host,
) {
    interface Host {
        suspend fun playbackRequests(channelId: String): List<PlaybackRequest>
        fun activeUri(): String?
        fun canApply(): Boolean
        fun selectSource(channel: ChannelEntity, target: ManualSourceSelection)
        fun isFavorite(channelId: String): Boolean
        fun toggleFavorite(channel: ChannelEntity): Boolean
        fun reportBadSource()
    }

    interface NativeTracks {
        fun snapshot(): PlaybackDiagnosticSnapshot?
        fun selectTrack(sessionId: Long, kind: PlaybackTrackKind, id: String?): Boolean
    }

    private var channel: ChannelEntity? = null
    private var generation = 0L
    private var loadJob: Job? = null
    private var requests = emptyList<PlaybackRequest>()
    private var sections = emptyMap<SwitchTab, List<SwitchChoice>>()
    private var tab: SwitchTab? = null
    private var favorite: Button? = null
    private var tabs: LinearLayout? = null
    private var options: LinearLayout? = null
    private var report: Button? = null
    private var buttons = emptyList<Button>()
    private var favoriteState = false
    private var routesLoaded = false
    private var userMoved = false
    private var landed = false

    fun showControls(current: ChannelEntity) {
        channel = current
        favoriteState = host.isFavorite(current.id)
        routesLoaded = false
        userMoved = false
        landed = false
        val card = ui.cardPanel(paddingHDp = 18, paddingVDp = 18, radiusDp = 20)
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(activity).apply {
            text = current.name
            setTextColor(ui.muted)
            textSize = 14f
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = ui.dp(8) })
        val toggle = ui.pillRow(
            label = favoriteToggleLabel(favoriteState),
            heightDp = 36,
            radiusDp = 9,
            paddingHDp = 12,
            marginVDp = 0,
            textSp = 14f,
            onFocusChanged = { button, focused -> styleFavorite(button, focused) },
        ) {
            favoriteState = host.toggleFavorite(current)
            favorite?.let { button ->
                button.text = favoriteToggleLabel(favoriteState)
                styleFavorite(button, button.hasFocus())
            }
            userMoved = true
        }.apply { gravity = Gravity.CENTER }
        favorite = toggle
        styleFavorite(toggle, focused = false)
        header.addView(toggle, LinearLayout.LayoutParams(WRAP_CONTENT, ui.dp(36)))
        card.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = ui.dp(12) })
        tabs = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        card.addView(tabs, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = ui.dp(10) })
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        options = rows
        card.addView(ScrollView(activity).apply {
            isFocusable = false
            addView(rows)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        if (BuildConfig.KANTV_DIAGNOSTICS) {
            report = ui.pillRow(
                label = "报错",
                heightDp = 44,
                radiusDp = 10,
                paddingHDp = 14,
                textSp = 16f,
                idleColor = ui.item,
            ) { host.reportBadSource() }.also { card.addView(it) }
        }
        val bounded = object : FrameLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = (resources.displayMetrics.heightPixels * 0.62f).toInt()
                val height = minOf(limit, MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }
        bounded.addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(bounded, ui.floatingLayout(340, Gravity.BOTTOM or Gravity.END))
        buttons = listOfNotNull(toggle, report)
        toggle.requestFocus()
        refreshTrackChoices()
        loadRoutes()
    }

    /** 打开和点选均读当前候选。关闭、重开、后台或连续点选都会作废上次请求。 */
    fun loadRoutes(target: ManualSourceSelection? = null) {
        val current = channel ?: return
        val ticket = ++generation
        loadJob?.cancel()
        loadJob = scope.launch {
            val latest = withContext(Dispatchers.IO) { host.playbackRequests(current.id) }
            if (ticket != generation || !host.canApply()) return@launch
            if (target != null) {
                if (target.resolveIn(latest) != null) {
                    host.selectSource(current, target)
                    return@launch
                }
                Toast.makeText(activity, "线路已更新", Toast.LENGTH_SHORT).show()
            }
            val firstRoutesLoad = !routesLoaded
            routesLoaded = true
            requests = latest
            refreshTrackChoices(routesJustLoaded = firstRoutesLoad)
        }
    }

    fun refreshTrackChoices(routesJustLoaded: Boolean = false) {
        val current = channel ?: return
        val snapshot = (host as? NativeTracks)?.snapshot()?.takeIf { it.channelId == current.id }
        val updated = switchChoices(requests, host.activeUri(), snapshot)
        val preferRoutes = routesJustLoaded && !userMoved && SwitchTab.ROUTES in updated
        val initialLand = routesJustLoaded && !userMoved && !landed && updated.isNotEmpty()
        if (updated == sections && !preferRoutes && !initialLand) return
        sections = updated
        val nextTab = selectControlTab(
            sections = sections,
            currentTab = tab,
            favoriteFocused = favorite?.hasFocus() == true,
            preferRoutes = preferRoutes,
        )
        render(nextTab, forceLand = preferRoutes || initialLand)
    }

    /** 收藏按钮：未聚焦时已收藏走漆金，未收藏走暖象牙；聚焦一律墨色压象牙底。 */
    private fun styleFavorite(button: Button, focused: Boolean) {
        button.setTextColor(
            when {
                focused -> ui.ink
                favoriteState -> ui.accent
                else -> ui.textColor
            },
        )
    }

    private fun render(selected: SwitchTab?, focusOptions: Boolean = false, forceLand: Boolean = false) {
        val toggle = favorite ?: return
        val strip = tabs ?: return
        val rows = options ?: return
        val focus = activity.currentFocus
        val oldIndex = buttons.indexOf(focus)
        tab = selected
        strip.removeAllViews()
        strip.visibility = if (sections.size > 1) View.VISIBLE else View.GONE
        if (sections.size > 1) {
            sections.keys.forEach { key ->
                val active = key == selected
                strip.addView(TextView(activity).apply {
                    text = key.title
                    gravity = Gravity.CENTER
                    textSize = 14f
                    isSingleLine = true
                    setTextColor(if (active) ui.textColor else ui.muted)
                    setTypeface(Typeface.DEFAULT, if (active) Typeface.BOLD else Typeface.NORMAL)
                    background = ui.rounded(if (active) ui.tabActive else ui.tabIdle, 9)
                    isFocusable = false
                    setOnClickListener { render(key, focusOptions = true) }
                }, LinearLayout.LayoutParams(0, ui.dp(38), 1f).apply {
                    setMargins(ui.dp(3), 0, ui.dp(3), 0)
                })
            }
        }
        rows.removeAllViews()
        val choices = sections[selected].orEmpty()
        val entries = choices.map { choice ->
            ui.pillRow(
                label = ui.choiceLabel(choice.label, focused = false),
                heightDp = 44,
                radiusDp = 10,
                paddingHDp = 14,
                marginVDp = 3,
                textSp = 16f,
                idleColor = ui.item,
                onFocusChanged = { button, focused -> button.text = ui.choiceLabel(choice.label, focused) },
            ) {
                when (choice) {
                    is SwitchChoice.Route -> loadRoutes(choice.target)
                    is SwitchChoice.Track -> {
                        val native = host as NativeTracks
                        if (!native.selectTrack(choice.sessionId, choice.kind, choice.id)) {
                            Toast.makeText(activity, "轨道已更新", Toast.LENGTH_SHORT).show()
                        }
                        refreshTrackChoices()
                    }
                }
            }.also { rows.addView(it) }
        }
        buttons = listOf(toggle) + entries + listOfNotNull(report)
        // 首次打开且用户还没动过焦点：等待线路首次加载完后落到当前选中项（优先线路页），按右键再确认即可换线路。
        val landing = !userMoved && entries.isNotEmpty() && (forceLand || (routesLoaded && !landed))
        if (landing) landed = true
        when {
            focusOptions -> entries.firstOrNull()?.requestFocus()
            landing -> (entries.firstOrNull { it.text.toString().startsWith("✓") } ?: entries.first()).requestFocus()
            focus === toggle || focus === report -> Unit
            else -> (entries.getOrNull(oldIndex - 1) ?: toggle).requestFocus()
        }
    }

    fun handleKey(keyCode: Int): Boolean {
        val toggle = favorite ?: return false
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                userMoved = true
                val offset = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                val index = buttons.indexOf(activity.currentFocus)
                buttons[(index + offset).coerceIn(buttons.indices)].requestFocus()
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                userMoved = true
                if (sections.size > 1) {
                    val keys = sections.keys.toList()
                    val offset = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                    render(keys[(keys.indexOf(tab) + offset).mod(keys.size)], focusOptions = true)
                } else if (toggle.hasFocus()) {
                    toggle.performClick()
                } else {
                    toggle.requestFocus()
                }
            }
            else -> return false
        }
        return true
    }

    fun cancelPending() {
        generation++
        loadJob?.cancel()
        loadJob = null
    }

    fun onHidden() {
        cancelPending()
        channel = null
        requests = emptyList()
        sections = emptyMap()
        tab = null
        favorite = null
        tabs = null
        options = null
        report = null
        buttons = emptyList()
        favoriteState = false
        routesLoaded = false
        userMoved = false
        landed = false
    }
}
