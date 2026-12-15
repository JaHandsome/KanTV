package com.kantv.app.catalog

/** 电视目录与节目标题中的常用字。未收录的字保留原文，避免跨字误匹配。 */
object PinyinInitials {
    private val initials = listOf(
        "A奥安岸案澳爱阿鞍",
        "B不丙伯保八兵冰别包北半博吧坝埠壁奔宝宾巴布把报搏播暴本杯标榜毕波滨爸版班白百蚌贝边闭亳埗飙",
        "C乘产传充出创厨吃唱场城宠察崇川常彩愁成才承操昌春晨朝村楚残池沧滁潮翠藏词诚财赤超车辰郴长餐",
        "D丁东丹代典冬到动单地多大定对岛底店度弟德打档点电的第等读蹈达迪递道郸都钓队顶儋",
        "E二俄儿尔恩洱鄂",
        "F付佛凡凤分发坊夫妇富封峰房抚方服汾法浮父番福繁肥访费阜防非风飞翡",
        "G光公共关冈冠功古告固国岗广感故更果根桂歌港甘股观规贡购贵赣郭高莞",
        "H会凰化华合后呼和哈喝回好宏幻很徽怀惠护杭欢汉河活浩海淮湖滑灰环画皇红航花荷菏葫虎衡话贺辉邯韩鹤黄黑嬛寰浒",
        "J九交京今佳假健军决击剧加劲吉嘉基境姐季家尖局建径技揭教旧晋景极架棘江津济焦甲界疆竞精级纪经结节荆见角解警计记讲近酒金锦镜间际集靖鸡",
        "K克刊卡口喀客康开快昆狂看科空课跨酷铿",
        "L两临丽乐了亮伦六兰凉利力勒历吕啦娄岭廊录律拉旅来林柳栗梁楞楼洛流浪灵犁狼琅理立篮罗老聊联芦荔莉莱莲蓝论路辽连郎里量陇陵隆零鲁龙泸漯",
        "M么们免名妙密幕明曼木末梅梦母每毛民没漫牡玛目眉码秒绵美苗茂萌蒙门闽马",
        "N你内农南哪女宁年怒拿淖男纳脑诺那",
        "O欧",
        "P乒乓佩匹品屏平披拍排攀普朋澎烹片牌盘破莆萍葡评跑频濮",
        "Q七丘亲全券前区千去奇庆强情拳曲期权棋气汽泉清潜球秋秦起趣迁钦青黔齐荃衢锵",
        "R人仁如容扰日热然融饶饪",
        "S三上世事什十双史商善四声实室宿少尚山市师式手数斯施时是朔术松树森水汕沈沙深生石社神索绍绥肃舌色苏萨视设识诗说谁赛速遂邵陕随韶顺食饰首",
        "T他体台同吐听唐团坛堂塔天太头她它屯庭廷投挑探推桃泰潭特田童脱萄谈跳透通铁铜题",
        "W万为乌五勿午卫吴吾味围坞外威尾往我文无晚望梧武汪温渭湾潍物王玩纬维网舞芜问闻",
        "X下乡仙休侠信兄兴刑厦向咸喜夏姓媳孝学宣宵小峡席幸徐心忻性息悬想戏新星晰消湘溪熊熙现相秀笑线续行襄西讯许象选邢锡闲限雄雪香炫",
        "Y一与业义乙也云亚伊优余依元养医原友右咏园堰壹夜央娱宇宜岩岳峪延彦影忆意扬掖易映月有榆永沂泳洋游源演烟牙玉疑益盐移粤约羊羽耀育舆艺苑英营言语谊豫运远遗野银阳院雅音预鱼鸭鹰琊",
        "Z专中主之仔住作侦做再则周嘴在子字孜宅州左庄张彰忠怎总战振斩族早昭最枝枣株桌正治注泽洲浙淄湛漳照猪珠甄直真着祖竹组综职肇自致舟芝装证质资走足踪这追遵郑重镇驻圳",
    ).let { rows ->
        buildMap {
            for (row in rows) {
                for (index in 1 until row.length) put(row[index], row.first())
            }
        }
    }

    // 仅扩充检索词，不改变频道归因使用的繁简规则。
    private val searchCharacters = listOf(
        "開开 聯联 長长 慶庆 廈厦 爾尔 瀋沈 陽阳 瀘泸 蘭兰 濱滨 鄭郑 濰潍 蘆芦 莊庄 島岛",
        "橋桥 麥麦 鳴鸣 烏乌 鎖锁 嶺岭 寬宽 後后 雜杂 頭头 愛爱 傳传 羅罗 賽赛 響响 聲声",
        "婦妇 話话 邊边 總总 級级 來来 貓猫 詩诗 調调 歲岁 戰战 奧奥 飛飞 對对 熱热 見见",
        "興兴 遠远 漢汉 創创 難难 麗丽 連连 燈灯 夢梦 庫库 觀观 雙双 遞递 帶带 檔档 紹绍",
        "隊队 歷历 壓压 輪轮 臨临 種种 獎奖 劍剑 這这 書书 飲饮 魚鱼 攜携 韻韵 黃黄 壽寿",
        "禮礼 爭争 記记 說说 喚唤 壯壮 勝胜 罷罢 尋寻 輝辉 賀贺 選选 閉闭 緯纬",
    ).flatMap { it.split(' ') }.associate { it[0] to it[1] }

    internal fun normalize(value: String): String = buildString(value.length) {
        for (char in TraditionalToSimplified.convert(value)) {
            val folded = when (char) {
                in '！'..'～' -> char - 0xfee0
                else -> searchCharacters[char] ?: char
            }
            if (folded.isLetterOrDigit() || folded == '+') append(folded.uppercaseChar())
        }
    }

    fun of(value: String): String = fromNormalized(normalize(value))

    internal fun fromNormalized(value: String): String = buildString(value.length) {
        value.forEachIndexed { index, char ->
            val next = value.getOrNull(index + 1)
            val previous = value.getOrNull(index - 1)
            val initial = when {
                char == '重' && next == '庆' -> 'C'
                char == '长' && next == '大' -> 'Z'
                char == '乐' && previous == '音' -> 'Y'
                char == '行' && (previous == '银' || next == '情') -> 'H'
                char == '朝' && next == '闻' -> 'Z'
                char == '藏' && (previous == '西' || next == '语') -> 'Z'
                else -> initials[char] ?: char
            }
            append(initial)
        }
    }
}
