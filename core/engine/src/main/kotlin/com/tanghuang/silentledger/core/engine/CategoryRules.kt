package com.tanghuang.silentledger.core.engine

import com.google.re2j.Pattern
import com.tanghuang.silentledger.core.model.*

object DefaultCategories {
    const val UNCATEGORIZED = "other"
    val all = listOf(
        CategoryDefinition("food", "餐饮", "restaurant", 0xFFED834C, 0),
        CategoryDefinition("drinks", "饮品零食", "coffee", 0xFFC28A56, 1),
        CategoryDefinition("transport", "交通出行", "train", 0xFF438DE1, 2),
        CategoryDefinition("daily", "日用百货", "shopping_basket", 0xFF36A89B, 3),
        CategoryDefinition("shopping", "网购数码", "devices", 0xFF8872CD, 4),
        CategoryDefinition("home", "居家固定", "house", 0xFF74A747, 5),
        CategoryDefinition("health", "医疗健康", "medical_services", 0xFFD85D78, 6),
        CategoryDefinition("entertainment", "娱乐订阅", "movie", 0xFFA561AA, 7),
        CategoryDefinition("travel", "境外旅行", "flight", 0xFF109DA9, 8),
        CategoryDefinition(UNCATEGORIZED, "其他未分类", "category", 0xFF8994A1, 9),
    )
    private val keywords = linkedMapOf(
        "drinks" to "瑞幸 luckin 星巴克 starbucks 库迪 Manner咖啡 咖啡店 蜜雪冰城 奈雪 喜茶 茶百道 茶颜悦色 霸王茶姬 古茗 沪上阿姨 益禾堂 CoCo都可 书亦烧仙草 良品铺子 来伊份 零食很忙 三只松鼠 奶茶",
        "health" to "医院 诊所 卫生院 牙科 口腔门诊 体检 药房 药店 益丰 大参林 老百姓大药房 美年健康 京东健康 阿里健康",
        "transport" to "地铁 公交 乘车码 滴滴出行 滴滴快车 曹操出行 T3出行 高德打车 哈啰 青桔 美团单车 摩拜 出租车 停车 充电桩 高速通行 12306 铁路客票 中石油 中石化 中国石化 中国石油",
        "home" to "房租 物业 水费 电费 燃气 供水 国家电网 南方电网 宽带 话费 中国联通 中国移动 中国电信 互联网电视",
        "entertainment" to "Steam PlayStation Xbox Nintendo Netflix Spotify YouTube ChatGPT OpenAI APPLE.COM/BILL 爱奇艺 腾讯视频 优酷 哔哩哔哩 网易云音乐 QQ音乐 芒果TV 影院 电影 猫眼 淘票票 游戏充值 微信读书",
        "travel" to "携程 去哪儿 同程旅行 飞猪 美团酒店 酒店 民宿 航空 Booking.com Airbnb Agoda Trip.com",
        "daily" to "超市 便利店 便利蜂 全家便利 罗森 7-ELEVEN 711便利 美宜佳 永辉 盒马 山姆 沃尔玛 物美 大润发 胖东来 麦德龙 Costco 叮咚买菜 朴朴 小象超市 菜市场 名创优品 屈臣氏",
        "food" to "美团外卖 饿了么 淘宝闪购 肯德基 麦当劳 KFC 必胜客 汉堡王 萨莉亚 海底捞 乡村基 老乡鸡 沙县 华莱士 兰州拉面 塔斯汀 杨国福 餐饮 食堂 饭店 餐厅 早餐 快餐 面馆 米线 麻辣烫 烤肉 烧烤 火锅 小吃 包子 馄饨 饺子 蛋糕 面包店",
        "shopping" to "淘宝 天猫 京东 拼多多 唯品会 得物 苏宁 闲鱼 抖音商城 快手小店 Amazon 亚马逊 小米商城 华为商城 苹果商店 AppleStore 数码 电子商务",
    ).mapValues { (_, words) -> words.split(' ').map(::normalizeName) }

    internal fun suggest(draft: ParsedTransactionDraft): String {
        if (draft.type != EntryType.EXPENSE) return UNCATEGORIZED
        val key = normalizeName(draft.merchant)
        return keywords.entries.firstOrNull { (_, terms) -> terms.any { key.contains(it) } }?.key
            ?: if (draft.currency != CurrencyCode.CNY) "travel" else UNCATEGORIZED
    }
}

