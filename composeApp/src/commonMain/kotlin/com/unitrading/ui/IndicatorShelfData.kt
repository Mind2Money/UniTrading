package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.IndicatorPane
import com.unitrading.chart.indicatorTitle
import com.unitrading.chart.pine.LICENSED_PINE
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant

internal enum class IndicatorTab(val zh: String, val en: String, val tag: String, val icon: String) {
    MINE("我的指标", "My indicators", "mine", "FolderOpen"),
    FAV("我的收藏", "Favorites", "favorites", "Star"),
    RECENT("最近使用", "Recent", "recent", "History"),
    CHART("当前图表", "On chart", "chart", "Layers3"),
    BUILTIN("内置指标", "Built-in", "built-in", "ChartCandlestick"),
    PINE("开源 Pine", "Open Pine", "pine", "CodeXml"),
    COMMUNITY("社区指标", "Community", "community", "UsersRound"),
    LIBS("Pine 依赖库", "Pine libraries", "pine-library", "LibraryBig");

    fun title(en: Boolean) = if (en) this.en else zh
}

internal data class IndicatorItem(
    val id: String, val title: String, val type: IndicatorTab,
    val kind: String = "plain", val where: String = "", val description: String = "",
    val badge: String = "", val author: String = "", val category: String = "", val license: String = "",
    val origin: String = "", val version: String = "", val lastUsed: String = "", val locked: Boolean = false,
    val keywords: String = "", val favorite: Boolean = false, val pinned: Boolean = false,
    val saved: SavedPineIndicator? = null, val pack: PineIndicatorPack.Entry? = null, val listing: Listing? = null,
    val chart: IndicatorConfig? = null, val lib: String? = null, val native: IndicatorKind? = null,
    val key: String = id,
)

private val separators = Regex("""[\s._\-·/]+""")
private fun normalize(value: String) = value.lowercase().replace(separators, "")
private val overlay = Regex("""\boverlay\s*=\s*true\b""")
private val pineVersion = Regex("""(?m)^\s*//@version\s*=\s*(\d+)""")
private val shortDescription = Regex("""(?m)^\s*//\s*@description\s+(.+)""")
private val firstItems = listOf("exponential-moving-average", "simple-moving-average", "volume-weighted-average-price",
    "bollinger-bands", "moving-average-convergence-divergence", "relative-strength-index", "average-true-range")

private fun previewKind(label: String): String = with(label.lowercase()) {
    when {
        "smt" in this -> "smt"
        "gap" in this || "缺口" in this || "fvg" in this -> "gap"
        "profile" in this || "成交量分布" in this -> "profile"
        "vwap" in this || "通道" in this || "band" in this -> "bands"
        "orb" in this || "区间" in this -> "levels"
        "atr" in this || "trend" in this -> "trend"
        "cvd" in this || "macd" in this || "rsi" in this -> "momentum"
        "量" in this || "vol" in this -> "volume"
        "均线" in this || "ema" in this -> "ma"
        else -> "plain"
    }
}

