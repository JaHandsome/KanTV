package com.kantv.app.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.setPadding
import com.kantv.app.BuildConfig
import com.kantv.app.R
import com.kantv.app.catalog.HubConfigSource
import com.kantv.app.catalog.HubEndpointError
import com.kantv.app.catalog.HubEndpointPolicy
import com.kantv.app.catalog.HubPairingResult
import com.kantv.app.catalog.HubRefreshOutcome
import com.kantv.app.catalog.HubSubscriptionStatus
import com.kantv.app.catalog.HubTokenUpdate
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
    enum class Page { SETTINGS, SUBSCRIPTIONS, HUB, UPDATE, ADVANCED }

    interface Host {
        val defaultPlaylistMode: String?
        val channelCount: Int
        val isHubConfigured: Boolean
        val hubEndpoint: String
        val hubHasStoredToken: Boolean
        val hubConfigSource: HubConfigSource
        fun connectHub(rawEndpoint: String, tokenUpdate: HubTokenUpdate, onStatus: (String) -> Unit)
        fun clearHubToken(onStatus: (String) -> Unit)
        fun disconnectHub(onStatus: (String) -> Unit)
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

    private var hubAddressField: EditText? = null

    fun onHidden() {
        hubAddressField = null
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
        panel.addView(ui.tvButton(familyServiceButtonLabel(host.isHubConfigured)) { showHub() })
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

    fun showHubAfterTokenClear() {
        showHub("已清除反馈密钥", hubAddressField?.text?.toString())
    }

    fun showHub(message: String? = null, draftAddress: String? = null) {
        host.open(Page.HUB)
        val panel = ui.pagePanel()
        panel.addView(ui.pageTitle("家庭服务"))
        val hasToken = host.hubHasStoredToken
        panel.addView(hubStatusRow(hasToken))
        panel.addView(ui.body("填写服务地址即可同步频道；公网地址请使用 HTTPS。"))
        panel.addView(fieldLabel("服务地址"))
        val endpoint = hubField(HUB_ADDRESS_HINT, InputType.TYPE_TEXT_VARIATION_URI)
        hubAddressField = endpoint
        endpoint.setText(draftAddress ?: host.hubEndpoint)
        panel.addView(endpoint)
        panel.addView(fieldLabel("反馈密钥 · 选填"))
        val token = hubField(
            if (hasToken) "留空保留原密钥，换地址需重新填写" else "可留空",
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        panel.addView(token)
        val status = ui.body(message.orEmpty()).apply {
            setTextColor(ui.textColor)
            visibility = if (message.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        panel.addView(status)
        val report: (String) -> Unit = {
            if (status.isAttachedToWindow) {
                status.visibility = View.VISIBLE
                status.text = it
            }
        }
        val connect = primaryButton("连接并同步频道") {
            val update = if (token.text.isEmpty()) HubTokenUpdate.KeepExisting else HubTokenUpdate.Set(token.text.toString())
            token.text.clear()
            host.connectHub(endpoint.text.toString(), update, report)
        }
        panel.addView(connect)
        val clearToken = if (hasToken) {
            ui.tvButton("清除反馈密钥") {
                token.text.clear()
                host.clearHubToken(report)
            }.also { panel.addView(it) }
        } else {
            null
        }
        val disconnect = if (host.isHubConfigured) {
            ui.tvButton("断开家庭服务") {
                token.text.clear()
                host.disconnectHub(report)
            }.also { panel.addView(it) }
        } else {
            null
        }
        val back = ui.tvButton("返回管理") { showSettings() }
        panel.addView(back)
        linkFocusChain(listOfNotNull(endpoint, token, connect, clearToken, disconnect, back))
        root.addView(ScrollView(activity).apply { addView(panel) }, ui.floatingLayout(600, Gravity.CENTER))
        panel.post { endpoint.requestFocus() }
    }

    /** 顶部状态条：高对比圆点 + 状态词 + 当前地址与反馈状态，3 米外一眼可读。 */
    private fun hubStatusRow(hasToken: Boolean): View {
        val source = host.hubConfigSource
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ui.capsule()
            setPadding(ui.dp(18), ui.dp(10), ui.dp(18), ui.dp(10))
            layoutParams = LinearLayout.LayoutParams(matchSize, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = ui.dp(12)
            }
            addView(
                TextView(activity).apply {
                    text = familyServiceStatusDot(source)
                    setTextColor(familyServiceStatusColor(source))
                    textSize = 16f
                    isSingleLine = true
                },
            )
            addView(
                TextView(activity).apply {
                    text = familyServiceStatusLabel(source)
                    setTextColor(ui.textColor)
                    textSize = 18f
                    setTypeface(typeface, Typeface.BOLD)
                    isSingleLine = true
                    setPadding(ui.dp(8), 0, 0, 0)
                },
            )
            addView(
                TextView(activity).apply {
                    text = familyServiceDetailText(source, host.hubEndpoint, hasToken)
                    setTextColor(ui.muted)
                    textSize = 15f
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(ui.dp(12), 0, 0, 0)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
    }

    private fun familyServiceStatusColor(source: HubConfigSource): Int = when (source) {
        HubConfigSource.USER -> activity.getColor(R.color.tv_live)
        HubConfigSource.BUNDLED -> ui.accent
        HubConfigSource.NONE -> ui.muted
    }

    private fun fieldLabel(text: String) = TextView(activity).apply {
        this.text = text
        setTextColor(ui.muted)
        textSize = 14f
        isSingleLine = true
        setPadding(ui.dp(4), 0, 0, ui.dp(6))
    }

    /** 主按钮：未聚焦带一道漆金细描边，聚焦仍统一为暖象牙底 + 墨色字。 */
    private fun primaryButton(label: String, action: () -> Unit): Button =
        ui.tvButton(label, action = action).apply {
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), ui.rounded(ui.textColor, 12))
                addState(
                    intArrayOf(),
                    ui.rounded(ui.item, 12).apply { setStroke(ui.dp(1).coerceAtLeast(1), ui.accent) },
                )
            }
        }

    /** 焦点链闭环：上下键在整页控件之间顺序走完并回到起点，不会断在中间。 */
    private fun linkFocusChain(views: List<View>) {
        if (views.isEmpty()) return
        views.forEach { if (it.id == View.NO_ID) it.id = View.generateViewId() }
        views.forEachIndexed { index, view ->
            view.nextFocusDownId = views[(index + 1) % views.size].id
            view.nextFocusUpId = views[(index - 1 + views.size) % views.size].id
        }
    }

    private fun hubField(label: String, variation: Int) = EditText(activity).apply {
        id = View.generateViewId()
        hint = label
        inputType = InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        isSingleLine = true
        setTextColor(ui.textColor)
        setHintTextColor(ui.muted)
        textSize = 18f
        setPadding(ui.dp(14))
        background = ui.fieldBackground(focused = false)
        setOnFocusChangeListener { view, focused -> view.background = ui.fieldBackground(focused) }
        layoutParams = LinearLayout.LayoutParams(matchSize, ui.dp(52)).apply { bottomMargin = ui.dp(8) }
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
        val addAddress = ui.tvButton("添加网络列表") {
            val value = input.text.toString().trim()
            if (value.isNotEmpty()) host.importFromUrl(value) else host.showStatus("请输入频道列表地址")
        }
        addAddress.id = View.generateViewId()
        input.nextFocusDownId = addAddress.id
        addAddress.nextFocusUpId = input.id
        panel.addView(addAddress)
        panel.addView(ui.tvButton("导入本地文件") { host.chooseFile() })
        val hubBase = host.hubEndpoint.trimEnd('/')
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

internal fun settingsTopLevelItems(): List<String> = listOf("频道列表", "家庭服务", "软件更新", "高级管理")

internal const val HUB_ADDRESS_HINT = "例如 192.168.1.10:8420 或 hub.local:8420"

internal fun familyServiceButtonLabel(configured: Boolean): String =
    if (configured) "家庭服务 · 已连接" else "家庭服务 · 未连接"

internal fun familyServiceStatusLabel(source: HubConfigSource): String = when (source) {
    HubConfigSource.USER -> "已连接"
    HubConfigSource.BUNDLED -> "应用内置"
    HubConfigSource.NONE -> "未连接"
}

internal fun familyServiceStatusDot(source: HubConfigSource): String =
    if (source == HubConfigSource.NONE) "○" else "●"

internal fun familyServiceDetailText(source: HubConfigSource, endpoint: String, hasToken: Boolean): String {
    val address = endpoint.trim().ifEmpty { "尚未填写服务地址" }
    if (source == HubConfigSource.NONE) return address
    return "$address · " + if (hasToken) "播放反馈已开启" else "播放反馈未开启"
}

internal fun hubPairingResultText(result: HubPairingResult, hasChannels: Boolean = true): String = when (result) {
    is HubPairingResult.InvalidEndpoint -> when (result.reason) {
        HubEndpointError.EMPTY -> "请输入家庭服务地址"
        HubEndpointError.INVALID_FORMAT -> "地址格式有误，请检查主机名和端口，去掉账号、路径和参数"
        HubEndpointError.CLEARTEXT_PUBLIC_HOST -> "公网地址必须使用 HTTPS，HTTP 仅限家庭网络"
    }
    HubPairingResult.InvalidToken -> "密钥应为 32 至 128 位，仅含英文字母、数字、下划线或短横线"
    HubPairingResult.Timeout -> "连接超时，请检查网络和服务地址"
    HubPairingResult.Unreachable -> "无法连接，请确认家庭服务已启动且网络可达"
    HubPairingResult.NotHub -> "此地址没有返回有效的 KanTV 家庭服务订阅"
    is HubPairingResult.SchemaUnsupported -> "家庭服务的协议版本较新，请先更新应用"
    HubPairingResult.Superseded -> "家庭服务配置已变化，请重新连接"
    is HubPairingResult.Connected -> if (hasChannels) "家庭服务已连接，频道已同步" else "家庭服务已连接，当前暂无可播频道"
}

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
