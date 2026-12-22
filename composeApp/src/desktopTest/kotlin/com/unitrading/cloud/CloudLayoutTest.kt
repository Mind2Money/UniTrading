package com.unitrading.license

import com.unitrading.app.MemorySnapshotStore
import com.unitrading.cloud.*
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
