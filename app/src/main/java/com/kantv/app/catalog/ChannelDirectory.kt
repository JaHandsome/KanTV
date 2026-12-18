package com.kantv.app.catalog

/** Viewer-facing categories, independent of the platform supplying playback. */
object ChannelDirectory {
    val categories = listOf("央视", "卫视", "广东", "港澳台", "未分类")

    private val serverGroupTitles = mapOf(
        "📺央视CCTV" to "央视",
        "📶省级卫视" to "卫视",
        "☘️广东频道" to "广东",
        "🌊港澳台" to "港澳台",
    )
    private val guangdongPrefixes = listOf("广东", "广州", "岭南戏曲", "南方影视", "南方经视", "南方少儿")
    private val hongKongMacauTaiwanKeywords = listOf(
        "TVB", "无线新闻", "无线财经", "翡翠", "明珠台", "凤凰",
        "HOY", "港台电视", "RTHK", "星河", "东森", "纬来",
        "香港", "澳门", "VIUTV", "三立", "NOW新闻", "有线新闻",
        "靖天", "中天", "天映", "公视", "民视", "台视",
    )

    fun category(name: String, originalGroup: String?): String {
        val normalized = TraditionalToSimplified.convert(name).uppercase().replace(" ", "")
        return when {
            normalized.startsWith("CCTV") || normalized.startsWith("央视") || normalized.startsWith("中央") -> "央视"
            hongKongMacauTaiwanKeywords.any { normalized.contains(it) } -> "港澳台"
            ChannelIdentity.knownKey(null, normalized) == "finance-yicai" || normalized.contains("卫视") -> "卫视"
            guangdongPrefixes.any { normalized.startsWith(it) } -> "广东"
            else -> serverGroupTitles[originalGroup?.trim()] ?: "未分类"
        }
    }

    fun category(channel: ChannelEntity): String = category(channel.name, channel.groupTitle)

    fun ordered(channels: List<ChannelEntity>): List<ChannelEntity> =
        channels.map { channel ->
            ChannelSortKey(
                channel = channel,
                categoryIndex = categories.indexOf(category(channel)),
                cctv = cctvOrder(channel.name),
            )
        }.sortedWith(compareBy({ it.categoryIndex }, { it.cctv }, { it.channel.position }))
            .map { it.channel }

    private fun cctvOrder(name: String): Int {
        // Dedicated UHD services follow CCTV17 in the server lineup.
        if (name.equals("CCTV4K", ignoreCase = true) || name.equals("CCTV8K", ignoreCase = true)) {
            return Int.MAX_VALUE
        }
        val match = CCTV_NUMBER.find(name) ?: return Int.MAX_VALUE
        val number = match.groupValues[1].toIntOrNull()?.takeIf { it in 0..999_999 } ?: return Int.MAX_VALUE
        return number * 2 + if (match.groupValues[2] == "+") 1 else 0
    }

    private data class ChannelSortKey(
        val channel: ChannelEntity,
        val categoryIndex: Int,
        val cctv: Int,
    )

    private val CCTV_NUMBER = Regex("^CCTV[- ]?(\\d+)(\\+)?", RegexOption.IGNORE_CASE)
}
