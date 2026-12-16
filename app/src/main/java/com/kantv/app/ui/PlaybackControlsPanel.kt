package com.kantv.app.ui

import android.app.Activity
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.kantv.app.BuildConfig
import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.playback.ContainerInfoSource
import com.kantv.app.playback.KernelSelectionReason
import com.kantv.app.playback.PlaybackDiagnosticSnapshot
import com.kantv.app.playback.PlaybackKernel
import com.kantv.app.playback.PlaybackTrackInfo
import com.kantv.app.playback.PlaybackTrackKind
import com.kantv.app.playback.StreamDeliveryReason
import com.kantv.app.playback.StreamDeliveryStrategy
import com.kantv.app.playback.trackChoiceLabel

class PlaybackControlsPanel(
    private val activity: Activity,
    private val root: FrameLayout,
    private val ui: ScreenUi,
    private val host: Host,
) {
    enum class Page { CONTROLS, TRACKS, STREAM_INFO }

    interface Host {
        fun open(page: Page)
        fun snapshot(): PlaybackDiagnosticSnapshot?
        fun activeChannelName(): String?
        fun currentChannel(): ChannelEntity?
        fun showChannelSources(channel: ChannelEntity)
        fun isFavorite(channelId: String): Boolean = false
        fun toggleFavorite(channel: ChannelEntity): Boolean = false
        fun activeSourceLabel(): String? = null
        fun selectTrack(sessionId: Long, kind: PlaybackTrackKind, id: String?): Boolean
        fun onAudioTrackSelected(sessionId: Long)
        fun reportBadSource()
        fun showFullscreen()
    }

    private var controlsSummary: TextView? = null
    private var trackChoiceButtons = listOf<Pair<Button, String?>>()
    private var trackChoiceKind = PlaybackTrackKind.AUDIO
    private var trackChoiceSession = 0L
    private var trackMessage: TextView? = null

    fun onHidden() {
        controlsSummary = null
        trackMessage = null
        trackChoiceButtons = emptyList()
    }

    fun showControls() {
        host.open(Page.CONTROLS)
        val snapshot = host.snapshot()
        val channelName = host.activeChannelName() ?: "当前频道"
        val tracks = snapshot?.tracks.orEmpty()
        val audioTracks = tracks.filter { it.kind == PlaybackTrackKind.AUDIO }
        val audio = audioTracks.firstOrNull { it.selected }
        val audioLabel = audio?.let { trackChoiceLabel(it, audioTracks.indexOf(it) + 1) }
        val panel = bottomPlaybackControlsPanel(channelName)
        controlsSummary = ui.body(controlsSummaryText(channelName, audioLabel))
        panel.addView(controlsSummary)
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val entries = mutableListOf<Button>()
        host.currentChannel()?.let { channel ->
            lateinit var favoriteButton: Button
            favoriteButton = ui.tvButton(favoriteToggleLabel(host.isFavorite(channel.id))) {
                val nowFavorite = host.toggleFavorite(channel)
                favoriteButton.text = favoriteToggleLabel(nowFavorite)
            }
            entries += favoriteButton
            entries += ui.tvButton("切换线路") { host.showChannelSources(channel) }
        }
        entries += ui.tvButton("音轨") { showTrackChoices(PlaybackTrackKind.AUDIO) }
        entries += ui.tvButton("字幕") { showTrackChoices(PlaybackTrackKind.SUBTITLE) }
        entries += ui.tvButton("播放信息") { showStreamInfo() }
        // 质量判断交回给用户：一次点击把这一刻钉住，不需要描述、不需要知道自己在哪条线路上。
        if (BuildConfig.KANTV_DIAGNOSTICS) {
            entries += ui.tvButton("报错") { host.reportBadSource() }
        }
        entries.forEach { button ->
            button.layoutParams = LinearLayout.LayoutParams(0, ui.dp(72), 1f).apply {
                setMargins(ui.dp(5), ui.dp(5), ui.dp(5), ui.dp(5))
            }
            actions.addView(button)
        }
        panel.addView(actions)
        val first = entries.firstOrNull()
        panel.post { first?.requestFocus() }
    }

    private fun bottomPlaybackControlsPanel(heading: String): LinearLayout {
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(24), ui.dp(16), ui.dp(24), ui.dp(20))
            background = ui.rounded(0xE61A1E25.toInt(), 18)
            addView(ui.title(heading))
        }
        root.addView(panel, FrameLayout.LayoutParams(
            activity.resources.displayMetrics.widthPixels - ui.dp(32),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply { bottomMargin = ui.dp(16) })
        return panel
    }

    private fun showTrackChoices(kind: PlaybackTrackKind) {
        host.open(Page.TRACKS)
        trackChoiceKind = kind
        val snapshot = host.snapshot()
        trackChoiceSession = snapshot?.sessionId ?: 0L
        val panel = ui.playbackPanel(if (kind == PlaybackTrackKind.AUDIO) "音轨" else "字幕", root)
        trackMessage = ui.body(if (kind == PlaybackTrackKind.AUDIO) "选择音轨即可试听，打勾的是正在播放的音轨。" else "只能关闭独立字幕轨道；画面内嵌的字幕无法关闭。")
        panel.addView(trackMessage)
        val tracks = snapshot?.tracks.orEmpty().filter { it.kind == kind }
        val choices = mutableListOf<Pair<Button, String?>>()
        fun addChoice(id: String?, text: String) {
            val button = ui.tvButton(text) {
                if (!host.selectTrack(trackChoiceSession, kind, id)) {
                    trackMessage?.text = "切换未成功，轨道可能已变化。请返回后重新打开。"
                } else if (kind == PlaybackTrackKind.AUDIO) {
                    if (BuildConfig.KANTV_DIAGNOSTICS) host.onAudioTrackSelected(trackChoiceSession)
                }
                refreshTrackChoices()
            }
            panel.addView(button)
            choices += button to id
        }
        if (kind == PlaybackTrackKind.SUBTITLE) addChoice(null, "关闭字幕")
        tracks.forEachIndexed { index, track ->
            if (track.selectionId != null) addChoice(track.selectionId, trackChoiceLabel(track, index + 1))
        }
        if (tracks.isEmpty()) {
            panel.addView(ui.body(if (kind == PlaybackTrackKind.AUDIO) "当前未检测到可选音轨。" else "当前未检测到可选字幕轨道。"))
        }
        // 音轨/字幕菜单只承担本类轨道的选择；声音同步与播放信息留在浮窗（showControls），
        // 避免两个界面按钮互相复制导致菜单越叠越乱（2026-09-12 用户反馈）。
        val back = ui.tvButton("继续看电视") { host.showFullscreen() }
        panel.addView(back)
        trackChoiceButtons = choices
        refreshTrackChoices()
        panel.post {
            (choices.firstOrNull { it.first.isSelected && it.first.isEnabled }?.first
                ?: (0 until panel.childCount).map { panel.getChildAt(it) }.firstOrNull { it is Button && it.isEnabled }
                ?: back).requestFocus()
        }
    }

    fun refreshTrackChoices() {
        if (controlsSummary != null) {
            val snapshot = host.snapshot()
            val tracks = snapshot?.tracks.orEmpty().filter { it.kind == PlaybackTrackKind.AUDIO }
            val audio = tracks.firstOrNull { it.selected }
            val name = host.activeChannelName() ?: "当前频道"
            val audioLabel = audio?.let { trackChoiceLabel(it, tracks.indexOf(it) + 1) }
            controlsSummary?.text = controlsSummaryText(name, audioLabel)
        }
        if (trackMessage == null) return
        val snapshot = host.snapshot() ?: return
        if (snapshot.sessionId != trackChoiceSession) return
        val tracks = snapshot.tracks.filter { it.kind == trackChoiceKind }
        val expectedIds = (if (trackChoiceKind == PlaybackTrackKind.SUBTITLE) listOf<String?>(null) else emptyList()) + tracks.mapNotNull { it.selectionId }
        if (trackChoiceButtons.map { it.second } != expectedIds) {
            showTrackChoices(trackChoiceKind)
            return
        }
        trackChoiceButtons.forEach { (button, id) ->
            val track = tracks.firstOrNull { it.selectionId == id }
            val selected = if (id == null) tracks.none { it.selected } else track?.selected == true
            button.isSelected = selected
            val label = if (id == null) "关闭字幕" else track?.let { trackChoiceLabel(it, tracks.indexOf(it) + 1) } ?: "轨道已变化，请重新打开"
            button.text = (if (selected) "✓  " else "    ") + label
            button.isEnabled = id == null || (track != null && track.supported)
        }
    }

    private fun showStreamInfo() {
        host.open(Page.STREAM_INFO)
        val panel = ui.playbackPanel("播放信息", root)
        val snapshot = host.snapshot()
        val channelName = host.activeChannelName() ?: "当前频道"
        val showDiagnosticDetail = BuildConfig.DEBUG || BuildConfig.KANTV_DIAGNOSTICS
        if (showDiagnosticDetail) {
            @Suppress("DEPRECATION")
            val displayMode = activity.windowManager.defaultDisplay.mode
            panel.addView(ui.body("屏幕输出：${displayMode.physicalWidth}×${displayMode.physicalHeight} · ${"%.1f".format(displayMode.refreshRate)} Hz\n画面：铺满屏幕\n屏幕输出与频道分辨率可能不同。"))
        }
        panel.addView(
            ui.body(
                formatPlaybackInfoText(
                    channelName = channelName,
                    snapshot = snapshot,
                    diagnosticDetail = showDiagnosticDetail,
                    activeSourceLabel = host.activeSourceLabel(),
                ),
            ),
        )
        val refresh = ui.tvButton("刷新信息") { showStreamInfo() }
        panel.addView(refresh)
        panel.addView(ui.tvButton("继续看电视") { host.showFullscreen() })
        panel.post {
            refresh.requestFocus()
            (panel.parent as? ScrollView)?.scrollTo(0, 0)
        }
    }
}

