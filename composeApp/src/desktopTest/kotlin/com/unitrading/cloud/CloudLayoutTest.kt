package com.unitrading.license

import com.unitrading.app.MemorySnapshotStore
import com.unitrading.cloud.*
import kotlinx.serialization.json.*
import kotlin.test.*

class CloudLayoutTest {
    private val prefs = """{"lastTimeframeSeconds":300,"lastSymbols":{"demo":"@MES"},"selectedWorkspace":"main"}"""
    private val files = mapOf("chart-v1.json" to prefs, "chart-drawings-v1.json" to "{}")
    private val sample = CloudArchive(0, files)

    @Test fun windowsAndMobileExchangeChartPreferencesAndDrawings() {
        val windows = Snapshot.decode(sample.encode())
        assertEquals(files, windows.files().mapValues { it.value.decodeToString() })
        val tab = Tab.transplant(windows.files(), emptyMap(), "main")
        val fromPc = CloudArchive.decode(Snapshot.encode(0, tab))
        val imported = fromPc.transplant("main","main",emptyMap(),true)
        assertEquals("{}", imported["chart-drawings-v1.json"])
        assertEquals(CloudArchive.json.parseToJsonElement(tab.getValue("chart-v1.json").decodeToString()),
            CloudArchive.json.parseToJsonElement(imported.getValue("chart-v1.json")))
    }

    private val views = "chart-views-v1.json"
    private fun Map<String, String>.bytes() = mapValues { it.value.encodeToByteArray() }
    private fun Map<String, String>.document(name: String) = Json.parseToJsonElement(getValue(name)).jsonObject
    private fun Map<String, String>.viewKeys() = document(views).getValue("views").jsonArray.map {
        it.jsonObject.getValue("key").jsonPrimitive.content
    }
    private fun assertWindowsMatch(mobile: Map<String, String>, desktop: Map<String, ByteArray>) {
        assertEquals(mobile.mapValues { Json.parseToJsonElement(it.value) },
            desktop.mapValues { Json.parseToJsonElement(it.value.decodeToString()) })
    }

    @Test fun packAppendAndReloadOnlyTheSelectedCloudTabAndItsSplits() {
        val source = mapOf(CloudArchive.PREF to """{
            "selectedWorkspace":"c1","lastSymbols":{"demo":"ES"},"favoriteMinutes":[15],
            "extraCharts":[{"id":"c1","symbols":{"demo":"NQ"},"timeframeSeconds":300}],
            "workspaceCells":[{"id":"split1","timeframeSeconds":60},{"id":"c1s1","timeframeSeconds":120}],
            "drawingLayoutEpochs":{"c1":7},"priceAxis":{"inverted":true},
            "workspaceAxes":{"split1":{"left":true},"c1":{"bidAskLines":true},"c1s1":{"lockRatio":true}},
            "chartSession":"REGULAR","chartSessions":{"c1s1":"ELECTRONIC"}
        }""", views to """{"count":234,"views":[
            {"key":"ES|1m","view":{"count":80}},{"key":"split1:0/ES|5m","view":{"count":100}},
            {"key":"c1:7/NQ|5m","view":{"count":50}},{"key":"c1s1:7/NQ|2m","view":{"count":72}},
            {"key":"c10:0/YM|1m","view":{"count":234}}]}""")
        val packed = CloudArchive(0,source).transplant("c1","main",emptyMap(),false)
        assertWindowsMatch(packed, Tab.transplant(source.bytes(),emptyMap(),"main"))
        assertEquals(listOf("NQ|5m","split1:7/NQ|2m"), packed.viewKeys())
        assertEquals(JsonPrimitive(72), packed.document(views)["count"])
        val root = packed.document(CloudArchive.PREF)
        assertEquals(Json.parseToJsonElement("""{"bidAskLines":true}"""),root["priceAxis"])
        assertEquals(Json.parseToJsonElement("""{"split1":{"lockRatio":true}}"""),root["workspaceAxes"])
        assertNull(root["extraCharts"])
        assertEquals(JsonPrimitive("REGULAR"),root["chartSession"])

        val local = mapOf(CloudArchive.PREF to """{
            "lastSymbols":{"demo":"ES"},"favoriteMinutes":[1,5],"priceAxis":{"left":true},
            "workspaceAxes":{"split1":{"inverted":true}},"chartSession":"ELECTRONIC"
        }""", views to """{"count":169,"views":[
            {"key":"ES|5m","view":{"count":150}},{"key":"split1:3/ES|1m","view":{"count":169}}]}""")
        val archive = CloudArchive(0,packed)
        val opened = archive.appendTab(local,"main","c2")
        assertWindowsMatch(opened,Tab.append(packed.bytes(),local.bytes(),"c2"))
        assertEquals(Json.parseToJsonElement("[1,5]"),opened.document(CloudArchive.PREF)["favoriteMinutes"])
        val reloaded = archive.transplant("main","c2",opened,true)
        assertWindowsMatch(reloaded,Tab.transplant(packed.bytes(),opened.bytes(),"c2"))
        val prefs = reloaded.document(CloudArchive.PREF)
        assertEquals(local.document(CloudArchive.PREF)["lastSymbols"],prefs["lastSymbols"])
        assertEquals(local.document(CloudArchive.PREF)["priceAxis"],prefs["priceAxis"])
        assertEquals(Json.parseToJsonElement("""["main","c2"]"""),prefs["workspaceOrder"])
        assertEquals(Json.parseToJsonElement("""{"demo":"NQ"}"""),
            prefs.getValue("extraCharts").jsonArray.single().jsonObject["symbols"])
        assertEquals(Json.parseToJsonElement("""{"split1":{"inverted":true},"c2":{"bidAskLines":true},"c2s1":{"lockRatio":true}}"""),
            prefs["workspaceAxes"])
        assertEquals(JsonPrimitive("ELECTRONIC"),prefs["chartSession"])
        assertEquals(Json.parseToJsonElement("""{"c2":"REGULAR","c2s1":"ELECTRONIC"}"""),prefs["chartSessions"])
        assertEquals(listOf("ES|5m","split1:3/ES|1m","c2:7/NQ|5m","c2s1:7/NQ|2m"),reloaded.viewKeys())
        assertEquals(JsonPrimitive(169),reloaded.document(views)["count"])
    }

