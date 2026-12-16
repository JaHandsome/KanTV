package com.kantv.app.ui

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.kantv.app.catalog.ChannelAliasTable
import com.kantv.app.catalog.ChannelDirectory
import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.catalog.ChannelSearchEngine
import com.kantv.app.catalog.ChannelSearchHit
import com.kantv.app.catalog.ChannelSearchItem
import com.kantv.app.catalog.ChannelSearchPreset
import com.kantv.app.catalog.HubRouteRegistry
import com.kantv.app.catalog.SearchMatchReason
import com.kantv.app.epg.EpgChannelRef
import com.kantv.app.epg.EpgGuide
import com.kantv.app.epg.toEpgChannelRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ===== 纯逻辑（无 View 依赖，可在 JVM 单测） =====

/** 输入预览为空时的提示。 */
internal const val SEARCH_INPUT_HINT = "点选首字母、数字或下方标签"

/** 空结果态文案。 */
internal const val SEARCH_EMPTY_TEXT =
    "没有找到匹配的频道或正在播出的节目\n试试频道首字母（如 FC 找翡翠台、HN 找湖南卫视）或切换上方标签"

/** 结果区操作提示。 */
internal const val SEARCH_RESULT_HINT = "确认立即观看 · 右键选来源与节目单 · 左键回键盘"

/** 6×6 页内键盘：26 个字母 + 10 个数字，按行优先排列。 */
internal fun searchKeys(): List<Char> = ('A'..'Z').toList() + ('0'..'9').toList()

// 左栏紧凑排版预算（1080p TV = 540dp 高，外层上下 padding 20dp）。
internal const val SEARCH_HEADER_DP = 64
internal const val SEARCH_HEADER_GAP_DP = 8
internal const val SEARCH_CAPSULE_DP = 40
internal const val SEARCH_CAPSULE_GAP_DP = 8
internal const val SEARCH_KEY_ROW_DP = 48
internal const val SEARCH_KEY_GAP_DP = 4
internal const val SEARCH_ACTION_DP = 42
internal const val SEARCH_ACTION_GAP_DP = 8
internal const val SEARCH_LEFT_COLUMN_MAX_DP = 485

/** 左栏总高度（dp）。必须 <= [SEARCH_LEFT_COLUMN_MAX_DP]，否则 1080p 电视会把数字行与操作栏裁出屏幕。 */
internal fun searchLeftColumnHeightDp(): Int =
    SEARCH_HEADER_DP + SEARCH_HEADER_GAP_DP +
        SEARCH_CAPSULE_DP + SEARCH_CAPSULE_GAP_DP +
        6 * (SEARCH_KEY_ROW_DP + SEARCH_KEY_GAP_DP) +
        SEARCH_ACTION_DP + SEARCH_ACTION_GAP_DP

/** 结果行右键口径：只有 repeatCount == 0 的短按打开操作菜单，长按重复不重复弹出。 */
internal fun searchResultRightOpensActions(repeatCount: Int): Boolean = repeatCount == 0

/** 返回键口径：系统输入可见时第一次返回只退出系统输入，不关面板。 */
internal fun searchBackExitsSystemInput(systemInputVisible: Boolean): Boolean = systemInputVisible

/** 搜索初始焦点目标：恢复节目单返回的结果优先，否则直接落到屏上键盘首键（避免停在已选中的"全部"胶囊）。 */
internal enum class SearchInitialFocusTarget { RESTORED_RESULT, KEYBOARD_FIRST, PRESET_FIRST }

internal fun searchInitialFocusTarget(
    hasRestoredResult: Boolean,
    hasKeyboardKeys: Boolean,
): SearchInitialFocusTarget = when {
    hasRestoredResult -> SearchInitialFocusTarget.RESTORED_RESULT
    hasKeyboardKeys -> SearchInitialFocusTarget.KEYBOARD_FIRST
    else -> SearchInitialFocusTarget.PRESET_FIRST
}