internal fun favoriteToggleLabel(favorite: Boolean): String = if (favorite) "已收藏" else "收藏"

internal fun controlsSummaryText(channelName: String, audioLabel: String?): String =
    "$channelName · ${audioLabel ?: "正在识别音轨"}"

internal fun formatPlaybackInfoText(
    channelName: String,
    snapshot: PlaybackDiagnosticSnapshot?,
    diagnosticDetail: Boolean,
    activeSourceLabel: String? = null,
): String = if (diagnosticDetail) {
    snapshot?.let { formatDiagnosticSnapshot(channelName, it) } ?: "尚未读取到播放信息"
} else {
    formatViewerPlaybackInfo(snapshot, activeSourceLabel)
}

/**
 * 正式版面向家庭观众的 3 行简明播放信息（画质 / 声音 / 线路），
 * 不输出 Media3 / AudioSink / TS 等开发诊断术语。
 */
internal fun formatViewerPlaybackInfo(
    snapshot: PlaybackDiagnosticSnapshot?,
    activeSourceLabel: String? = null,
): String {
    val tracks = snapshot?.tracks.orEmpty()
    val video = tracks.firstOrNull { it.kind == PlaybackTrackKind.VIDEO && it.selected }
        ?: tracks.firstOrNull { it.kind == PlaybackTrackKind.VIDEO }
    val audioTracks = tracks.filter { it.kind == PlaybackTrackKind.AUDIO }
    val audio = audioTracks.firstOrNull { it.selected } ?: audioTracks.firstOrNull()

    val quality = when {
        video?.height != null && video.height > 0 -> {
            val res = when {
                video.height >= 2160 -> "4K"
                else -> "${video.height}p"
            }
            val fps = video.frameRate?.takeIf { it >= 20f }?.let { " · ${it.toInt()}fps" }.orEmpty()
            res + fps
        }
        else -> "正在识别"
    }
    val sound = audio?.let { trackChoiceLabel(it, audioTracks.indexOf(it) + 1) } ?: "正在识别"
    val cleanRoute = activeSourceLabel?.removePrefix("✓ ")?.takeIf { it.isNotBlank() }
        ?: snapshot?.takeIf { it.sourceCount > 0 }?.let { "线路 ${it.sourceIndex} / ${it.sourceCount}" }
        ?: "默认线路"

    return listOf(
        "画质：$quality",
        "声音：$sound",
        "线路：$cleanRoute",
    ).joinToString("\n")
}

