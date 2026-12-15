package com.kantv.app.ui

import android.app.Activity
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.setPadding
import com.kantv.app.BuildConfig
import com.kantv.app.R
import com.kantv.app.catalog.HubConfig
import com.kantv.app.catalog.HubEndpointPolicy
import com.kantv.app.catalog.OfficialWebsiteCatalog
import com.kantv.app.catalog.PlaylistSubscriptionEntity
import com.kantv.app.diagnostics.DiagnosticSettingsActivity
import com.kantv.app.playback.SupportedWebLivePage
import com.kantv.app.update.LanUpdateStatusStore

class SettingsOverlayPanel(
    private val activity: Activity,
    private val root: FrameLayout,
    private val ui: ScreenUi,
    private val host: Host,
) {
    enum class Page { MENU, SETTINGS, OFFICIAL_SITES, OFFICIAL_CHANNELS, SUBSCRIPTIONS }

    interface Host {
        val hasActiveChannel: Boolean
        val importing: Boolean
        val defaultPlaylistMode: String?
        fun open(page: Page)
        fun resumeTelevision()
        fun showCurrentChannelList()
        fun showSearch()
        fun showStatus(text: String)
        fun importFromUrl(url: String)
        fun chooseFile()
        fun addOfficialChannels(pages: List<SupportedWebLivePage>)
        fun installUpdate(onProgress: (String) -> Unit)
        fun requestRefresh()
    }

    private var subscriptions = emptyList<PlaylistSubscriptionEntity>()
    private var subscriptionSummary: TextView? = null

    fun updateSubscriptions(updated: List<PlaylistSubscriptionEntity>) {
        subscriptions = updated
        subscriptionSummary?.text = subscriptionStatusText(updated, host.defaultPlaylistMode)
    }

    fun onHidden() {
        subscriptionSummary = null
    }

    fun showMenu() {
        host.open(Page.MENU)
        val panel = ui.pagePanel(Gravity.CENTER_HORIZONTAL)
        panel.addView(ui.title(activity.getString(R.string.app_name)))
        panel.addView(ui.tvButton("继续看电视") { host.resumeTelevision() })
        panel.addView(ui.tvButton("频道与节目表") { host.showCurrentChannelList() })
        panel.addView(ui.tvButton("搜索频道") { host.showSearch() })
        panel.addView(ui.tvButton("设置") { showSettings() })
        panel.addView(ui.tvButton("退出看电视") { activity.finish() })
        root.addView(panel, match())
        panel.post { panel.getChildAt(if (!host.hasActiveChannel) 2 else 1)?.requestFocus() }
    }

    fun showSettings(message: String? = null) {
        host.open(Page.SETTINGS)
        val panel = ui.pagePanel()
        panel.addView(ui.title("设置"))
        panel.addView(ui.body(message ?: "可直接选择官网频道，无需 M3U 或频道枢纽。也可添加 M3U 订阅、官网地址与本地清单。\nM3U 订阅每小时更新，本地文件保持导入时的内容。"))
        val official = ui.tvButton("选择官网频道（央视频 / 广东荔枝网 / 第一财经）") { showOfficialSites() }
        official.id = View.generateViewId()
        panel.addView(official)
        val input = EditText(activity).apply {
            id = View.generateViewId()
            hint = "输入 M3U 或已支持的直播网页地址"
            setTextColor(WHITE)
            setHintTextColor(0xFF9EA6B2.toInt())
            textSize = 20f
            isSingleLine = true
            setText(BuildConfig.DEV_PLAYLIST_URL)
            background = ui.rounded(0x99252B34.toInt(), 12)
            setPadding(ui.dp(20))
        }
        panel.addView(input, LinearLayout.LayoutParams(matchSize, ui.dp(72)).apply { setMargins(0, ui.dp(12), 0, ui.dp(16)) })
        val addAddress = ui.tvButton("添加订阅 / 官网地址") {
            val value = input.text.toString().trim()
            if (value.isNotEmpty()) host.importFromUrl(value) else host.showStatus("请输入播放源或直播网页地址")
        }
        addAddress.id = View.generateViewId()
        official.nextFocusDownId = input.id
        input.nextFocusUpId = official.id
        input.nextFocusDownId = addAddress.id
        addAddress.nextFocusUpId = input.id
        panel.addView(addAddress)
        panel.addView(ui.tvButton("从文件导入") { host.chooseFile() })
        panel.addView(ui.tvButton("订阅更新（每小时）") { showSubscriptions() })
        val updateStatus = ui.body("应用更新：${LanUpdateStatusStore.text(activity)}")
        panel.addView(updateStatus)
        panel.addView(ui.body("版本：${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）"))
        val hubBase = HubConfig.read(activity).endpoint.trimEnd('/')
        panel.addView(ui.body(if (HubEndpointPolicy.validEndpoint(hubBase)) {
            "已配置频道枢纽（自动更新）\n通用订阅：$hubBase/live.m3u（标准 M3U，可填入其他播放器）\n枢纽增强：$hubBase（多线路自动切换；配有回流凭据时回传播放结果）"
        } else {
            "未配置频道枢纽。内置官网频道可直接使用，也可在上方添加自己的 M3U 订阅或从文件导入。"
        }))
        panel.addView(ui.tvButton("检查并安装更新") {
            host.installUpdate { text -> updateStatus.text = text }
        })
        if (BuildConfig.KANTV_DIAGNOSTICS) {
            panel.addView(ui.tvButton("诊断状态") {
                activity.startActivity(Intent(activity, DiagnosticSettingsActivity::class.java))
            })
            panel.addView(ui.body("播放诊断只显示格式和运行状态，不显示播放地址、请求头或凭据。"))
        }
        root.addView(ScrollView(activity).apply { addView(panel) }, match())
        panel.post { official.requestFocus() }
    }

    fun showOfficialSites() {
        if (host.importing) return
        host.open(Page.OFFICIAL_SITES)
        val panel = ui.pagePanel()
        panel.addView(ui.title("选择官网来源"))
        panel.addView(ui.body("以下是应用已适配的频道目录，并非官网全站实时扫描。\n可多选或全选添加，无需私有清单；实际播放取决于官网服务、网络与设备条件。"))
        OfficialWebsiteCatalog.sites.forEach { site ->
            panel.addView(ui.tvButton("${site.name} · ${site.pages.size} 个已适配频道") { showOfficialChannels(site) })
        }
        panel.addView(ui.tvButton("返回设置") { showSettings() })
        root.addView(ScrollView(activity).apply { addView(panel) }, match())
        panel.post { panel.getChildAt(2)?.requestFocus() }
    }

    fun showOfficialChannels(site: OfficialWebsiteCatalog.Site) {
        if (host.importing) return
        host.open(Page.OFFICIAL_CHANNELS)
        val pages = site.pages
        val selected = linkedSetOf<String>()
        val panel = ui.pagePanel()
        panel.addView(ui.title("${site.name} · 已适配频道"))
        panel.addView(ui.body("应用已适配目录；添加不换台，返回即取消。"))
        val summary = ui.body("已选 0 / ${pages.size}")
        panel.addView(summary)
        val rows = mutableListOf<Pair<SupportedWebLivePage, Button>>()
        val add = ui.tvButton("添加（0）") {
            if (selected.isEmpty()) host.showStatus("请先选择频道，或使用全选")
            else host.addOfficialChannels(pages.filter { it.tvgId in selected })
        }
        fun updateSelection() {
            summary.text = "已选 ${selected.size} / ${pages.size}"
            add.text = "添加（${selected.size}）"
            rows.forEach { (page, row) -> row.text = "${if (page.tvgId in selected) "☑" else "☐"} ${page.name}" }
        }
        val selectAll = ui.tvButton("全选/取消全选") {
            if (!host.importing) {
                if (selected.size == pages.size) selected.clear() else selected.addAll(pages.map { it.tvgId })
                updateSelection()
            }
        }
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val cancel = ui.tvButton("取消") { if (!host.importing) showOfficialSites() }
        listOf(selectAll, add, cancel).forEach { button ->
            actions.addView(button, LinearLayout.LayoutParams(0, ui.dp(66), 1f).apply {
                setMargins(ui.dp(4), ui.dp(5), ui.dp(4), ui.dp(5))
            })
        }
        panel.addView(actions)
        pages.forEach { page ->
            val row = ui.tvButton("☐ ${page.name}") {
                if (!host.importing) {
                    if (!selected.add(page.tvgId)) selected.remove(page.tvgId)
                    updateSelection()
                }
            }
            rows += page to row
            panel.addView(row)
        }
        root.addView(ScrollView(activity).apply { addView(panel) }, match())
        panel.post { selectAll.requestFocus() }
    }

    private fun showSubscriptions() {
        host.open(Page.SUBSCRIPTIONS)
        val panel = ui.pagePanel()
        panel.addView(ui.title("订阅更新"))
        panel.addView(ui.body("仅用户添加的网址每小时检查，打开应用时补查。\n内置清单和本地文件不联网更新。更新不打断播放；休眠、断网时可能延后。"))
        val update = ui.tvButton("立即更新所有订阅") {
            if (subscriptions.isEmpty()) {
                Toast.makeText(activity, "请先在设置中添加 M3U 固定网址", Toast.LENGTH_LONG).show()
            } else {
                host.requestRefresh()
                Toast.makeText(activity, "更新已安排，联网后执行；旧频道继续保留", Toast.LENGTH_LONG).show()
            }
        }
        panel.addView(update)
        subscriptionSummary = ui.body(subscriptionStatusText(subscriptions, host.defaultPlaylistMode))
        panel.addView(subscriptionSummary)
        panel.addView(ui.tvButton("返回设置") { showSettings() })
        root.addView(ScrollView(activity).apply { addView(panel) }, match())
        panel.post { update.requestFocus() }
    }

    private fun match() = FrameLayout.LayoutParams(matchSize, matchSize)

    private companion object {
        const val matchSize = ViewGroup.LayoutParams.MATCH_PARENT
        const val WHITE = 0xFFF5F7FA.toInt()
    }
}

internal fun subscriptionStatusText(
    subscriptions: List<PlaylistSubscriptionEntity>,
    defaultPlaylistMode: String?,
): String {
    if (subscriptions.isEmpty()) return (if (defaultPlaylistMode == "BUNDLED") "正在使用内置默认清单，不自动更新。" else "当前没有在线订阅。") +
        "\n成功添加新 M3U 网址后，替换默认清单并开启每小时更新。\n导入本地文件只替换内容，不会联网刷新。"
    val format = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
    return subscriptions.mapIndexed { index, sub ->
        val successAt = sub.lastSuccessAtMs ?: 0L
        val last = if (successAt > 0) format.format(java.util.Date(successAt)) else "尚未成功"
        val status = when (sub.status) {
            "SUCCESS" -> "更新成功"
            "UPDATING" -> "正在更新"
            else -> if (successAt > 0) "最近更新未成功，仍使用上次内容" else "等待成功更新"
        }
        "订阅 ${index + 1} · ${sub.channelCount} 个频道\n$status\n最近成功：$last"
    }.joinToString("\n\n")
}
