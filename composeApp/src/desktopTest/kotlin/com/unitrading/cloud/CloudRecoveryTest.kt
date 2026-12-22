package com.unitrading.cloud

import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.ui.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

class CloudRecoveryTest {
    private val archive = CloudArchive(0,mapOf(CloudArchive.PREF to """{"lastTimeframeSeconds":60}"""))
    private val rev = "a".repeat(24)
    private val entry = RemoteLayout("fib",rev,0,0,"")

    @Test fun conditionalGetAlwaysChecksServerAndIsSessionScoped() {
        val paths = mutableListOf<String>()
        val client = CommunityClient { op,_,_ ->
            paths += op
            when {
                op=="login" -> "t".repeat(43).encodeToByteArray()
                "&cached=" in op -> "UNCHANGED".encodeToByteArray()
                else -> archive.encode()
            }
        }
        client.authenticate("one1","offline")
        assertSame(client.download(entry),client.download(entry))
        assertTrue(paths.last().endsWith("&cached=$rev"))
        client.download(entry.copy(title="other"))
        assertFalse("cached" in paths.last())
        client.clear()
        client.authenticate("two2","offline")
        client.download(entry.copy(title="other"))
        assertFalse("cached" in paths.last())
        assertEquals(4,paths.count { it.startsWith("layout-get") })
    }

    @Test fun saveNowDoesNotConsumeAutosaveOrCreateNew() {
        val calls = mutableListOf<String>()
        val client = CommunityClient { op,_,data ->
            calls += op.substringBefore('?')
            if (op=="login") "t".repeat(43).encodeToByteArray() else {
                assertEquals(archive,CloudArchive.decode(data))
                rev.encodeToByteArray()
            }
        }
        client.authenticate("one1","offline")
        assertFails { client.save("fib","",archive,immediate=true) }
        repeat(2) { client.save("fib",rev,archive,immediate=true) }
        assertEquals(429,assertFailsWith<CloudFailure> { client.save("fib",rev,archive,immediate=true) }.status)
        client.save("fib",rev,archive)
        assertEquals(listOf("login","layout-save-now","layout-save-now","layout-save"),calls)
    }

    @Test fun dirtyBadgeTracksRevisionAndResetsOnlyAfterSaveOrUndo() {
        val disk = MemorySnapshotStore()
        val store = MobileLayoutStore(disk)
        store.write("chart-v1",archive.files.getValue(CloudArchive.PREF))
        LocalLayoutLinks(store).save("tester",mapOf("main" to LocalLink("fib",rev)))
        store.marks.saved(rev,archive)
        fun dirty() = store.marks.dirty("main","tester")
        assertFalse(dirty())
        store.write("account-aliases-v1","{}")
        assertFalse(dirty())
        store.write("chart-v1","""{"lastTimeframeSeconds":300}""")
        assertTrue(dirty())
        assertTrue(LayoutMarks(disk).dirty("main","tester"))
        assertFalse(store.marks.dirty("main","other"))
        store.write("chart-v1",archive.files.getValue(CloudArchive.PREF))
        assertFalse(dirty())
        store.write("chart-drawings-v1","{}")
        assertTrue(dirty())
        store.marks.saved(rev,CloudArchive(0,store.capture(0)))
        assertFalse(dirty())
    }

    @Test fun aliasesArePrivateToOwnerAndLoginAndNeverShareTheRawId() = runBlocking {
        val plugins = listOf("tradovate-demo-fixture","rithmic-live-fixture","hyperprop-personal","other").map { id ->
            val stub = OfflineOrderBroker()
            object : BrokerPlugin by stub { override val descriptor = stub.descriptor.copy(id=id) }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(),plugins,includeDemoBrokers=false)
        val names = runtime.accountAliases
        val id = plugins.first().accounts.first().id
        for ((i,broker) in plugins.withIndex()) names.setAccount(broker.descriptor.id,id,"A$i")
        var records = "{}"
        val tally=syncAliases(runtime,"tester",true,{true}) {
            val json = Json.parseToJsonElement(it.decodeToString()).jsonObject
            records = json.getValue("items").toString()
            assertFalse("fixture" in records)
            assertTrue(json.getValue("items").jsonObject.keys.all { key -> key.matches(Regex("[0-9a-f]{64}")) })
            "OK".encodeToByteArray()
        }
        assertEquals(3,tally)
        for (broker in plugins) names.setAccount(broker.descriptor.id,id,"changed")
        assertEquals(3,syncAliases(runtime,"Tester",false,{true}) { records.encodeToByteArray() })
        assertEquals(listOf("A0","A1","A2","changed"),plugins.map { names.aliases.value.accounts[it.descriptor.id]?.get(id) })
        assertFails { syncAliases(runtime,"another",false,{true}) { records.encodeToByteArray() } }
        assertFails { syncAliases(runtime,"tester",false,{true}) { """{"bad":"wrong"}""".encodeToByteArray() } }
        Unit
    }

    private val edge = 1_798_589_000_000L
    private fun bar(t: Long) = Candle(t,100,101,99,100)
    @Test fun passiveRecoveryIsBoundedAndKeepsDragRetry() = runBlocking {
        var sends=0
        val loader = DesktopOlderHistory(OfflineOrderBroker(),"@NQ",Timeframe.M1,false,this,
            useCache=false,weeklyTarget=5000,fetchRange={ _,_,_ ->
                sends++
                HistoricalRangeResult(listOf(bar(edge-60000)),cacheable=sends>2)
            })
        loader.retainDisplaced(listOf(bar(edge)))
        loader.request(edge,automatic=true)
        yield()
        assertEquals(edge,loader.recoveryEdge)
        loader.expireFailure(edge)
        assertNull(loader.notice)
        assertEquals(edge,loader.retryBefore)
        loader.recover(edge)
        yield()
        repeat(100) { loader.recover(edge);loader.request(edge,automatic=true) }
        yield()
        assertEquals(2,sends)
        assertNull(loader.recoveryEdge)
        loader.dragAction()!!.invoke(edge)
        yield()
        assertEquals(3,sends)
        assertNull(loader.retryBefore)
        assertEquals(listOf(bar(edge-60000)),loader.older)
    }

    @Test fun lateInitialBarsAndDisposalInvalidateRetry() = runBlocking {
        for (dispose in listOf(false,true)) {
            var count=0
            val loader = DesktopOlderHistory(OfflineOrderBroker(),"@NQ",Timeframe.M1,false,this,
                useCache=false,weeklyTarget=5000,fetchRange={ _,_,_ ->
                    count++
                    HistoricalRangeResult(emptyList(),cacheable=false)
                })
            loader.retainDisplaced(listOf(bar(edge)))
            loader.request(edge,automatic=true)
            yield()
            assertNotNull(loader.notice)
            if (dispose) loader.dispose() else loader.retainDisplaced(listOf(bar(edge-60000),bar(edge)))
            loader.recover(edge)
            yield()
            assertNull(loader.notice)
            assertEquals(1,count)
        }
    }
}
