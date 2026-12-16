package com.kantv.app.ui

import com.kantv.app.playback.OfficialWebChannelCatalog
import com.kantv.app.playback.OfficialWebProvider
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.RouteSourceKind
import com.kantv.app.playback.SupportedWebLivePage

/** 两个播放宿主共用。只显示已知官网名、来源序号与白名单画质。 */
internal object ChannelSourceLabels {
    private val badge = Regex("""(?:4K|1080p|720p|SD)(?: · [1-9][0-9]*fps)?""")

    fun labelsForRequests(requests: List<PlaybackRequest>, activeUri: String? = null): List<String> {
        // Gecko 打开的是目录规范地址，去重后保留的 Hub 请求仍使用服务端原地址。
        val activePage = activeUri?.let { SupportedWebLivePage.from(it) }?.url
        var hub = 0
        var imported = 0
        return requests.map { request ->
            val page = SupportedWebLivePage.from(request.uri)
            val label = when {
                page != null -> officialLabel(page)
                request.uri in OfficialWebChannelCatalog.retiredOfficialUrls -> "央视官网"
                request.routeSourceKind == RouteSourceKind.HUB -> {
                    val quality = request.mediaLabel?.takeIf(badge::matches)
                    "线路 ${++hub}" + (quality?.let { " · $it" } ?: "")
                }
                else -> "自定义线路 ${++imported}"
            }
            if (request.uri == activeUri || (activePage != null && page?.url == activePage)) "✓ $label" else label
        }
    }

    /** Formats the currently playing candidate using its real 1-based position across the active lineup. */
    fun activeLabelForRequest(
        request: PlaybackRequest,
        sourceIndex: Int,
        sourceCount: Int,
    ): String {
        val page = SupportedWebLivePage.from(request.uri)
        if (page != null) return officialLabel(page)
        if (request.uri in OfficialWebChannelCatalog.retiredOfficialUrls) return "央视官网"
        val ordinal = sourceIndex.coerceAtLeast(1)
        val position = if (sourceCount > 1) "$ordinal / $sourceCount" else "$ordinal"
        return if (request.routeSourceKind == RouteSourceKind.HUB) {
            val quality = request.mediaLabel?.takeIf(badge::matches)
            "线路 $position" + (quality?.let { " · $it" } ?: "")
        } else {
            "自定义线路 $position"
        }
    }

    private fun officialLabel(page: SupportedWebLivePage): String = when (page.provider) {
        OfficialWebProvider.CCTV -> "央视官网"
        OfficialWebProvider.YANGSHIPIN -> "央视频"
        OfficialWebProvider.YICAI -> "第一财经官网（可能需要登录）"
        OfficialWebProvider.GDTV -> "广东荔枝网"
        OfficialWebProvider.REGIONAL -> "${page.name}官网"
        OfficialWebProvider.TVB_RESOLVED -> "TVB 官网"
    }
}