/** 快捷筛选胶囊向上焦点目标：系统输入框可见时可按上键返回输入框，隐藏时停在自身避免逃逸。 */
internal fun presetNextFocusUpId(
    presetButtonId: Int,
    systemInputId: Int?,
    systemInputVisible: Boolean,
): Int = if (systemInputVisible && systemInputId != null) systemInputId else presetButtonId

/** 结果行两行文案：第一行粗体主信息，第二行 80% 次要信息；badge 段单独上色。 */
internal data class SearchRowText(
    val firstLine: String,
    val secondLine: String,
    val highlight: Boolean,
    val badgeStart: Int = -1,
    val badgeEnd: Int = -1,
)

/** 结果行三段文字颜色（获焦蓝底上必须用深色，否则浅黄/浅灰看不清）。 */
internal data class SearchRowColors(val title: Int, val badge: Int, val secondary: Int)

internal fun searchRowColors(focused: Boolean, highlight: Boolean): SearchRowColors = if (focused) {
    SearchRowColors(title = 0xFF000000.toInt(), badge = 0xFF0B1926.toInt(), secondary = 0xFF0B1926.toInt())
} else {
    SearchRowColors(
        title = 0xFFF5F7FA.toInt(),
        badge = 0xFFFFD166.toInt(),
        secondary = if (highlight) 0xFFFFD166.toInt() else 0xFFB6BEC9.toInt(),
    )
}

/**
 * 结果行文案组装（纯文本，无 View 依赖）：
 * 第一行 = 正在观看前缀 + 频道名 + 画质徽章 + 分类；
 * 第二行 = 命中的当前节目（高亮）→ 正在播出的节目 → 暂无节目单。
 */
internal fun searchResultRowText(hit: ChannelSearchHit, active: Boolean): SearchRowText {
    val item = hit.item
    val prefix = if (active) "正在观看  " else ""
    val badge = item.qualityBadge?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
    val first = prefix + item.channel.name + badge + " · " + item.category
    val matched = hit.matchedProgramme?.takeIf { it.isNotBlank() }
    val second = when {
        hit.reason == SearchMatchReason.PROGRAMME && matched != null -> "正在播：$matched"
        !item.currentProgramme.isNullOrBlank() -> "正在播：${item.currentProgramme}"
        else -> "暂无节目单"
    }
    val badgeStart = if (badge.isEmpty()) -1 else prefix.length + item.channel.name.length
    return SearchRowText(
        firstLine = first,
        secondLine = second,
        highlight = hit.reason == SearchMatchReason.PROGRAMME && matched != null,
        badgeStart = badgeStart,
        badgeEnd = if (badgeStart < 0) -1 else badgeStart + badge.length,
    )
}

/** 结果区顶部状态文案。 */
internal fun searchStatusText(query: String, preset: ChannelSearchPreset, count: Int): String =
    if (query.isBlank() && preset != ChannelSearchPreset.ALL) "${preset.label} · 共 $count 个频道"
    else "找到 $count 个频道"

/** 服务端下发别名按 channelId 反向聚合（客户端不持有第二份别名表）。 */
internal fun aliasesByChannelId(table: ChannelAliasTable): Map<String, List<String>> =
    table.aliases.groupBy({ it.channelId }, { it.name }).mapValues { entry -> entry.value.distinct() }

/** 与播放选线共用能力过滤和排序，只显示首条可播线路的画质。 */
internal fun HubRouteRegistry.hubBadgeLabel(channelId: String): String? =
    plansForInternal(channelId).firstOrNull()?.media?.badgeLabel()

/**
 * 电视端零输入法极速搜索面板（主界面与官网播放页共用同一份）。
 *
 * 面向无实体数字键的极简遥控器：只有上下左右 + 确认 + 返回 + 菜单，
 * **绝不自动弹出系统软键盘**；只有用户显式点"系统键盘"才在预览栏原位切出手打入口。
 */