internal class IndicatorCatalog(
    settings: IndicatorLibrarySettings, private val state: ShelfState, entries: List<PineIndicatorPack.Entry>,
    listings: List<Listing>, chart: List<IndicatorConfig>, private val hashes: Map<String, String>, private val english: Boolean,
) {
    fun t(zh: String, en: String) = if (english) en else zh
    private fun pane(main: Boolean) = if (main) t("主图", "Overlay") else t("副图", "Pane")
    private val categories = listOf("趋势", "震荡", "波动", "量价", "结构")
        .zip(listOf("Trend", "Oscillators", "Volatility", "Volume", "Structure")).associate { it.first to t(it.first, it.second) }
    private val origins = listOf(t("我创建的", "Created"), t("已导入", "Imported"), t("社区保存", "Community"))
    private val access = listOf(t("公开", "Open"), t("加密", "Protected"), t("邀请制", "Invite only"))
    private val zone = TimeZone.currentSystemDefault()
    private val now = Clock.System.now()
    private fun last(key: String): String {
        val stamp = state.recent[key] ?: return ""
        val age = (now.toEpochMilliseconds() - stamp) / 60_000L
        if (age < 1) return t("刚刚", "Just now")
        if (age < 60) return t("$age 分钟前", "$age min ago")
        val used = Instant.fromEpochMilliseconds(stamp).toLocalDateTime(zone)
        val clock = used.time.toString().take(5)
        val days = now.toLocalDateTime(zone).date.toEpochDays() - used.date.toEpochDays()
        return when (days.toInt()) {
            0 -> t("今天 $clock", "Today $clock")
            1 -> t("昨天 $clock", "Yesterday $clock")
            else -> t("${used.month.ordinal + 1} 月 ${used.day} 日", used.date.toString())
        }
    }

    private val personal = settings.scripts.map { script ->
        val origin = state.origins[script.id].orEmpty()
        val id = "mine-${script.id}"
        val version = pineVersion.find(script.source)?.groupValues?.get(1)?.let { "Pine v$it" } ?: "Pine"
        IndicatorItem(id, script.title, IndicatorTab.MINE, previewKind(script.title), pane(overlay.containsMatchIn(script.source)),
            description = shortDescription.find(script.source)?.groupValues?.get(1)?.trim()?.take(300).orEmpty(),
            badge = version, origin = origins[when { origin == "paste" -> 0; origin.startsWith("community-") -> 2; else -> 1 }],
            version = version, lastUsed = last(id), favorite = script.favorite, pinned = id in state.pinned, saved = script)
    }
    private val volume = IndicatorItem("volume", t("成交量", "Volume"), IndicatorTab.BUILTIN, "volume", pane(true),
        badge = IndicatorTab.BUILTIN.title(english), author = "UniTrading", category = categories.getValue("量价"),
        keywords = "VOL Volume 成交量", favorite = IndicatorKind.VOLUME in settings.favorites, native = IndicatorKind.VOLUME)
    private val bundled = (entries.map { entry ->
        val label = shelfLabels[entry.id]
        val type = if (entry.isBuiltIn) IndicatorTab.BUILTIN else IndicatorTab.PINE
        val title = if (english || label == null) entry.title else label.zh +
            if (entry.shortTitle != entry.title && entry.shortTitle.length <= 12) " · ${entry.shortTitle}" else ""
        IndicatorItem("pack-${entry.id}", title, type, label?.kind ?: "plain", label?.let { pane(it.overlay) }.orEmpty(),
            description = if (entry.title != title) entry.title else "", badge = type.title(english), author = label?.author.orEmpty(),
            category = categories[label?.category].orEmpty(), license = entry.license, version = entry.version.orEmpty(),
            keywords = "${entry.title} ${entry.shortTitle} ${label?.zh.orEmpty()}",
            favorite = entry.id in settings.bundledPineFavorites, pack = entry)
    } + volume).sortedBy { item ->
        if (item.native != null) 3 else firstItems.indexOf(item.pack?.id).let { if (it < 0) 99 else it }
    }
    private val remote = listings.map { entry ->
        val key = "community-${entry.id}"
        IndicatorItem(key, entry.title, IndicatorTab.COMMUNITY, previewKind(entry.title),
            badge = access[when (entry.access) { "open" -> 0; "protected" -> 1; else -> 2 }],
            author = entry.author, favorite = entry.id in state.favoriteReferences,
            locked = entry.access == "invite" && !entry.allowed && !entry.mine, listing = entry,
            keywords = "UT:s${entry.id}", lastUsed = last(key))
    }
    private val libraries = settings.pineLibraries.keys.sorted().map { path ->
        IndicatorItem("lib-$path", path, IndicatorTab.LIBS, author = path.substringBefore('/'), badge = "Pine", lib = path)
    }
    private val mine = personal + remote.filter { it.listing!!.id in state.savedReferences }.map {
        it.copy(type = IndicatorTab.MINE, origin = origins[2], pinned = it.key in state.pinned)
    }
    private val all = personal + bundled + remote + libraries
    private val instances = chart.map { config ->
        val text = config.pineSource.orEmpty()
        val base = when {
            config.kind == IndicatorKind.VOLUME -> volume
            config.kind != IndicatorKind.PINE -> null
            text.startsWith(LICENSED_PINE) -> remote.find { it.listing?.id == text.removePrefix(LICENSED_PINE).toLongOrNull() }
            else -> personal.find { it.saved?.source == text } ?: bundled.find { it.pack != null && it.pack.sha256 == hashes[config.id] }
        }
        val id = "chart-${config.id}"
        val instance = base ?: IndicatorItem(id, config.indicatorTitle(), IndicatorTab.CHART, previewKind(config.indicatorTitle()),
            if (text.startsWith(LICENSED_PINE)) "" else pane(if (text.isEmpty()) config.kind.pane == IndicatorPane.OVERLAY
                else overlay.containsMatchIn(text)), badge = if (text.startsWith(LICENSED_PINE)) access[1] else "")
        instance.copy(id = id, chart = config, where = if (config.kind == IndicatorKind.VOLUME) pane(config.volumeOnPrice) else instance.where)
    }
    private val byTab = mapOf(
        IndicatorTab.MINE to mine.sortedByDescending { it.pinned },
        IndicatorTab.FAV to all.filter { it.favorite },
        IndicatorTab.RECENT to all.filter { it.key in state.recent }.sortedByDescending { state.recent[it.key] },
        IndicatorTab.CHART to instances,
        IndicatorTab.BUILTIN to bundled.filter { it.type == IndicatorTab.BUILTIN },
        IndicatorTab.PINE to bundled.filter { it.type == IndicatorTab.PINE },
        IndicatorTab.COMMUNITY to remote,
        IndicatorTab.LIBS to libraries,
    )
    val counts = byTab.filterKeys { it in setOf(IndicatorTab.MINE, IndicatorTab.FAV, IndicatorTab.BUILTIN, IndicatorTab.PINE, IndicatorTab.CHART) }
        .mapValues { it.value.size }
    fun active(item: IndicatorItem) = item.chart ?: instances.firstOrNull {
        it.key == item.key || state.origins[it.saved?.id] == item.key ||
            (item.pack != null && hashes[it.chart?.id] == item.pack.sha256)
    }?.chart
    fun savedId(item: IndicatorItem) = mine.firstOrNull {
        state.origins[it.saved?.id] == item.key || it.key == item.key
    }?.id

    fun browse(tab: IndicatorTab, query: String, filter: String, order: Int): Pair<List<String>, List<IndicatorItem>> {
        val mode = tab.takeIf { query.isBlank() }
        val items = if (mode != null) byTab.getValue(mode) else {
            val words = query.trim().split(Regex("""\s+""")).map(::normalize)
            all.filter { item ->
                val index = normalize(listOf(item.title, item.author, item.keywords, item.category, item.where,
                    item.license, item.origin, item.badge, item.id).joinToString(" "))
                words.all { it in index }
            }.sortedByDescending { normalize(it.pack?.shortTitle ?: it.title) == normalize(query) }
        }
        val options = when (mode) {
            null -> items.map { it.type.title(english) }.distinct()
            IndicatorTab.MINE -> origins
            IndicatorTab.COMMUNITY -> access
            IndicatorTab.PINE, IndicatorTab.BUILTIN -> categories.values.filter { c -> items.any { it.category == c } }
            IndicatorTab.LIBS -> emptyList()
            else -> listOf(pane(true), pane(false))
        }
        val selected = if (filter !in options) items else items.filter { filter == when (mode) {
            null -> it.type.title(english)
            IndicatorTab.MINE -> it.origin
            IndicatorTab.COMMUNITY -> it.badge
            IndicatorTab.PINE, IndicatorTab.BUILTIN -> it.category
            else -> it.where
        } }
        return options to when (order) {
            1 -> selected.sortedByDescending { state.recent[it.key] }
            2 -> selected.sortedBy { it.title.lowercase() }
            3 -> selected.sortedByDescending { it.favorite }
            else -> selected
        }
    }
}