    @Test fun transplantKeepsSplitModesStudiesAndTheirOwnOrderFlowTools() {
        fun indicators(id: String) = "chart-" + "orderflow-$id-$id".encodeToByteArray().joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2, '0')
        } + "-indicators-v1.json"
        val source = mapOf(CloudArchive.PREF to """{
            "selectedWorkspace":"c1","extraCharts":[{"id":"c1","symbols":{"demo":"NQ"},"timeframeSeconds":60}],
            "workspaceCells":[{"id":"c1s1","timeframeSeconds":60},{"id":"c1s2","timeframeSeconds":60}],
            "orderFlowWorkspaces":["c1","c3"],"workspaceLayouts":{"c1":"THREE_COLUMNS"},
            "chartStudyPanes":{"c1s1":{"fractions":{"rsi":0.23},"folded":["rsi"]}},
            "chartOrderFlows":{"c1":{"product":"NQ","settings":{"tab":"BUBBLES","minimum":65}},
                "c1s2":{"product":"NQ","settings":{"tab":"FOOTPRINT"}}}
        }""", indicators("c1s2") to """{"indicators":[]}""", indicators("c3") to "{}")
        val packed = CloudArchive(0, source).transplant("c1","main",emptyMap(),false)
        assertWindowsMatch(packed, Tab.transplant(source.bytes(),emptyMap(),"main"))
        assertTrue(indicators("split2") in packed && indicators("c3") !in packed)
        val local = mapOf(CloudArchive.PREF to """{
            "lastSymbols":{"demo":"ES"},"orderFlowWorkspaces":["main"],
            "chartOrderFlows":{"main":{"product":"ES","settings":{"minimum":9}}}
        }""", indicators("main") to "{}")
        val installed = CloudArchive(0, packed).appendTab(local,"main","c2")
        assertWindowsMatch(installed,Tab.append(packed.bytes(),local.bytes(),"c2"))
        val prefs = installed.document(CloudArchive.PREF)
        assertEquals(Json.parseToJsonElement("""["main","c2"]"""), prefs["orderFlowWorkspaces"])
        assertEquals(Json.parseToJsonElement("""{"c2s1":{"fractions":{"rsi":0.23},"folded":["rsi"]}}"""), prefs["chartStudyPanes"])
        val flows = prefs.getValue("chartOrderFlows").jsonObject
        assertEquals(setOf("main","c2","c2s2"), flows.keys)
        assertEquals(local.document(CloudArchive.PREF)["chartOrderFlows"]!!.jsonObject["main"], flows["main"])
        assertEquals(source.document(CloudArchive.PREF)["chartOrderFlows"]!!.jsonObject["c1s2"], flows["c2s2"])
        assertEquals(source[indicators("c1s2")], installed[indicators("c2s2")])
        assertEquals("{}",installed[indicators("main")])
        val clear = sample.transplant("main","c2",installed,false)
        assertWindowsMatch(clear, Tab.transplant(files.bytes(),installed.bytes(),"c2"))
        assertEquals(Json.parseToJsonElement("""["main"]"""), clear.document(CloudArchive.PREF)["orderFlowWorkspaces"])
        assertEquals(setOf("main"), clear.document(CloudArchive.PREF)["chartOrderFlows"]!!.jsonObject.keys)
        assertTrue(indicators("c2s2") !in clear)
    }

    @Test fun restoringMainKeepsLegacySiblingsAndIgnoresUnusableViews() {
        val local = mapOf(CloudArchive.PREF to """{
            "extraCharts":[{"id":"c1","timeframeSeconds":60},{"id":"c2","timeframeSeconds":300}],
            "priceAxis":{"bidAskLines":true,"left":true},"chartSession":"REGULAR",
            "workspaceAxes":{"main":{"inverted":true},"c2":{"bidAskLines":true}}
        }""", views to """{"count":75,"views":[{"key":"ES|1m","view":{"count":75}}]}""")
        val legacy = mapOf(CloudArchive.PREF to """{
            "selectedWorkspace":"c3","extraCharts":[{"id":"c3","timeframeSeconds":60}],
            "workspaceCells":[{"id":"c3s1","timeframeSeconds":300}],
            "priceAxis":{"bidAskLines":true,"chartOnly":true}
        }""", views to """{"count":123,"views":[
            {"key":"ES|1m","view":{"count":123}},{"key":"c3:0/NQ|5m","view":{}}]}""")
        val result = CloudArchive(0,legacy).transplant("c3","main",local,true)
        assertWindowsMatch(result,Tab.transplant(legacy.bytes(),local.bytes(),"main"))
        assertEquals(local[views],result[views])
        val prefs = result.document(CloudArchive.PREF)
        assertEquals(Json.parseToJsonElement("""{"chartOnly":true}"""),prefs["priceAxis"])
        assertEquals(Json.parseToJsonElement("""{"c1":{"left":true},"c2":{"bidAskLines":true}}"""),prefs["workspaceAxes"])
        assertEquals(JsonPrimitive("REGULAR"),prefs["chartSession"])
        assertEquals(Json.parseToJsonElement("""{"main":"ELECTRONIC","split1":"ELECTRONIC"}"""),prefs["chartSessions"])
    }

    @Test fun rejectsInvalidContentAndRangeOnPhone() {
        val data = sample.encode()
        data[8] = (data[8].toInt() xor 1).toByte()
        assertFails { CloudArchive.decode(data) }
        assertFails { CloudArchive(0,files + ("../foreign.json" to "{}")).encode() }
        val range = CloudArchive(0, mapOf(CloudArchive.PREF to """{"chartRangeTicks":{"main":4}}"""))
        assertFailsWith<UnsupportedRange> { range.transplant("main","main",files,true) }
    }

    @Test fun rollbackAndStaleWritersCannotOverwriteNewTab() {
        val disk = MemorySnapshotStore()
        disk.write("chart-v1","{}")
        disk.write("not-a-chart","local")
        val store = MobileLayoutStore(disk)
        val view = store.chartStoreView()
        val original = store.capture(0)
        assertEquals(setOf(CloudArchive.PREF),original.keys)
        assertFails { store.install(0,original,files) { error("failed import") } }
        assertEquals(original,store.capture(0))
        store.install(0,original,files) {}
        view.write("chart-v1","{}")
        assertEquals(files,store.capture(0))
        assertFails { store.install(0,original,original) {} }
        assertEquals("local",disk.read("not-a-chart"))
    }

    @Test fun unfinishedImportRestoresPreviousState() {
        val disk = MemorySnapshotStore()
        disk.write("chart-v1",prefs)
        disk.write("pending-cloud-tab-v1","""{"chart-v1":"{}"}""")
        assertEquals("{}",MobileLayoutStore(disk).read("chart-v1"))
        assertNull(disk.read("pending-cloud-tab-v1"))
    }

    @Test fun saveRequiresExpectedRevisionAndNoImplicitRetry() {
        val rev = "1".repeat(24)
        val calls = mutableListOf<String>()
        val client = CommunityClient { path, key, data ->
            calls += path.substringBefore('?')
            if (path != "login") assertNotNull(key)
            when (path.substringBefore('?')) {
                "login" -> "a".repeat(43).encodeToByteArray()
                "layout-index" -> "UT4\nChart\t$rev\t1\t42\tMES\n".encodeToByteArray()
                "layout-save" -> {
                    assertTrue(path.contains("rev=$rev&"))
                    assertEquals(sample,CloudArchive.decode(data))
                    throw CloudFailure(409)
                }
                "layout-get" -> { assertTrue(path.endsWith("rev=$rev")); sample.encode() }
                "logout" -> byteArrayOf()
                else -> error("unexpected call")
            }
        }
        client.authenticate("mock","local-only", false)
        val item = client.list().single()
        assertEquals(sample,client.download(item))
        assertEquals(409,assertFailsWith<CloudFailure> { client.save(item.title,item.rev,sample) }.status)
        client.logout()
        assertFails { client.list() }
        assertEquals(listOf("login","layout-index","layout-get","layout-save","logout"),calls)
    }
}