class ChannelSearchPanel(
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
        fun showChannelActions(channel: ChannelEntity)
        fun dismissSearch()
        suspend fun loadEpg(refs: List<EpgChannelRef>): EpgGuide

        /** 当前已应用订阅中该频道主线的画质徽章（无则 null）。 */
        fun qualityBadge(channelId: String): String?

        /** 服务端下发的别名表（ChannelAliasCache.current()）。 */
        fun aliasTable(): ChannelAliasTable

        /** 内部频道 ID → 服务端 channel_id（别名表按服务端 ID 归集）。 */
        fun serverChannelId(channelId: String): String?
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var generation = 0L
    private var metadataJob: Job? = null
    private var query = ""
    private var preset = ChannelSearchPreset.ALL
    private var items: List<ChannelSearchItem> = emptyList()
    private var hits: List<ChannelSearchHit> = emptyList()
    private var guide: EpgGuide? = null
    private var aliasByServerId: Map<String, List<String>> = emptyMap()
    private var badgeByChannelId: Map<String, String> = emptyMap()
    private var serverIdByChannelId: Map<String, String> = emptyMap()

    private var container: View? = null
    private var previewText: TextView? = null
    private var statusText: TextView? = null
    private var resultScroll: ScrollView? = null
    private var resultColumn: LinearLayout? = null
    private var emptyView: TextView? = null
    private var systemInput: EditText? = null
    private var presetButtons = emptyList<Button>()
    private var keyButtons = emptyList<Button>()
    private var actionButtons = emptyList<Button>()
    private var resultButtons = emptyList<Button>()
    private var lastKeyboardKey: View? = null

    val isShowing: Boolean get() = container?.isAttachedToWindow == true

    /** 从节目单返回时沿用原搜索条件和结果元数据，重新打开搜索时清空。 */
    fun show(restoreChannelId: String? = null) {
        hide()
        val opened = ++generation
        if (restoreChannelId == null) {
            query = ""
            preset = ChannelSearchPreset.ALL
            guide = null
            aliasByServerId = emptyMap()
            badgeByChannelId = emptyMap()
            serverIdByChannelId = emptyMap()
        }
        build()
        rebuildItems()
        renderResults(resetScroll = true)
        container?.post {
            if (opened != generation) return@post
            val result = restoreChannelId?.let { id -> resultButtonFor(id) }
            val target = when (searchInitialFocusTarget(result != null, keyButtons.isNotEmpty())) {
                SearchInitialFocusTarget.RESTORED_RESULT -> result
                SearchInitialFocusTarget.KEYBOARD_FIRST -> keyButtons.firstOrNull().also { lastKeyboardKey = it }
                SearchInitialFocusTarget.PRESET_FIRST -> presetButtons.firstOrNull()
            }
            target?.requestFocus()
        }
        loadMetadataAndEpg(opened)
    }

    /** 关闭面板：收起软键盘、作废未完成的 EPG 填充并移除视图。 */
    fun hide() {
        generation++
        metadataJob?.cancel()
        metadataJob = null
        hideSystemKeyboard()
        container?.let { if (it.parent === root) root.removeView(it) }
        container = null
        presetButtons = emptyList()
        keyButtons = emptyList()
        actionButtons = emptyList()
        resultButtons = emptyList()
        lastKeyboardKey = null
        previewText = null
        statusText = null
        resultScroll = null
        resultColumn = null
        emptyView = null
        systemInput = null
    }

    fun release() = scope.cancel()

    /**
     * 面板键处理。返回 true = 已消费；false = 交回宿主走系统默认焦点遍历/点击。
     * 搜索面板显示期间宿主应先调用本方法。
     */
    internal fun handleKey(event: KeyEvent, gate: TvDirectionalKeyGate): Boolean {
        if (!isShowing || event.action != KeyEvent.ACTION_DOWN) return false
        val focusedResult = activity.currentFocus?.takeIf { resultButtons.contains(it) }
        val repeat = gate.effectiveRepeat(event.keyCode, event.repeatCount) ?: return true
        return when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (searchBackExitsSystemInput(systemInputVisible())) hideSystemInput() else host.dismissSearch()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (focusedResult != null) {
                (lastKeyboardKey ?: keyButtons.firstOrNull())?.requestFocus()
                true
            } else {
                false
            }
            // 短按右键 = 打开操作菜单（看这个频道 / 查看节目单 / 选择播放来源）；长按重复不重复弹出。
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (focusedResult != null) {
                if (searchResultRightOpensActions(repeat)) {
                    (focusedResult.tag as? ChannelSearchHit)?.let { host.showChannelActions(it.item.channel) }
                }
                true
            } else {
                false
            }
            else -> false
        }
    }

    // ===== 视图 =====

    private fun build() {
        val overlay = FrameLayout(activity).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            setBackgroundColor(0xE6101216.toInt())
            setPadding(ui.dp(40), ui.dp(20), ui.dp(40), ui.dp(20))
        }
        val columns = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        columns.addView(buildInputColumn(), LinearLayout.LayoutParams(0, matchSize, 0.45f))
        columns.addView(buildResultColumn(), LinearLayout.LayoutParams(0, matchSize, 0.55f).apply { leftMargin = ui.dp(28) })
        overlay.addView(columns, FrameLayout.LayoutParams(matchSize, matchSize))
        root.addView(overlay, FrameLayout.LayoutParams(matchSize, matchSize))
        container = overlay
    }

    private fun buildInputColumn(): LinearLayout {
        val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        // 标题与预览栏合并成一行，系统输入框与预览文字在同一位置互斥显示（不增加高度）。
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(activity).apply {
                text = "搜索频道"
                textSize = 26f
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(0xFFF5F7FA.toInt())
                setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(wrapSize, ui.dp(SEARCH_HEADER_DP)).apply { rightMargin = ui.dp(14) },
        )
        val slot = FrameLayout(activity)
        previewText = TextView(activity).apply {
            textSize = 26f
            setTextColor(0xFFF5F7FA.toInt())
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(18), 0, ui.dp(18), 0)
            background = ui.rounded(0x99252B34.toInt(), 12)
        }
        slot.addView(previewText, FrameLayout.LayoutParams(matchSize, matchSize))
        systemInput = EditText(activity).apply {
            id = View.generateViewId()
            hint = "手打中文频道名"
            setTextColor(0xFFF5F7FA.toInt())
            setHintTextColor(0xFF9EA6B2.toInt())
            textSize = 24f
            isSingleLine = true
            visibility = View.GONE
            setPadding(ui.dp(18), 0, ui.dp(18), 0)
            background = ui.rounded(0x99252B34.toInt(), 12)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val value = s?.toString().orEmpty()
                    if (value != query) {
                        query = value
                        renderResults(resetScroll = true)
                    }
                }
            })
        }
        slot.addView(systemInput, FrameLayout.LayoutParams(matchSize, matchSize))
        header.addView(slot, LinearLayout.LayoutParams(0, ui.dp(SEARCH_HEADER_DP), 1f))
        column.addView(header, LinearLayout.LayoutParams(matchSize, ui.dp(SEARCH_HEADER_DP)).apply { bottomMargin = ui.dp(SEARCH_HEADER_GAP_DP) })

        val capsuleRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        presetButtons = ChannelSearchPreset.entries.mapIndexed { index, entry ->
            capsule(entry.label) {
                preset = entry
                applyPresetState()
                renderResults(resetScroll = true)
            }.also { button ->
                button.id = View.generateViewId()
                capsuleRow.addView(button, LinearLayout.LayoutParams(0, ui.dp(SEARCH_CAPSULE_DP), 1f).apply {
                    leftMargin = if (index == 0) 0 else ui.dp(6)
                })
            }
        }
        column.addView(capsuleRow, LinearLayout.LayoutParams(matchSize, ui.dp(SEARCH_CAPSULE_DP)).apply {
            bottomMargin = ui.dp(SEARCH_CAPSULE_GAP_DP)
        })
        applyPresetState()

        val keys = searchKeys()
        val created = mutableListOf<Button>()
        List(6) { row -> keys.drop(row * 6).take(6) }.forEach { rowKeys ->
            val rowView = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            rowKeys.forEachIndexed { columnIndex, key ->
                val button = keyButton(key.toString(), onFocused = { view -> lastKeyboardKey = view }) { appendQuery(key) }
                button.id = View.generateViewId()
                created += button
                rowView.addView(button, LinearLayout.LayoutParams(0, matchSize, 1f).apply {
                    leftMargin = if (columnIndex == 0) 0 else ui.dp(6)
                })
            }
            column.addView(rowView, LinearLayout.LayoutParams(matchSize, ui.dp(SEARCH_KEY_ROW_DP)).apply {
                bottomMargin = ui.dp(SEARCH_KEY_GAP_DP)
            })
        }
        keyButtons = created

        val actionRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        actionButtons = listOf(
            keyButton("退格", onFocused = { view -> lastKeyboardKey = view }) { appendQuery(null) },
            keyButton("清空", onFocused = { view -> lastKeyboardKey = view }) { clearQuery() },
            keyButton("系统键盘", onFocused = { view -> lastKeyboardKey = view }) { toggleSystemInput() },
        ).onEach { it.id = View.generateViewId() }
        actionButtons.forEachIndexed { index, button ->
            actionRow.addView(button, LinearLayout.LayoutParams(0, matchSize, 1f).apply {
                leftMargin = if (index == 0) 0 else ui.dp(6)
            })
        }
        column.addView(actionRow, LinearLayout.LayoutParams(matchSize, ui.dp(SEARCH_ACTION_DP)).apply {
            bottomMargin = ui.dp(SEARCH_ACTION_GAP_DP)
        })

        linkFocusTopology()
        renderPreview()
        return column
    }

    private fun buildResultColumn(): LinearLayout {
        val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        statusText = TextView(activity).apply {
            textSize = 26f
            setTextColor(0xFFF5F7FA.toInt())
            setTypeface(typeface, Typeface.BOLD)
        }
        column.addView(statusText)
        column.addView(ui.body(SEARCH_RESULT_HINT).apply { textSize = 18f })
        val scroll = ScrollView(activity)
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(rows)
        resultScroll = scroll
        resultColumn = rows
        emptyView = TextView(activity).apply {
            text = SEARCH_EMPTY_TEXT
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(0xFFD5DAE1.toInt())
            setPadding(ui.dp(16), ui.dp(60), ui.dp(16), ui.dp(16))
            visibility = View.GONE
        }
        column.addView(emptyView)
        column.addView(scroll, LinearLayout.LayoutParams(matchSize, 0, 1f))
        return column
    }

    /** 五向键焦点拓扑：胶囊行循环、网格显式绑定、最右列/最右胶囊/最右操作键跳结果首项。 */
    private fun linkFocusTopology() {
        val keys = keyButtons
        val presets = presetButtons
        val actions = actionButtons
        presets.forEachIndexed { index, button ->
            button.nextFocusRightId = presets[(index + 1) % presets.size].id
            button.nextFocusLeftId = presets[(index - 1 + presets.size) % presets.size].id
            button.nextFocusUpId = presetNextFocusUpId(button.id, systemInput?.id, systemInputVisible())
            button.nextFocusDownId = keys.getOrNull(index)?.id ?: keys.first().id
        }
        systemInput?.let { input ->
            input.nextFocusDownId = presets.firstOrNull()?.id ?: input.id
            input.nextFocusUpId = input.id
            input.nextFocusLeftId = input.id
        }
        keys.forEachIndexed { index, button ->
            val row = index / 6
            val columnIndex = index % 6
            button.nextFocusUpId = when {
                row == 0 -> presets.getOrNull(columnIndex)?.id ?: presets.first().id
                else -> keys[index - 6].id
            }
            button.nextFocusDownId = when {
                row == 5 -> actions.getOrNull(columnIndex / 2)?.id ?: actions.first().id
                else -> keys[index + 6].id
            }
            button.nextFocusLeftId = if (columnIndex == 0) button.id else keys[index - 1].id
            button.nextFocusRightId = if (columnIndex == 5) button.id else keys[index + 1].id
        }
        actions.forEachIndexed { index, button ->
            button.nextFocusUpId = keys.getOrNull(30 + index * 2)?.id ?: keys.last().id
            button.nextFocusDownId = button.id
            button.nextFocusLeftId = if (index == 0) button.id else actions[index - 1].id
            button.nextFocusRightId = if (index == actions.lastIndex) button.id else actions[index + 1].id
        }
    }

    /** 快捷筛选胶囊：获焦蓝底黑字 / 未获焦已选中深蓝描边 / 未获焦未选中灰底。 */
    private fun capsule(label: String, action: () -> Unit): Button = Button(activity).apply {
        text = label
        textSize = 19f
        isAllCaps = false
        gravity = Gravity.CENTER
        includeFontPadding = false
        setPadding(0, 0, 0, 0)
        setOnClickListener { action() }
        setOnFocusChangeListener { view, focused ->
            view.animate().scaleX(if (focused) 1.04f else 1f).scaleY(if (focused) 1.04f else 1f).setDuration(90).start()
            applyPresetState()
        }
    }

    /** 页内键盘/操作键：单一焦点监听同时负责样式、缩放与 [onFocused] 回调（不互相覆盖）。 */
    private fun keyButton(label: String, onFocused: ((View) -> Unit)? = null, action: () -> Unit): Button =
        Button(activity).apply {
            text = label
            textSize = if (label.length == 1) 24f else 18f
            isAllCaps = false
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(0xFFF5F7FA.toInt())
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), ui.rounded(0xFF54B7F8.toInt(), 10))
                addState(intArrayOf(), ui.rounded(0x99252B34.toInt(), 10))
            }
            setOnClickListener { action() }
            setOnFocusChangeListener { view, focused ->
                (view as Button).setTextColor(if (focused) 0xFF000000.toInt() else 0xFFF5F7FA.toInt())
                view.animate().scaleX(if (focused) 1.05f else 1f).scaleY(if (focused) 1.05f else 1f).setDuration(90).start()
                if (focused) onFocused?.invoke(view)
            }
        }

    private fun applyPresetState() {
        presetButtons.forEachIndexed { index, button ->
            val selected = ChannelSearchPreset.entries.getOrNull(index) == preset
            val focused = button.isFocused
            button.background = when {
                focused -> ui.rounded(0xFF54B7F8.toInt(), 20)
                selected -> ui.rounded(0xFF2F5F86.toInt(), 20).apply { setStroke(ui.dp(3), 0xFF54B7F8.toInt()) }
                else -> ui.rounded(0x99252B34.toInt(), 20)
            }
            button.setTextColor(
                when {
                    focused -> 0xFF000000.toInt()
                    selected -> 0xFFFFFFFF.toInt()
                    else -> 0xFFD5DAE1.toInt()
                },
            )
        }
    }

    // ===== 输入与结果 =====

    private fun appendQuery(key: Char?) {
        query = if (key == null) query.dropLast(1) else (query + key).take(MAX_QUERY)
        systemInput?.let { if (it.text.toString() != query) it.setText(query) }
        renderResults(resetScroll = true)
    }

    private fun clearQuery() {
        query = ""
        systemInput?.setText("")
        renderResults(resetScroll = true)
    }

    private fun systemInputVisible(): Boolean = systemInput?.visibility == View.VISIBLE

    private fun toggleSystemInput() {
        if (systemInputVisible()) hideSystemInput() else showSystemInput()
    }

    private fun updatePresetUpFocus(visible: Boolean) {
        val inputId = systemInput?.id
        presetButtons.forEach { button ->
            button.nextFocusUpId = presetNextFocusUpId(button.id, inputId, visible)
        }
    }

    private fun showSystemInput() {
        val input = systemInput ?: return
        previewText?.visibility = View.GONE
        input.visibility = View.VISIBLE
        updatePresetUpFocus(visible = true)
        if (input.text.toString() != query) input.setText(query)
        input.setSelection(input.text?.length ?: 0)
        input.requestFocus()
        val manager = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        manager?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    /** 收起系统输入：恢复预览栏、收起软键盘、把焦点还给屏上键盘。 */
    private fun hideSystemInput() {
        val input = systemInput ?: return
        if (input.visibility != View.VISIBLE) return
        input.clearFocus()
        input.visibility = View.GONE
        updatePresetUpFocus(visible = false)
        previewText?.visibility = View.VISIBLE
        hideSystemKeyboard()
        (lastKeyboardKey ?: keyButtons.firstOrNull())?.requestFocus()
    }

    private fun hideSystemKeyboard() {
        val token = systemInput?.windowToken ?: return
        val manager = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        manager?.hideSoftInputFromWindow(token, 0)
    }

    private fun renderPreview() {
        previewText?.text = query.ifBlank { SEARCH_INPUT_HINT }
        previewText?.setTextColor(if (query.isBlank()) 0xFF9EA6B2.toInt() else 0xFFF5F7FA.toInt())
    }

    private fun rebuildItems() {
        val now = System.currentTimeMillis()
        val schedules = guide?.schedules
        items = host.channels().map { channel ->
            ChannelSearchItem(
                channel = channel,
                category = ChannelDirectory.category(channel),
                qualityBadge = badgeByChannelId[channel.id],
                currentProgramme = schedules?.get(channel.id)?.window(now)?.current?.title,
                aliases = serverIdByChannelId[channel.id]?.let { aliasByServerId[it] }.orEmpty(),
            )
        }
    }

    private fun renderResults(resetScroll: Boolean = false) {
        renderPreview()
        hits = ChannelSearchEngine.search(items, query, preset)
        statusText?.text = searchStatusText(query, preset, hits.size)
        val rows = resultColumn ?: return
        val focusedChannelId = if (resetScroll) null else (activity.currentFocus?.tag as? ChannelSearchHit)?.item?.channel?.id
        // 别名和节目单可能在操作菜单打开后到达。按频道复用按钮，保留菜单的回焦目标。
        val previous = resultButtons.associateByTo(mutableMapOf()) { (it.tag as ChannelSearchHit).item.channel.id }
        rows.removeAllViews()
        if (resetScroll) resultScroll?.scrollTo(0, 0)
        val current = host.currentChannel()
        resultButtons = hits.map { hit ->
            val row = searchResultRowText(hit, hit.item.channel.id == current?.id)
            resultButton(previous.remove(hit.item.channel.id), row) { host.play(hit.item.channel) }.apply {
                tag = hit
            }.also { button -> rows.addView(button) }
        }
        // 结果行上下键显式绑定：首行/末行不会逃逸回左侧键盘。
        resultButtons.forEachIndexed { index, button ->
            button.nextFocusUpId = resultButtons.getOrNull(index - 1)?.id ?: button.id
            button.nextFocusDownId = resultButtons.getOrNull(index + 1)?.id ?: button.id
            button.nextFocusLeftId = (lastKeyboardKey ?: keyButtons.firstOrNull())?.id ?: button.id
            button.nextFocusRightId = button.id
        }
        val empty = hits.isEmpty()
        emptyView?.visibility = if (empty) View.VISIBLE else View.GONE
        resultScroll?.visibility = if (empty) View.GONE else View.VISIBLE
        // 最右列按键 / 最后一个胶囊 / 最后一个操作键：按右键直达首条结果（无结果时留在原位或循环）。
        val firstResult = resultButtons.firstOrNull()
        keyButtons.forEachIndexed { index, button ->
            if (index % 6 == 5) button.nextFocusRightId = firstResult?.id ?: button.id
        }
        presetButtons.lastOrNull()?.let { it.nextFocusRightId = firstResult?.id ?: presetButtons.first().id }
        actionButtons.lastOrNull()?.let { it.nextFocusRightId = firstResult?.id ?: it.id }
        systemInput?.let { it.nextFocusRightId = firstResult?.id ?: it.id }
        focusedChannelId?.let { resultButtonFor(it)?.requestFocus() }
    }

    fun focusResult(channelId: String) {
        resultButtonFor(channelId)?.requestFocus()
    }

    private fun resultButtonFor(channelId: String): Button? =
        resultButtons.firstOrNull { (it.tag as ChannelSearchHit).item.channel.id == channelId }

    private fun resultButton(previous: Button?, row: SearchRowText, action: () -> Unit): Button {
        val button = previous ?: newResultButton()
        button.text = rowText(row, focused = false)
        button.setOnClickListener { action() }
        button.setOnFocusChangeListener { view, focused ->
            button.text = rowText(row, focused)
            button.setTextColor(searchRowColors(focused, row.highlight).title)
            view.animate().scaleX(if (focused) 1.015f else 1f).scaleY(if (focused) 1.015f else 1f).setDuration(90).start()
        }
        return button
    }

    private fun newResultButton() = Button(activity).apply {
        id = View.generateViewId()
        textSize = 22f
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        maxLines = 2
        includeFontPadding = false
        ellipsize = android.text.TextUtils.TruncateAt.END
        setLineSpacing(ui.dp(3).toFloat(), 1f)
        setPadding(ui.dp(22), 0, ui.dp(22), 0)
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), ui.rounded(0xFF54B7F8.toInt(), 12))
            addState(intArrayOf(), ui.rounded(0x99252B34.toInt(), 12))
        }
        layoutParams = LinearLayout.LayoutParams(matchSize, ui.dp(92)).apply { setMargins(0, ui.dp(5), 0, ui.dp(5)) }
    }

    private fun rowText(row: SearchRowText, focused: Boolean): CharSequence {
        if (row.secondLine.isBlank()) return row.firstLine
        val colors = searchRowColors(focused, row.highlight)
        val text = SpannableString("${row.firstLine}\n${row.secondLine}")
        val firstLength = row.firstLine.length
        text.setSpan(StyleSpan(Typeface.BOLD), 0, firstLength, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(RelativeSizeSpan(1.08f), 0, firstLength, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(ForegroundColorSpan(colors.title), 0, firstLength, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (row.badgeStart in 0 until row.badgeEnd && row.badgeEnd <= firstLength) {
            text.setSpan(ForegroundColorSpan(colors.badge), row.badgeStart, row.badgeEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        text.setSpan(RelativeSizeSpan(0.80f), firstLength + 1, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(
            ForegroundColorSpan(colors.secondary),
            firstLength + 1,
            text.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return text
    }

    private fun loadMetadataAndEpg(opened: Long) {
        metadataJob = scope.launch {
            val channels = host.channels()
            val (aliases, badges, serverIds) = withContext(Dispatchers.IO) {
                val aliases = aliasesByChannelId(host.aliasTable())
                val badges = HashMap<String, String>(channels.size)
                val serverIds = HashMap<String, String>(channels.size)
                channels.forEach { channel ->
                    ensureActive()
                    host.qualityBadge(channel.id)?.let { badges[channel.id] = it }
                    host.serverChannelId(channel.id)?.let { serverIds[channel.id] = it }
                }
                Triple(aliases, badges, serverIds)
            }
            if (opened != generation || container?.isAttachedToWindow != true) return@launch
            aliasByServerId = aliases
            badgeByChannelId = badges
            serverIdByChannelId = serverIds
            rebuildItems()
            renderResults()
            val loaded = host.loadEpg(channels.map { it.toEpgChannelRef() })
            if (opened != generation || container?.isAttachedToWindow != true) return@launch
            guide = loaded
            rebuildItems()
            renderResults()
        }
    }

    private companion object {
        const val matchSize = ViewGroup.LayoutParams.MATCH_PARENT
        const val wrapSize = ViewGroup.LayoutParams.WRAP_CONTENT
        const val MAX_QUERY = 12
    }
}
