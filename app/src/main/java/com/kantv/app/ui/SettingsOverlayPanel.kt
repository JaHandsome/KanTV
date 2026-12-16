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
import androidx.core.view.setPadding
import com.kantv.app.BuildConfig
import com.kantv.app.catalog.HubConfig
import com.kantv.app.catalog.HubEndpointPolicy
import com.kantv.app.catalog.HubRefreshOutcome
import com.kantv.app.catalog.HubSubscriptionStatus
import com.kantv.app.catalog.PlaylistRefreshSummary
import com.kantv.app.catalog.PlaylistSubscriptionEntity
import com.kantv.app.diagnostics.DiagnosticSettingsActivity
import com.kantv.app.update.LanUpdateStatusStore

class SettingsOverlayPanel(
    private val activity: Activity,
    private val root: FrameLayout,
    private val ui: ScreenUi,
    private val host: Host,
) {
    enum class Page { SETTINGS, SUBSCRIPTIONS, UPDATE, ADVANCED }

    interface Host {
        val defaultPlaylistMode: String?
        val channelCount: Int
        val isHubConfigured: Boolean
        val hubLastSuccessAtMs: Long
        val hubStatus: String
        fun open(page: Page)
        fun showStatus(text: String)
        fun importFromUrl(url: String)
        fun chooseFile()
        fun installUpdate(onProgress: (String) -> Unit)
        fun checkForUpdate(onChecked: () -> Unit = {})
        fun refreshChannelList(onStatus: (String) -> Unit)
    }

    private var subscriptions = emptyList<PlaylistSubscriptionEntity>()
    private var subscriptionSummary: TextView? = null
    private var settingsUpdateButton: Button? = null
    private var updateStatusView: TextView? = null
    private var updateActionButton: Button? = null

    fun updateSubscriptions(updated: List<PlaylistSubscriptionEntity>) {
        subscriptions = updated
        refreshChannelListSummary()
    }

    fun refreshChannelListSummary() {
        subscriptionSummary?.text = channelListStatusText(
            hubConfigured = host.isHubConfigured,
            hubLastSuccessAtMs = host.hubLastSuccessAtMs,
            hubStatus = host.hubStatus,
            channelCount = host.channelCount,
            subscriptions = subscriptions,
            defaultPlaylistMode = host.defaultPlaylistMode,
        )
    }

    fun onHidden() {
        subscriptionSummary = null
        settingsUpdateButton = null
        updateStatusView = null
        updateActionButton = null
    }

    fun showSettings(message: String? = null) {
        host.open(Page.SETTINGS)
        val panel = ui.pagePanel()
        panel.addView(ui.pageTitle("管理"))
        message?.let { panel.addView(ui.body(it)) }
        val channelListButton = ui.tvButton(channelListButtonLabel(host.channelCount)) { showChannelList() }
        val updateButton = ui.tvButton(softwareUpdateButtonLabel(LanUpdateStatusStore.availableVersionName(activity))) {
            showUpdate()
        }
        val advancedButton = ui.tvButton("高级管理") { showAdvanced() }
        settingsUpdateButton = updateButton
        panel.addView(channelListButton)
        panel.addView(updateButton)
        panel.addView(advancedButton)
        root.addView(ScrollView(activity).apply { addView(panel) }, ui.floatingLayout(560, Gravity.CENTER))
        panel.post { channelListButton.requestFocus() }
        host.checkForUpdate {
            if (settingsUpdateButton === updateButton && updateButton.isAttachedToWindow) {
                updateButton.text = softwareUpdateButtonLabel(LanUpdateStatusStore.availableVersionName(activity))
            }
        }
    }

    fun showChannelList() {
        host.open(Page.SUBSCRIPTIONS)
        val panel = ui.pagePanel()
        panel.addView(ui.pageTitle("频道列表"))
        val refreshFeedback = ui.body("")
        refreshFeedback.visibility = View.GONE
        val update = ui.tvButton("立即刷新频道列表") {
            refreshFeedback.visibility = View.VISIBLE
            refreshFeedback.text = "正在刷新频道列表…"
            host.refreshChannelList { statusText ->
                if (refreshFeedback.isAttachedToWindow) {
                    refreshFeedback.visibility = View.VISIBLE
                    refreshFeedback.text = statusText
                }
                refreshChannelListSummary()
            }
        }
        panel.addView(update)
        panel.addView(refreshFeedback)
        subscriptionSummary = ui.body(
            channelListStatusText(
                hubConfigured = host.isHubConfigured,
                hubLastSuccessAtMs = host.hubLastSuccessAtMs,
                hubStatus = host.hubStatus,
                channelCount = host.channelCount,
                subscriptions = subscriptions,
                defaultPlaylistMode = host.defaultPlaylistMode,
            ),
        )
        panel.addView(subscriptionSummary)
        panel.addView(ui.tvButton("返回管理") { showSettings() })
        root.addView(ScrollView(activity).apply { addView(panel) }, ui.floatingLayout(560, Gravity.CENTER))
        panel.post { update.requestFocus() }
    }

    fun showUpdate(message: String? = null) {
        host.open(Page.UPDATE)
        val panel = ui.pagePanel()
        panel.addView(ui.pageTitle("软件更新"))
        panel.addView(ui.body("当前版本：${BuildConfig.VERSION_NAME}"))
        val statusText = ui.body(message ?: LanUpdateStatusStore.text(activity))
        updateStatusView = statusText
        panel.addView(statusText)
        val available = LanUpdateStatusStore.availableVersionName(activity)
        val actionButton = ui.tvButton(softwareUpdateActionLabel(available)) {
            host.installUpdate { text ->
                if (updateStatusView === statusText && statusText.isAttachedToWindow) {
                    statusText.text = text
                }
            }
        }
        updateActionButton = actionButton
        panel.addView(actionButton)
        panel.addView(ui.tvButton("返回管理") { showSettings() })
        root.addView(ScrollView(activity).apply { addView(panel) }, ui.floatingLayout(560, Gravity.CENTER))
        panel.post { actionButton.requestFocus() }
        if (message == null) {
            host.checkForUpdate {
                if (updateStatusView === statusText && statusText.isAttachedToWindow) {
                    statusText.text = LanUpdateStatusStore.text(activity)
                }
                if (updateActionButton === actionButton && actionButton.isAttachedToWindow) {
                    actionButton.text = softwareUpdateActionLabel(LanUpdateStatusStore.availableVersionName(activity))
                }
            }
        }
    }

    fun showAdvanced(message: String? = null) {
        host.open(Page.ADVANCED)
        val panel = ui.pagePanel()
        panel.addView(ui.pageTitle("高级管理"))
        message?.let { panel.addView(ui.body(it)) }
        val input = EditText(activity).apply {
            id = View.generateViewId()
            hint = "输入频道列表地址"
            setTextColor(ui.textColor)
            setHintTextColor(ui.muted)
            textSize = 20f
            isSingleLine = true
            setText(BuildConfig.DEV_PLAYLIST_URL)
            background = ui.fieldBackground(focused = false)
            setPadding(ui.dp(20))
            setOnFocusChangeListener { view, focused -> view.background = ui.fieldBackground(focused) }
        }
        panel.addView(input, LinearLayout.LayoutParams(matchSize, ui.dp(72)).apply { setMargins(0, ui.dp(12), 0, ui.dp(16)) })
        val addAddress = ui.tvButton("添加网络地址") {
            val value = input.text.toString().trim()
            if (value.isNotEmpty()) host.importFromUrl(value) else host.showStatus("请输入频道列表地址")
        }
        addAddress.id = View.generateViewId()
        input.nextFocusDownId = addAddress.id
        addAddress.nextFocusUpId = input.id
        panel.addView(addAddress)
        panel.addView(ui.tvButton("从本地文件导入") { host.chooseFile() })
        val hubBase = HubConfig.read(activity).endpoint.trimEnd('/')
        if (HubEndpointPolicy.validEndpoint(hubBase)) {
            panel.addView(
                ui.body(
                    "局域网列表地址：$hubBase/live.m3u",
                ),
            )
        }
        if (BuildConfig.KANTV_DIAGNOSTICS) {
            panel.addView(ui.tvButton("诊断状态") {
                activity.startActivity(Intent(activity, DiagnosticSettingsActivity::class.java))
            })
        }
        panel.addView(ui.tvButton("返回管理") { showSettings() })
        root.addView(ScrollView(activity).apply { addView(panel) }, ui.floatingLayout(560, Gravity.CENTER))
        panel.post { input.requestFocus() }
    }

    private companion object {
        const val matchSize = ViewGroup.LayoutParams.MATCH_PARENT
    }
}

