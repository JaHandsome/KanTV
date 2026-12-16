package com.kantv.app.catalog

/** Viewer-facing categories, independent of the platform supplying playback. */
object ChannelDirectory {
    val categories = listOf("央视", "卫视", "财经", "体育频道", "少儿频道", "新闻频道", "广东地方", "港澳台", "国际", "教育", "其他地方", "未分类")

    fun category(name: String, originalGroup: String?): String {
        val normalized = name.uppercase().replace(" ", "")
        return when {
            normalized.startsWith("CGTN") -> "国际"
            isCctvChannel(name, normalized) -> "央视"
            ChannelIdentity.knownKey(null, name) in setOf("finance-yicai", "finance-dfcj") -> "财经"
            isSportsChannel(name) -> "体育频道"
            isChildrenChannel(name) -> "少儿频道"
            isNewsChannel(name, normalized, originalGroup) -> "新闻频道"
            name.contains("卫视") || name.contains("衛視") -> "卫视"
            isHongKongMacauTaiwan(name, normalized, originalGroup) -> "港澳台"
            name.contains("教育") || normalized.startsWith("CETV") -> "教育"
            name.startsWith("广东") || originalGroup.orEmpty().contains("广东") ||
                name in setOf("岭南戏曲", "GRTN 生活") -> "广东地方"
            originalGroup.orEmpty().contains("国际") -> "国际"
            originalGroup.orEmpty().contains("地方") -> "其他地方"
            else -> "未分类"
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
        val match = CCTV_NUMBER.find(name) ?: return Int.MAX_VALUE
        val number = match.groupValues[1].toIntOrNull()?.takeIf { it in 0..999_999 } ?: return Int.MAX_VALUE
        return number * 2 + if (match.groupValues[2] == "+") 1 else 0
    }

    private fun isCctvChannel(name: String, normalized: String): Boolean =
        normalized.startsWith("CCTV") || name.startsWith("央视") || name.startsWith("央視") || name.startsWith("中央")

    private fun isHongKongMacauTaiwan(name: String, normalized: String, originalGroup: String?): Boolean =
        normalized.startsWith("TVB") || name.contains("無綫") || name.contains("无綫") ||
            name.contains("无线新闻") || name.contains("無線新聞") || name.contains("无线财经") ||
            name.contains("翡翠") || name.contains("明珠台") || name.contains("凤凰") || name.contains("鳳凰") ||
            originalGroup.orEmpty().contains("港澳台")

    private fun isChildrenChannel(name: String): Boolean =
        name.contains("少儿") || name.contains("少兒") || name.contains("卡通")

    private fun isSportsChannel(name: String): Boolean =
        name.contains("体育") || name.contains("體育")

    private fun isNewsChannel(name: String, normalized: String, originalGroup: String?): Boolean =
        (name.contains("新闻") || name.contains("新聞")) &&
            !isHongKongMacauTaiwan(name, normalized, originalGroup)

    private data class ChannelSortKey(
        val channel: ChannelEntity,
        val categoryIndex: Int,
        val cctv: Int,
    )

    private val CCTV_NUMBER = Regex("^CCTV[- ]?(\\d+)(\\+)?", RegexOption.IGNORE_CASE)
}
