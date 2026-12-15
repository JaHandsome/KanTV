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
                    "频道枢纽 ${++hub}" + (quality?.let { " · $it" } ?: "")
                }
                else -> "自添来源 ${++imported}"
            }
            if (request.uri == activeUri || (activePage != null && page?.url == activePage)) "✓ $label" else label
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