internal fun formatDiagnosticSnapshot(
    channelName: String,
    snapshot: PlaybackDiagnosticSnapshot,
): String {
    val trackLines = if (snapshot.tracks.isEmpty()) {
        "  尚未读取到轨道"
    } else {
        snapshot.tracks.joinToString("\n") { "  ${formatTrack(it)}" }
    }
    val decoder = snapshot.videoDecoderName ?: when (snapshot.kernel) {
        PlaybackKernel.MEDIA3 -> "等待 Media3 解码器初始化"
        null -> "尚未选择"
    }
    return buildString {
        appendLine("频道：$channelName")
        appendLine("播放源：${snapshot.sourceIndex}/${snapshot.sourceCount}")
        appendLine("当前内核：${snapshot.kernel?.displayName() ?: "尚未选择"}")
        appendLine("选择原因：${snapshot.kernelReason?.displayName() ?: "等待识别"}")
        appendLine("取流策略：${snapshot.streamDeliveryStrategy?.displayName() ?: "等待识别"}")
        appendLine("取流说明：${snapshot.streamDeliveryReason?.displayName() ?: "等待识别"}")
        appendLine(
            when (snapshot.containerInfoSource) {
                ContainerInfoSource.PLAYER_DETECTED -> "容器（播放器识别）：${snapshot.containerMimeType}"
                ContainerInfoSource.REQUEST_HINT -> "容器提示（按地址推断）：${snapshot.containerMimeType}"
                null -> "容器：尚未识别"
            },
        )
        appendLine("视频解码路径：$decoder")
        appendLine("首次出画：${snapshot.firstFrameMs?.let { "${it} 毫秒" } ?: "尚未出画"}")
        appendLine("累计掉帧：${snapshot.droppedVideoFrames}")
        val output = snapshot.audioOutputConfiguration
        appendLine(
            if (output == null) {
                "音频输出：未知"
            } else {
                "音频输出（AudioSink配置）：${output.outputMode.name}，编码 ${output.encoding}，" +
                    "${output.sampleRate}Hz，channelConfig ${output.channelConfig}，" +
                    "tunneling=${output.tunneling}，offload=${output.offload}"
            },
        )
        appendLine("实际音频路由：${output?.actualRoute ?: "未知"}")
        appendLine(
            "AudioSink位置：${if (snapshot.audioSinkPositionAvailability == com.kantv.app.playback.ObservationAvailability.AVAILABLE) "${snapshot.audioSinkPositionUs} 微秒" else "未知"}",
        )
        appendLine("AudioTrack timestamp / playback head：未知（Media3 AudioSink未公开）")
        snapshot.audioTiming?.let { timing ->
            appendLine("播放时钟：${timing.clockMs} 毫秒")
            appendLine("音频校准：${timing.configuredDelayUs / 1000} 毫秒（负数为提前声音）")
            appendLine("音频缓冲：已播放 ${timing.playedBuffers} / 丢失 ${timing.lostBuffers}")
        }
        snapshot.transportStreamObservation?.let { ts ->
            appendLine("TS输入：${ts.inputSource.name}；PCR=${if (ts.pcrAvailable) "可用" else "未知"}")
            appendLine("TS分析建议修复：${ts.wouldRepair}（仅分析，播放字节未修改）")
        }
        appendLine("最近错误码：${snapshot.lastErrorCode ?: "无"}")
        appendLine("轨道：")
        append(trackLines)
    }
}

