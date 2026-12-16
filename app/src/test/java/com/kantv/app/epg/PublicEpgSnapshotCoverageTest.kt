package com.kantv.app.epg

import com.kantv.app.catalog.ChannelIdentity
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Optional local evidence test; normal builds do not require a downloaded network snapshot. */
class PublicEpgSnapshotCoverageTest {
    @Test fun reportsCurrentPublicSnapshotCoverage() {
        val path = System.getenv("KANTV_EPG_FIXTURE")
        assumeTrue(!path.isNullOrBlank() && File(path).isFile)
        val names = (1..17).map { "CCTV-$it" } + listOf(
            "CCTV-5+", "北京卫视", "江苏卫视", "东方卫视", "浙江卫视", "湖南卫视", "广东卫视",
            "深圳卫视", "山东卫视", "湖北卫视", "安徽卫视", "四川卫视", "辽宁卫视", "天津卫视",
            "重庆卫视", "黑龙江卫视", "江西卫视", "云南卫视", "河南卫视", "河北卫视", "东南卫视",
            "广西卫视", "贵州卫视", "吉林卫视", "陕西卫视", "海南卫视", "山西卫视", "第一财经",
        )
        val channels = names.map { name ->
            EpgChannelRef(name, name, name, identityKey = ChannelIdentity.knownKey(name, name))
        }
        val schedules = File(path!!).inputStream().use { XmlTvParser.parse(it, channels) }
        val unmatched = channels.filterNot { schedules.containsKey(it.channelId) }.map { it.name }
        println(
            "EPG_COVERAGE requested=${channels.size} matched=${schedules.size} " +
                "programmes=${schedules.values.sumOf { it.programmes.size }} unmatched=${unmatched.joinToString("|")}",
        )
        assertTrue("public EPG unexpectedly matched fewer than 30 channels", schedules.size >= 30)
    }
}