/** Larger priority wins. Ties use id so that backups and replays give the same answer. */
class DefaultCategoryRuleEngine : CategoryRuleEngine {
    override fun categorize(
        draft: ParsedTransactionDraft, userRules: List<CategoryRule>, timezoneOffsetMinutes: Int,
    ): CategoryMatchResult {
        val match = userRules.asSequence().filter { it.enabled && it.deletedAtEpochMs == null }
            .sortedWith(compareByDescending<CategoryRule> { it.priority }.thenBy { it.id })
            .firstOrNull { matches(it, draft, timezoneOffsetMinutes) }
        if (match != null) return CategoryMatchResult(match.targetCategoryId, match.id, match.targetNote)
        val category = DefaultCategories.suggest(draft)
        return CategoryMatchResult(category, null, needsReview =
            category == DefaultCategories.UNCATEGORIZED && draft.type == EntryType.EXPENSE)
    }

    /** Invalid or unsupported expressions are rejected on save; imported bad patterns never crash ingest. */
    fun validate(rule: CategoryRule) {
        require(rule.id.isNotBlank() && rule.targetCategoryId.isNotBlank())
        require(rule.id.length <= 4096 && rule.name.length <= 4096 && rule.targetCategoryId.length <= 4096)
        require(rule.paymentChannelContains.orEmpty().length <= 4096 && rule.targetNote.orEmpty().length <= 16_384)
        require(rule.merchantPattern.length <= 256 && rule.merchantPattern.isNotBlank())
        val start = rule.timeWindowStartMinute
        val end = rule.timeWindowEndMinute
        require((start == null && end == null) || (start != null && start in 0..1439 && end != null && end in 0..1439))
        val min = rule.minAmountCnyFen ?: 0
        require(min >= 0 && (rule.maxAmountCnyFen ?: Long.MAX_VALUE) >= min)
        if (rule.matchMode == MatchMode.REGEX) {
            try {
                pattern(rule)
            } catch (e: com.google.re2j.PatternSyntaxException) {
                throw IllegalArgumentException("Invalid merchant pattern", e)
            }
        }
    }

    private val compiled = object : LinkedHashMap<String, Pattern>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pattern>) = size > 64
    }

    private fun pattern(rule: CategoryRule): Pattern = synchronized(compiled) {
        compiled.getOrPut(rule.merchantPattern) { Pattern.compile(rule.merchantPattern, Pattern.CASE_INSENSITIVE) }
    }

    fun matches(rule: CategoryRule, draft: ParsedTransactionDraft, timezoneOffsetMinutes: Int = 480): Boolean {
        if (draft.type == EntryType.IGNORED || !rule.enabled || rule.deletedAtEpochMs != null ||
            (rule.sourceFilter != null && rule.sourceFilter != draft.sourceType) ||
            !draft.paymentChannel.orEmpty().contains(rule.paymentChannelContains.orEmpty().trim(), ignoreCase = true)
        ) return false
        try {
            validate(rule)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val start = rule.timeWindowStartMinute
        val end = rule.timeWindowEndMinute
        if (start != null && end != null) {
            val t = Math.floorMod(Math.floorDiv(draft.occurredAtEpochMs, 60_000L) + timezoneOffsetMinutes, 1440L).toInt()
            val inside = if (start <= end) t in start..end else t >= start || t <= end
            if (!inside) return false
        }
        val amount = draft.explicitCnyFen ?: if (draft.originalAmountMinor == 0L) 0L else draft.resolveFx().amountCnyFen
        if (amount !in (rule.minAmountCnyFen ?: 0)..(rule.maxAmountCnyFen ?: Long.MAX_VALUE)) return false
        val value = draft.merchant.trim()
        val needle = rule.merchantPattern.trim()
        return when (rule.matchMode) {
            MatchMode.CONTAINS -> value.contains(needle, ignoreCase = true)
            MatchMode.EXACT -> value.equals(needle, ignoreCase = true)
            MatchMode.REGEX -> pattern(rule).matcher(value.take(1024)).find()
        }
    }

    fun previewCount(rule: CategoryRule, history: Iterable<ParsedTransactionDraft>, timezoneOffsetMinutes: Int = 480) =
        history.count { matches(rule, it, timezoneOffsetMinutes) }

    /** A subsequent quick edit of the same matcher updates that rule in place.
     * The reserved ID sorts before the UUIDs emitted by older versions at equal priority. */
    fun fromEntry(
        entry: LedgerEntry,
        pattern: String = entry.merchant,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): CategoryRule {
        val needle = pattern.trim()
        require(SourceType.entries.none { it.fallbackMerchant() == needle }) { "平台默认名称不能用于一键商户规则" }
        val mode = if (needle == entry.merchant.trim()) MatchMode.EXACT else MatchMode.CONTAINS
        return CategoryRule(
            id = "!quick-" + stableFingerprint(mode.name, needle.lowercase()),
            name = needle, merchantPattern = needle, matchMode = mode,
            targetCategoryId = entry.categoryId, createdAtEpochMs = nowEpochMs,
        ).also(::validate)
    }
}