internal fun formatTrack(track: PlaybackTrackInfo): String {
    val type = when (track.kind) {
        PlaybackTrackKind.VIDEO -> "视频"
        PlaybackTrackKind.AUDIO -> "音频"
        PlaybackTrackKind.SUBTITLE -> "字幕"
        PlaybackTrackKind.OTHER -> "其他"
    }
    val details = mutableListOf<String>()
    track.mimeType?.let(details::add)
    track.codec?.let { details += "编码 $it" }
    if (track.width != null && track.height != null) details += "${track.width}×${track.height}"
    track.frameRate?.let { details += "${"%.2f".format(it)}fps" }
    track.channelCount?.let { details += "${it}声道" }
    track.sampleRate?.let { details += "${it}Hz" }
    track.language?.takeIf { it.isNotBlank() }?.let { details += it }
    if (track.selected) details += "当前使用"
    if (!track.supported) details += "设备声明不支持"
    return "$type：${details.joinToString(" · ").ifBlank { "已识别" }}"
}

private fun PlaybackKernel.displayName(): String = when (this) {
    PlaybackKernel.MEDIA3 -> "Media3"
}

private fun KernelSelectionReason.displayName(): String = when (this) {
    KernelSelectionReason.DEFAULT -> "新源默认尝试"
    KernelSelectionReason.SOURCE_COMPATIBILITY -> "直播网站兼容模式"
    KernelSelectionReason.LEARNED_PREFERENCE -> "本机上次稳定播放"
    KernelSelectionReason.MANUAL_REOPEN -> "重新打开当前源"
    KernelSelectionReason.FIRST_FRAME_TIMEOUT -> "等待首帧超时"
    KernelSelectionReason.FRAME_STALLED -> "画面停止推进"
    KernelSelectionReason.BUFFERING_TIMEOUT -> "缓冲持续过久"
    KernelSelectionReason.FORMAT_UNSUPPORTED -> "格式不兼容"
    KernelSelectionReason.DECODER_ERROR -> "解码失败"
    KernelSelectionReason.STREAM_ENDED -> "直播流意外结束"
    KernelSelectionReason.OTHER_ERROR -> "当前内核播放失败"
}

