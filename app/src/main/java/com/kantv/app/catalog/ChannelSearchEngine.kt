package com.kantv.app.catalog

enum class ChannelSearchPreset(val label: String) {
    ALL("全部"),
    HONG_KONG("香港"),
    UHD_4K("4K"),
    CCTV("央视"),
    SATELLITE("卫视"),
    GUANGDONG("广东"),
}

enum class SearchMatchReason { EXACT_OR_PREFIX, PINYIN_INITIALS, ALIAS, CONTAINS, PROGRAMME, PRESET }

data class ChannelSearchItem(
    val channel: ChannelEntity,
    val category: String,
    val qualityBadge: String? = null,
    val currentProgramme: String? = null,
    /** 当前已应用订阅中属于该频道的别名。 */
    val aliases: List<String> = emptyList(),
)

data class ChannelSearchHit(
    val item: ChannelSearchItem,
    val reason: SearchMatchReason,
    val matchedProgramme: String? = null,
)

/** 对已按目录顺序排列的快照检索。只筛选、排序，不合并频道。 */
object ChannelSearchEngine {
    fun search(
        items: List<ChannelSearchItem>,
        query: String,
        preset: ChannelSearchPreset = ChannelSearchPreset.ALL,
    ): List<ChannelSearchHit> {
        val key = PinyinInitials.normalize(query)
        if (query.isNotBlank() && key.isEmpty()) return emptyList()
        val numeric = key.isNotEmpty() && key.all(Char::isDigit)
        val useInitials = key.any { it in 'A'..'Z' }
        return items.mapNotNull { item ->
            val name = PinyinInitials.normalize(item.channel.name)
            if (!matchesPreset(item, name, preset)) return@mapNotNull null
            val reason = when {
                key.isEmpty() -> SearchMatchReason.PRESET
                name.startsWith(key) || numeric && name.hasNumberPrefix(key) -> SearchMatchReason.EXACT_OR_PREFIX
                useInitials && key !in name && key in PinyinInitials.fromNormalized(name) ->
                    SearchMatchReason.PINYIN_INITIALS
                item.aliases.any { matchesText(it, key, numeric, useInitials) } -> SearchMatchReason.ALIAS
                !numeric && key in name -> SearchMatchReason.CONTAINS
                item.currentProgramme != null && matchesText(item.currentProgramme, key, numeric, useInitials) ->
                    SearchMatchReason.PROGRAMME
                else -> return@mapNotNull null
            }
            ChannelSearchHit(item, reason, item.currentProgramme.takeIf { reason == SearchMatchReason.PROGRAMME })
        }.sortedBy { it.reason }
    }

    // 屏幕上逐位输入台号，5 可以匹配 5+，但不会匹配 15。
    private fun String.hasNumberPrefix(key: String): Boolean = indices.any { index ->
        (index == 0 || !this[index - 1].isDigit()) && startsWith(key, index)
    }

    private fun matchesText(text: String, key: String, numeric: Boolean, useInitials: Boolean): Boolean {
        val value = PinyinInitials.normalize(text)
        if (numeric) return value.hasNumberPrefix(key)
        return key in value || useInitials && key in PinyinInitials.fromNormalized(value)
    }

    private fun matchesPreset(item: ChannelSearchItem, name: String, preset: ChannelSearchPreset): Boolean {
        if (preset == ChannelSearchPreset.ALL) return true
        val group = PinyinInitials.normalize(item.category)
        val original = PinyinInitials.normalize(item.channel.groupTitle.orEmpty())
        return when (preset) {
            ChannelSearchPreset.ALL -> true
            ChannelSearchPreset.HONG_KONG ->
                "香港" in group || "香港" in original || isHongKong(name) ||
                    item.aliases.any { isHongKong(PinyinInitials.normalize(it)) }
            ChannelSearchPreset.UHD_4K ->
                "4K" in name || "8K" in name || "4K" in group || "4K" in original ||
                    item.qualityBadge.orEmpty().let { it.startsWith("4K", true) || it.startsWith("8K", true) }
            ChannelSearchPreset.CCTV ->
                name.startsWith("CCTV") || name.startsWith("中央") || name.startsWith("央视") || group == "央视"
            ChannelSearchPreset.SATELLITE -> "卫视" in name || group == "卫视"
            ChannelSearchPreset.GUANGDONG ->
                "广东" in group || "广东" in original || guangdongPrefixes.any(name::startsWith)
        }
    }

    // “港澳台”本身不能区分地区，台湾 TVBS 也不能按 TVB 归类。
    private fun isHongKong(name: String): Boolean =
        (name.startsWith("TVB") && !name.startsWith("TVBS")) || hongKongMarkers.any(name::contains)

    private val hongKongMarkers = listOf(
        "香港", "翡翠", "明珠台", "无线新闻", "无线财经", "有线新闻", "港台电视", "凤凰",
        "星河", "天映", "星影", "RTHK", "HOY", "VIU", "NOW新闻",
    )
    private val guangdongPrefixes = listOf(
        "广东", "广州", "深圳", "珠江", "大湾区", "岭南", "GRTN", "GDTV", "珠海", "佛山", "东莞", "中山",
        "惠州", "汕头", "江门", "湛江", "茂名", "肇庆", "梅州", "汕尾", "河源", "阳江", "清远", "潮州",
        "揭阳", "云浮", "韶关",
    )
}
