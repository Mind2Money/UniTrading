package com.unitrading.app

import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.BrokerRegistry
import com.unitrading.broker.Timeframe
import com.unitrading.ui.OfflineOrderBroker
import kotlinx.coroutines.*
import kotlin.test.*

class CopyQuoteDemandTest {
    @Test fun followerQuotesSurviveChartSwitchAndReleaseWithoutDroppingAlerts() = runBlocking {
        withTimeout(6000) {
            val visible = OfflineOrderBroker()
            val other = OfflineOrderBroker()
            val follower = object : BrokerPlugin by other {
                override val descriptor = other.descriptor.copy(id = "second-login")
            }
            val desk = AlertController(MemorySnapshotStore(), null, { null })
            val alert = AlertRule("watch", follower.descriptor.id, "TESTZ6", 2, 25, Timeframe.M1, "Breakout",
                AlertCondition.UP, 550100, channels = setOf(AlertChannel.POPUP))
            assertTrue(desk.save(alert))
            val player = object : TradeSoundPlayer {
                override suspend fun play(resourcePath: String) {}
            }
            desk.chartQuotes(visible, setOf("TESTZ6"))
            desk.setCopyDemand(mapOf(follower.descriptor.id to setOf("OTHRZ6")))
            val running = launch { desk.run(BrokerRegistry(listOf(visible, follower)), player) }
            try {
                while (visible.quoteWatches.lastOrNull() != setOf("TESTZ6") ||
                    other.quoteWatches.lastOrNull() != setOf("TESTZ6", "OTHRZ6")) delay(5)
                desk.chartQuotes(follower, setOf("OTHRZ6"))
                while (visible.quoteWatches.lastOrNull() != emptySet<String>()) delay(5)
                assertEquals(1, other.quoteWatches.size, "overlapping quotes must not be resubscribed")
                desk.chartQuotes(visible, setOf("OTHRZ6"))
                while (visible.quoteWatches.lastOrNull() != setOf("OTHRZ6")) delay(5)
                assertEquals(setOf("TESTZ6", "OTHRZ6"), other.quoteWatches.last())
                desk.setCopyDemand(emptyMap())
                while (other.quoteWatches.lastOrNull() != setOf("TESTZ6")) delay(5)
                assertEquals(setOf("OTHRZ6"), visible.quoteWatches.last())
                assertTrue(other.placed.isEmpty())
                assertTrue(other.watched.isEmpty(), "copy demand must not start charts")
            } finally {
                running.cancelAndJoin()
            }
        }
    }
}