internal fun settingsTopLevelItems(): List<String> = listOf("频道列表", "软件更新", "高级管理")

internal fun channelListButtonLabel(channelCount: Int): String =
    if (channelCount > 0) "频道列表 · 共 $channelCount 台" else "频道列表"

internal fun softwareUpdateButtonLabel(availableVersionName: String?): String =
    if (!availableVersionName.isNullOrBlank()) "软件更新 · 新版本 $availableVersionName" else "软件更新"

internal fun softwareUpdateActionLabel(availableVersionName: String?): String =
    if (!availableVersionName.isNullOrBlank()) "安装新版本 $availableVersionName" else "检查并安装更新"

internal fun channelListRefreshResultText(
    hubOutcome: HubRefreshOutcome?,
    customRefresh: PlaylistRefreshSummary,
    channelCount: Int,
): String {
    val hasCustom = customRefresh.hasSubscriptions
    val allCustomSucceeded = hasCustom && customRefresh.succeeded > 0 && customRefresh.failed == 0
    val partialCustomFailure = hasCustom && customRefresh.succeeded > 0 && customRefresh.failed > 0
    val allCustomFailed = hasCustom && customRefresh.succeeded == 0 && customRefresh.failed > 0
    return when (hubOutcome) {
        is HubRefreshOutcome.Applied -> when {
            allCustomSucceeded -> "频道列表与自定义列表均已更新，当前共 $channelCount 台"
            partialCustomFailure -> "频道列表已更新；自定义列表部分失败（${customRefresh.succeeded} 个成功，${customRefresh.failed} 个失败），当前共 $channelCount 台"
            allCustomFailed -> "频道列表已更新；自定义列表刷新失败（${customRefresh.failed} 个未连上），当前共 $channelCount 台"
            else -> "频道列表已更新，当前共 $channelCount 台"
        }
        HubRefreshOutcome.Unchanged -> when {
            allCustomSucceeded -> "频道列表已是最新，已刷新自定义列表（${customRefresh.succeeded} 个成功），当前共 $channelCount 台"
            partialCustomFailure -> "频道列表已是最新；自定义列表部分失败（${customRefresh.succeeded} 个成功，${customRefresh.failed} 个失败），当前共 $channelCount 台"
            allCustomFailed -> "频道列表已是最新；自定义列表刷新失败（${customRefresh.failed} 个未连上），已保留原频道，当前共 $channelCount 台"
            else -> "频道列表已是最新，当前共 $channelCount 台"
        }
        is HubRefreshOutcome.Failed -> when {
            allCustomSucceeded -> "自动同步暂时无法连接；自定义列表已刷新（${customRefresh.succeeded} 个成功），当前共 $channelCount 台"
            partialCustomFailure -> "自动同步暂时无法连接；自定义列表部分更新（${customRefresh.succeeded} 个成功，${customRefresh.failed} 个失败），当前共 $channelCount 台"
            allCustomFailed -> "暂时无法连接，自动同步与自定义列表均未更新，已保留当前 $channelCount 个频道"
            else -> "暂时无法连接，已保留当前 $channelCount 个频道"
        }
        is HubRefreshOutcome.SchemaUnsupported -> when {
            allCustomSucceeded -> "当前应用版本较旧，请先在「软件更新」升级；自定义列表已刷新（${customRefresh.succeeded} 个成功）"
            partialCustomFailure -> "当前应用版本较旧，请先在「软件更新」升级；自定义列表部分失败（${customRefresh.succeeded} 个成功，${customRefresh.failed} 个失败）"
            allCustomFailed -> "当前应用版本较旧，请先在「软件更新」升级；自定义列表刷新失败（${customRefresh.failed} 个未连上）"
            else -> "当前应用版本较旧，请先在「软件更新」升级"
        }
        is HubRefreshOutcome.Skipped, null -> when {
            allCustomSucceeded -> "已刷新自定义列表（${customRefresh.succeeded} 个成功），当前共 $channelCount 台"
            partialCustomFailure -> "自定义列表部分更新（${customRefresh.succeeded} 个成功，${customRefresh.failed} 个失败），已保留原有频道，当前共 $channelCount 台"
            allCustomFailed -> "自定义列表刷新失败（${customRefresh.failed} 个未连上），已保留当前 $channelCount 个频道"
            hasCustom -> "自定义列表暂未需要刷新，当前共 $channelCount 台"
            else -> "当前使用内置频道列表，共 $channelCount 台"
        }
    }
}

