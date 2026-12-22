package com.unitrading.license

import com.unitrading.app.MemorySnapshotStore
import com.unitrading.cloud.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class LayoutAutoSaveScopeTest {
    @Test fun requiresConsentAndSessionAndSkipsIdenticalSnapshot() = runBlocking {
        val store=MobileLayoutStore(MemorySnapshotStore())
        store.write("chart-v1","""{"lastTimeframeSeconds":300}""")
        val links=LocalLayoutLinks(store)
        val original=LocalLink("TEST","a".repeat(24))
        links.save("tester",mapOf("main" to original))
        var uploads=0
        val client=CommunityClient { op,_,_ ->
            when(op.substringBefore("?")){
                "login" -> "z".repeat(43).encodeToByteArray()
                "layout-save" -> { uploads++; "b".repeat(24).encodeToByteArray() }
                else -> error("Unexpected request")
            }
        }
        val auto=CloudAutoSave(store,client)
        suspend fun checkCount(expected:Int) {
            auto.tick(true,{true},{true})
            assertEquals(expected,uploads)
        }
        checkCount(0)
        client.authenticate("tester","offline")
        checkCount(0)
        assertTrue(links.replace("tester","main",original,original.copy(automatic=true)))
        auto.tick(true,{true},{false})
        assertEquals(0,uploads)
        checkCount(1)
        checkCount(1)
        client.clear()
        store.write("chart-v1","""{"lastTimeframeSeconds":60}""")
        checkCount(1)
        client.authenticate("someone","offline")
        checkCount(1)
    }
}