private fun StreamDeliveryStrategy.displayName(): String = when (this) {
    StreamDeliveryStrategy.DIRECT -> "直接读取"
    StreamDeliveryStrategy.HLS_PARALLEL_PREFETCH -> "HLS 并行预取"
    StreamDeliveryStrategy.HLS_CACHED_PLAYLIST -> "缓存 HLS 播放列表"
}

private fun StreamDeliveryReason.displayName(): String = when (this) {
    StreamDeliveryReason.DEFAULT -> "当前格式使用普通读取"
    StreamDeliveryReason.PREFETCH_ENABLED -> "并行准备直播分片，降低单连接过慢造成的停顿"
    StreamDeliveryReason.MASTER_PLAYLIST -> "多码率主节目单暂不经过本地预取"
    StreamDeliveryReason.ENCRYPTED_PLAYLIST -> "加密节目单保持原播放器处理"
    StreamDeliveryReason.INITIALIZATION_SEGMENT -> "分段 MP4 保持原播放器处理"
    StreamDeliveryReason.INVALID_MEDIA_PLAYLIST -> "节目单结构不适合本地预取"
    StreamDeliveryReason.PREFETCH_NETWORK_FAILURE -> "预取初始化失败，已回到直接读取"
    StreamDeliveryReason.UNSUPPORTED_CODEC -> "无法确认安全起播位置，已回到直接读取"
    StreamDeliveryReason.UNVERIFIED_BOOTSTRAP -> "未找到完整关键帧起点，已回到直接读取"
    StreamDeliveryReason.BYTE_RANGE_PLAYLIST -> "字节范围节目单暂不经过本地预取"
    StreamDeliveryReason.GAP_PLAYLIST -> "含缺口的节目单暂不经过本地预取"
    StreamDeliveryReason.LOW_LATENCY_PLAYLIST -> "低延迟节目单暂不经过本地预取"
    StreamDeliveryReason.PREFETCH_PENDING -> "已直接起播，本地预取正在后台验证"
}