internal fun channelListStatusText(
    hubConfigured: Boolean,
    hubLastSuccessAtMs: Long,
    hubStatus: String,
    channelCount: Int,
    subscriptions: List<PlaylistSubscriptionEntity>,
    defaultPlaylistMode: String?,
): String {
    val format = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
    val sections = mutableListOf<String>()
    if (hubConfigured) {
        val syncLine = when {
            hubLastSuccessAtMs > 0L -> "最近同步：${format.format(java.util.Date(hubLastSuccessAtMs))}"
            hubStatus == HubSubscriptionStatus.UPDATING -> "正在自动同步最新频道…"
            else -> "联网后会自动同步最新频道"
        }
        sections += "自动同步已开启 · 共 $channelCount 台\n$syncLine"
    } else if (subscriptions.isEmpty()) {
        val base = if (defaultPlaylistMode == "BUNDLED") {
            "当前共 $channelCount 台 · 使用内置频道列表"
        } else {
            "当前共 $channelCount 台"
        }
        sections += base
    }
    if (subscriptions.isNotEmpty()) {
        sections += subscriptionStatusText(subscriptions, defaultPlaylistMode)
    }
    return sections.joinToString("\n\n")
}

internal fun subscriptionStatusText(
    subscriptions: List<PlaylistSubscriptionEntity>,
    defaultPlaylistMode: String?,
): String {
    if (subscriptions.isEmpty()) {
        val base = if (defaultPlaylistMode == "BUNDLED") {
            "当前使用内置频道列表。"
        } else {
            "当前没有自定义在线列表。"
        }
        return base
    }
    val format = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
    return subscriptions.mapIndexed { index, sub ->
        val successAt = sub.lastSuccessAtMs ?: 0L
        val last = if (successAt > 0) format.format(java.util.Date(successAt)) else "尚未成功"
        val status = when (sub.status) {
            "SUCCESS" -> "更新成功"
            "UPDATING" -> "正在更新"
            else -> if (successAt > 0) "最近更新未成功，仍使用上次内容" else "等待成功更新"
        }
        "自定义列表 ${index + 1} · ${sub.channelCount} 个频道\n$status\n最近成功：$last"
    }.joinToString("\n\n")
}
