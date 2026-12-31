package com.unitrading.cloud

import com.unitrading.app.ChartPreferences
import kotlinx.serialization.json.*
import java.io.*
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Windows community v5: a single selected tab travels as main, never the broker's store. */
internal data class CloudArchive(val flags: Int, val files: Map<String, String>) {
    companion object {
        const val LIMIT = 8 * 1024 * 1024
        const val MAX = 48 * 1024 * 1024
        const val PREF = "chart-v1.json"
        private const val VIEWS = "chart-views-v1.json"
        val json = Json { ignoreUnknownKeys = true }
        val name = Regex("[\\p{L}\\p{N} _+.()（）-]{1,48}")
        private val core = Regex("(chart-([a-f0-9]{2})+-)?((chart|indicators|chart-views|chart-drawing-tools|chart-drawings|chart-object-layers)-v1|chart-drawing-image-[a-zA-Z0-9_-]+)\\.json")
        private val library = setOf("indicator-library-v1.json", "chart-templates-v1.json")
        private val theme = setOf("market-watch-v1.json", "theme-v1.json")
        fun allowed(key: String, flags: Int) = key.length <= 240 &&
            (key.matches(core) || (flags and 1 != 0 && key in library) || (flags and 2 != 0 && key in theme))
        private fun hash(bytes: ByteArray, length: Int) = MessageDigest.getInstance("SHA-256").run {
            update(bytes, 0, length)
            digest()
        }
        fun decode(bytes: ByteArray): CloudArchive {
            require(bytes.size in 37..LIMIT)
            val end = bytes.size - 32
            require(bytes.decodeToString(0, 4) in setOf("UTL2", "UTL3"))
            require(MessageDigest.isEqual(hash(bytes, end), bytes.copyOfRange(end, bytes.size)))
            DataInputStream(GZIPInputStream(ByteArrayInputStream(bytes, 4, end - 4))).use { input ->
                val flags = input.readInt()
                val count = input.readInt()
                require(flags in 0..3 && count in 1..2000)
                val files = sortedMapOf<String, String>(String.CASE_INSENSITIVE_ORDER)
                var left = MAX
                repeat(count) {
                    val key = input.readUTF()
                    val size = input.readInt()
                    require(allowed(key, flags) && size in 1..left && key !in files)
                    left -= size
                    val text = ByteArray(size).also(input::readFully).decodeToString(throwOnInvalidSequence = true)
                    json.parseToJsonElement(text)
                    files[key] = text
                }
                require(input.read() == -1 && PREF in files)
                return CloudArchive(flags, files)
            }
        }
        private fun scoped(id: String) = "chart-" + id.encodeToByteArray().joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2, '0')
        } + "-"
        private fun cell(id: String, from: String, to: String): String? {
            if (from == id) return to
            val prefix = if (from == "main") "split" else from + "s"
            val index = id.removePrefix(prefix)
            if (index == id || index.isEmpty() || !index.all { it in '0'..'9' }) return null
            return (if (to == "main") "split" else to + "s") + index
        }
        // Embedded order-flow indicators and drawings have their own per-cell controller.
        private fun toolCell(id: String, from: String, to: String): String? {
            if (!id.startsWith("orderflow-")) return cell(id, from, to)
            val raw = id.removePrefix("orderflow-").substringBefore('-')
            if (id != "orderflow-$raw-$raw") return null
            return cell(raw, from, to)?.let { "orderflow-$it-$it" }
        }
        private val scopedName = Regex("chart-([a-f0-9]+)-(.+)")
        private fun move(key: String, from: String, to: String): String? {
            val match = scopedName.matchEntire(key)
            val (id, tail) = if (match == null) {
                if (key !in setOf("indicators-v1.json","chart-drawings-v1.json","chart-object-layers-v1.json")
                    && !key.startsWith("chart-drawing-image-")) return null
                "main" to key
            } else {
                val hex = match.groupValues[1]
                ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
                    .decodeToString(throwOnInvalidSequence = true) to match.groupValues[2]
            }
            val next = toolCell(id, from, to) ?: run {
                val prefix = listOf("drawing-sync-layout-", "drawing-chart-").firstOrNull(id::startsWith) ?: return null
                val target = toolCell(id.removePrefix(prefix).substringBeforeLast('-'), from, to) ?: return null
                prefix + target + "-" + id.substringAfterLast('-')
            }
            if (tail != "indicators-v1.json" && tail != "chart-drawings-v1.json" && tail != "chart-object-layers-v1.json" &&
                !tail.startsWith("chart-drawing-image-")) return null
            return if (next == "main") tail else scoped(next) + tail
        }
        private val perChart = "workspaceLayouts workspaceSelections workspaceRatios workspaceSync chartLegendCollapsed chartIndicatorListCollapsed indicatorPaneFractions chartStudyPanes chartOrderFlows chartMargins chartSessions chartStyles chartRangeTicks drawingLayoutEpochs".split(' ')
        private val shared = "favoriteMinutes customMinutes favoriteSeconds customSeconds legendCollapsed".split(' ')
        private val displayKeys = setOf("showChartWatermark", "chartTimeZone", "tradingDayDivider", "axisColors", "candleColors")
        private fun Map<String,JsonElement>.display(id: String): JsonObject {
            val source = if (id == "main") this else this["workspaceDisplays"].mapOrEmpty()[id]?.jsonObject ?: this
            return JsonObject(source.filterKeys { it in displayKeys })
        }
        // Legacy tabs inherit scale options from main, never its selection of bid/ask.
        private fun Map<String, JsonElement>.axis(id: String): JsonElement {
            this["workspaceAxes"].mapOrEmpty()[id]?.let { return it }
            val inherited = this["priceAxis"].mapOrEmpty()
            return JsonObject(if (id == "main") inherited else inherited - "bidAskLines")
        }
        private val viewPrefix = Regex("""(main|split[0-9]+|c[0-9]+(?:s[0-9]+)?)(?::([0-9]+))?/(.+)""")
        private fun viewKey(key: String, from: String, to: String, epoch: String): String? {
            val parts = viewPrefix.matchEntire(key)?.groupValues
            val mapped = cell(parts?.get(1) ?: "main", from, to) ?: return null
            val series = parts?.get(3) ?: key
            if (mapped == "main") return series
            val stamp = parts?.get(2)?.ifEmpty { epoch } ?: epoch
            return "$mapped:$stamp/$series"
        }
        private fun String?.viewFile(): JsonObject? = this?.let {
            runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull()
        }
        private fun JsonObject?.viewRows() = (this?.get("views") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        private fun JsonObject.viewName() = (get("key") as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        private fun JsonElement?.mapOrEmpty() = (this as? JsonObject).orEmpty()
        private fun JsonElement?.rows() = (this as? JsonArray).orEmpty().map { it.jsonObject }
        private fun JsonObject.id() = getValue("id").jsonPrimitive.content
    }

    /** Same import boundary as Layouts.receive on Windows. */
    fun sharedChart() = CloudArchive(0, files.filterKeys {
        allowed(it, 0) && !it.startsWith(scoped("drawing-sync-global")) && it != "chart-views-v1.json"
    })

    fun encode(): ByteArray {
        require(flags in 0..3 && files.size in 1..2000 && PREF in files)
        val bytes = ByteArrayOutputStream()
        bytes.write("UTL3".encodeToByteArray())
        DataOutputStream(GZIPOutputStream(bytes)).use { output ->
            output.writeInt(flags)
            output.writeInt(files.size)
            var left = MAX
            for ((key, text) in files.toSortedMap()) {
                val data = text.encodeToByteArray()
                require(allowed(key, flags) && data.size in 1..left)
                left -= data.size
                output.writeUTF(key)
                output.writeInt(data.size)
                output.write(data)
            }
        }
        require(bytes.size() <= LIMIT - 32)
        return bytes.toByteArray().let { it + hash(it, it.size) }
    }

    /** Append only the selected chart, without adopting the sender's global preferences,
     * device bindings, theme, Pine library or drawings synchronized across all layouts. */
    fun appendTab(target: Map<String, String>, from: String, to: String): Map<String, String> {
        val base = json.parseToJsonElement(target.getValue(PREF)).jsonObject.toMutableMap()
        require((base["selectedWorkspace"]?.jsonPrimitive?.content ?: "main") == from)
        val extras = base["extraCharts"].rows()
        val ids = listOf("main") + extras.map { it.id() }
        val id = Regex("c[1-9][0-9]*")
        require(from in ids && to.matches(id) && to !in ids && extras.size < ChartPreferences.MAX_EXTRA_CHARTS)
        val order = (base["workspaceOrder"] as? JsonArray).orEmpty().ifEmpty { ids.map { JsonPrimitive(it) } }
        require(order.none { it.jsonPrimitive.content == to })
        base["workspaceOrder"] = JsonArray(order + JsonPrimitive(to))
        base["extraCharts"] = JsonArray(extras + listOf(buildJsonObject { put("id", to) }))
        val source = json.parseToJsonElement(files.getValue(PREF)).jsonObject
        val root = source["selectedWorkspace"]?.jsonPrimitive?.content ?: "main"
        require(root == "main" || root.matches(id))
        val chart = CloudArchive(0, files.filterKeys { it == PREF || it == VIEWS || move(it, root, to) != null })
        val result = chart.transplant(root, to, target + (PREF to JsonObject(base).toString()), false)
        val prefs = json.parseToJsonElement(result.getValue(PREF)).jsonObject.toMutableMap()
        for (key in shared) {
            if (key in base) prefs[key] = base.getValue(key) else prefs.remove(key)
        }
        val updated = JsonObject(prefs).toString()
        json.decodeFromString<ChartPreferences>(updated).validate()
        return result + (PREF to updated)
    }

    // A view file is shared by all local tabs. Only main has unprefixed series keys.
    private fun moveViews(from: String, to: String, epoch: String, packing: Boolean, result: MutableMap<String, String>) {
        val incoming = files[VIEWS].viewFile().viewRows().mapNotNull { row ->
            val key = row.viewName().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val dest = viewKey(key, from, to, epoch) ?: return@mapNotNull null
            val count = row["view"].mapOrEmpty()["count"] as? JsonPrimitive ?: return@mapNotNull null
            if (count.isString || count.doubleOrNull?.let { it.isFinite() && it > 0 } != true) return@mapNotNull null
            JsonObject(row + ("key" to JsonPrimitive(dest)))
        }.asReversed().distinctBy { it.viewName() }.asReversed()
        if (incoming.isEmpty()) return
        val current = result[VIEWS].viewFile()
        val kept = current.viewRows().filter { viewKey(it.viewName(), to, to, epoch) == null }
        val updated = current.orEmpty().toMutableMap()
        updated["views"] = JsonArray(kept + incoming)
        if (packing) updated["count"] = incoming.last().getValue("view").jsonObject.getValue("count")
        result[VIEWS] = JsonObject(updated).toString()
    }

    /** Mirror Tab.transplant. Reject a Range workspace before changing any phone state. */
    fun transplant(from: String, to: String, target: Map<String, String>, phone: Boolean): Map<String, String> {
        require(from.isNotBlank() && to.isNotBlank())
        val a = json.parseToJsonElement(files.getValue(PREF)).jsonObject
        val b = target[PREF]?.let { json.parseToJsonElement(it).jsonObject }.orEmpty().toMutableMap()
        if (phone && a["chartRangeTicks"].mapOrEmpty().keys.any { cell(it, from, to) != null }) throw UnsupportedRange()
        val result = target.filterKeys { move(it, to, to) == null }.toMutableMap()
        val global = scoped("drawing-sync-global")
        for ((key, value) in files) {
            val translated = move(key, from, to)
            if (translated != null) result[translated] = value
            else if (key in library || key in theme || key == "chart-drawing-tools-v1.json" ||
                key == global + "chart-drawings-v1.json" ||
                key.startsWith(global + "chart-drawing-image-")) result[key] = value
        }
        val packing = PREF !in target
        val epoch = a["drawingLayoutEpochs"].mapOrEmpty()[from]?.jsonPrimitive?.content ?: "0"
        moveViews(from, to, epoch, packing, result)
        for (key in perChart) {
            val entries = b[key].mapOrEmpty().filterKeys { cell(it, to, to) == null }.toMutableMap()
            for ((id, value) in a[key].mapOrEmpty()) {
                val dest = cell(id, from, to) ?: continue
                entries[dest] = if (key == "workspaceSelections") JsonPrimitive(
                    requireNotNull(cell(value.jsonPrimitive.content, from, to))) else value
            }
            b[key] = JsonObject(entries)
        }
        val flowTabs = (b["orderFlowWorkspaces"] as? JsonArray).orEmpty().filterNot { it == JsonPrimitive(to) }.toMutableList()
        if (JsonPrimitive(from) in (a["orderFlowWorkspaces"] as? JsonArray).orEmpty()) flowTabs.add(JsonPrimitive(to))
        if (flowTabs.isEmpty()) b.remove("orderFlowWorkspaces") else b["orderFlowWorkspaces"] = JsonArray(flowTabs)
        shared.forEach { key -> a[key]?.let { b[key] = it } }
        val axes = b["workspaceAxes"].mapOrEmpty().filterKeys { cell(it, to, to) == null }.toMutableMap()
        for ((id, axis) in a["workspaceAxes"].mapOrEmpty()) {
            if (id != from) cell(id, from, to)?.let { axes[it] = axis }
        }
        if (to == "main") {
            // Freeze inherited values before replacing their old fallback.
            b["extraCharts"].rows().forEach { row -> axes.getOrPut(row.id()) { b.axis(row.id()) } }
            b["priceAxis"] = a.axis(from)
        } else axes[to] = a.axis(from)
        if (axes.isEmpty()) b.remove("workspaceAxes") else b["workspaceAxes"] = JsonObject(axes)
        val incoming = a.display(from)
        val others = b["workspaceDisplays"].mapOrEmpty().toMutableMap()
        if (to == "main") {
            val previous = b.display("main")
            b["extraCharts"].rows().forEach { others.getOrPut(it.id()) { previous } }
            displayKeys.forEach { b.remove(it) }
            b.putAll(incoming)
        } else others[to] = incoming
        if (others.isNotEmpty()) b["workspaceDisplays"] = JsonObject(others)
        val head = if (from == "main") {
            val seconds = a["lastTimeframeSeconds"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                ?: ((a["lastTimeframeMinutes"]?.jsonPrimitive?.intOrNull ?: 1) * 60)
            mapOf("symbols" to JsonObject(a["lastSymbols"].mapOrEmpty()), "timeframeSeconds" to JsonPrimitive(seconds))
        } else a["extraCharts"].rows().single { it.id() == from }
        if (to == "main") {
            b["lastSymbols"] = JsonObject(head["symbols"].mapOrEmpty())
            b["lastTimeframeSeconds"] = head["timeframeSeconds"] ?: JsonPrimitive(60)
            b.remove("lastTimeframeMinutes")
        } else {
            val extras = b["extraCharts"].rows()
            require(extras.any { it.id() == to })
            b["extraCharts"] = JsonArray(extras.map { if (it.id() == to) JsonObject(head + ("id" to JsonPrimitive(to))) else it })
        }
        val slots = b["workspaceCells"].rows().filter { cell(it.id(), to, to) == null } +
            a["workspaceCells"].rows().mapNotNull { row ->
                cell(row.id(), from, to)?.let { JsonObject(row + ("id" to JsonPrimitive(it))) }
            }
        b["workspaceCells"] = JsonArray(slots)
        if (packing) {
            a["chartSession"]?.let { b["chartSession"] = it }
        } else {
            val electronic = JsonPrimitive("ELECTRONIC")
            val session = a["chartSession"] ?: electronic
            if (session != (b["chartSession"] ?: electronic)) {
                val sessions = b["chartSessions"].mapOrEmpty().toMutableMap()
                sessions.getOrPut(to) { session }
                for (row in slots) if (cell(row.id(), to, to) != null) sessions.getOrPut(row.id()) { session }
                b["chartSessions"] = JsonObject(sessions)
            }
        }
        b["selectedWorkspace"] = JsonPrimitive(to)
        val prefs = JsonObject(b).toString()
        json.decodeFromString<ChartPreferences>(prefs).validate()
        result[PREF] = prefs
        require(result.keys.all { allowed(it, flags) })
        return result
    }
}
internal class UnsupportedRange : Exception()
