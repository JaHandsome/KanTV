package com.kantv.app.catalog

import java.net.URI

data class ScrubResult(val removedChannelIds: Set<String>)

/** Old catalogues also contain unmarked, manually imported pages and empty Hub rows. */
internal object RetiredOfficialWebCleanup {
    const val REVISION = "1"

    private val webPageHosts = setOf(
        "yangshipin.cn", "www.yangshipin.cn",
        "gdtv.cn", "www.gdtv.cn",
        "yicai.com", "www.yicai.com",
        "tv.cctv.com",
        "news.tvb.com",
        "rthk.hk", "www.rthk.hk",
        "news.now.com",
        "tdm.com.mo", "www.tdm.com.mo",
        "news.ebc.net.tw",
        "news.cts.com.tw",
        "news.pts.org.tw",
        "ctitv.com.tw", "www.ctitv.com.tw",
        "news.tvbs.com.tw",
    )

    private val directMediaExtensions = setOf(".m3u8", ".mpd", ".ts", ".flv", ".m4s")

    fun matches(url: String): Boolean {
        // Parse authority + path without rejecting malformed queries/fragments so a retired page URL
        // cannot slip past via invalid syntax, while real CDN subdomains or direct stream files survive.
        val stripped = url.trim().substringBefore('?').substringBefore('#')
        val afterScheme = stripped.substringAfter("//", "")
        if (afterScheme.isEmpty()) return false
        val pathStart = afterScheme.indexOfAny(charArrayOf('/', '\\'))
        val authority = (if (pathStart >= 0) afterScheme.substring(0, pathStart) else afterScheme)
            .substringAfterLast('@')
        if (authority.isEmpty()) return false
        val path = if (pathStart >= 0) afterScheme.substring(pathStart).lowercase() else ""
        if (directMediaExtensions.any(path::endsWith)) return false
        val decoded = runCatching { URI("//$authority").authority }.getOrNull() ?: authority
        val host = decoded.substringBefore(':').trimEnd('.').lowercase()
        return host in webPageHosts
    }

    fun retired(source: CatalogSource): Boolean = source.official || matches(source.url)

    fun changes(snapshot: CatalogSnapshot): CatalogChanges {
        val retained = snapshot.rows.mapNotNull { row ->
            val sources = row.sources.filterNot(::retired)
            if (sources.isEmpty()) null else row.copy(sources = sources)
        }
        // A migration must not merge identities, renumber positions or resolve aliases.
        return snapshot.changes(retained, aliases = null, dedupe = false)
    }
}
