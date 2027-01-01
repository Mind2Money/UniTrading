package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicPfLimitsTest {
    private class Disk : RithmicPfStore {
        val files = mutableMapOf<String, String>()
        var reads = 0
        var writes = 0
        var fail = false
        var stalled: CompletableDeferred<Unit>? = null
        override suspend fun read(key: String): String? {
            reads++
            val result = files[key]
            stalled?.await()
            return result
        }
        override suspend fun write(key: String, value: String) {
            writes++
            if (fail) error("read only")
            files[key] = value
        }
    }
    private val request = OrderRequest("MESZ6",Side.BUY,OrderKind.MARKET,100)

    private fun login(system: String = "LucidTrading", user: String = "account-user",
        environment: RithmicEnvironment = RithmicEnvironment.PAPER) =
        RithmicCredentials(environment, FAKE_GATEWAY, system, user, "test-password")

    private fun FakeRithmicServer.limits(buy: Int, sell: Int = buy) {
        accountBuyLimit = buy
        accountSellLimit = sell
        maxOrderQuantity = 100
        productSides = mapOf("MES" to (buy*10 to sell*10), "ES" to (buy to sell),
            "NQ" to (buy to sell), "MCL" to (buy*5 to sell*5), "CL" to (buy to sell))
    }

    private suspend fun TestScope.session(disk: Disk, credentials: RithmicCredentials = login(),
        configure: FakeRithmicServer.() -> Unit = {}, body: suspend FakeRithmicServer.(RithmicBroker) -> Unit) {
        val wire = FakeRithmicServer().apply {
            systemNames = listOf(credentials.systemName)
            knownSymbols["NQZ6"] = "CME"
            knownSymbols["MNQZ6"] = "CME"
            knownSymbols["CLZ6"] = "NYMEX"
            knownSymbols["MCLZ6"] = "NYMEX"
            limits(5,3)
            configure()
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val broker = RithmicBroker(credentials,wire,scope,{ FAKE_TIME },pfStore = disk)
        try {
            broker.connect()
            broker.searchInstruments("MES")
            runCurrent()
            wire.body(broker)
        } finally {
            broker.disconnect()
            runCurrent()
        }
    }

    private suspend fun RithmicBroker.ref(symbol: String = "MESZ6", side: Side = Side.BUY, account: String = "ACC1") =
        pfReference(account,symbol,side).first()

    @Test fun selectedFirmAndServerIdentityMustAgree() = runTest {
        assertEquals("LucidTrading",rithmicFirm(login("Lucid Trading"),"FCM1","IB1"))
        assertEquals("TakeProfitTrader",rithmicFirm(login("Rithmic Paper Trading"),"TakeProfitTrader",""))
        assertNull(rithmicFirm(login("LucidTrading"),"Apex",""))
        assertNull(rithmicFirm(login("LucidTrading-Test"),"",""))
        assertNull(rithmicFirm(login("LucidTrading",environment = RithmicEnvironment.TEST),"",""))
        val disk = Disk()
        session(disk, login("Rithmic Paper Trading","LucidTrading")) { broker ->
            assertNull(broker.ref())
            assertEquals(0, disk.reads)
            assertEquals(0, disk.writes)
        }
    }

    @Test fun exactOwnerAndVersionAreRequired() {
        val a = AccountInfo("1","test","USD")
        fun key(c: RithmicCredentials = login(), fcm: String = "A", ib: String = "B", acc: AccountInfo = a) =
            pfStorageKey(c,"LucidTrading",fcm,ib,acc)
        val keys = listOf(key(),key(login(user = "account.user")),key(fcm="other"),key(ib="other"),
            key(login(environment=RithmicEnvironment.LIVE)),key(acc=a.copy(id="2")),key(acc=a.copy(name="reset")))
        assertEquals(keys.size,keys.distinct().size)
        val current = PfBaseline(RmsLimits(5,2,0),mapOf("MNQ" to RmsLimits(20,20,0)))
        val text = current.encode(key())
        assertEquals(current,PfBaseline.decode(text,key()))
        for (other in keys.drop(1)) assertNull(PfBaseline.decode(text,other))
        assertNull(PfBaseline.decode("broken",key()))
        assertNull(PfBaseline.decode(text.replace("[5,2,0]","[5,-2,0]"),key()))
        assertNull(PfBaseline.decode(text.replace("\"version\":1","\"version\":2"),key()))
    }

    @Test fun twoScreensSixAccountsAndBothDirectionsUseOnlyLoginRms() = runTest {
        val disk = Disk()
        session(disk,configure = { accounts = (1..6).map { "ACC$it" } }) { broker ->
            broker.searchInstruments("NQ")
            broker.searchInstruments("MNQ")
            broker.searchInstruments("MCL")
            runCurrent()
            assertEquals(6,disk.files.size)
            assertTrue(disk.files.values.none { "ACC1" in it || "test-password" in it || "account-user" in it })
            val wireBefore = requests.size
            repeat(100) {
                assertEquals(50,broker.ref()?.remainingNative)
                assertEquals(30,broker.ref("MESH7",Side.SELL)?.remainingNative)
                assertEquals(50,broker.ref("MNQZ6")?.remainingNative)
                assertEquals(5,broker.ref("NQZ6",account = "ACC6")?.remainingNative)
                assertEquals(25,broker.ref("MCLZ6")?.remainingNative)
                assertEquals(5000,broker.openSession("ACC1").orderCapacity(request).maximumLotsHundredths)
            }
            assertEquals(wireBefore,requests.size)
            assertEquals(6,requests(Rt.REQUEST_ACCOUNT_RMS_INFO).size)
            assertEquals(6,requests(Rt.REQUEST_PRODUCT_RMS_INFO).size)
            assertEquals(6,disk.writes)
        }
    }

    @Test fun warmRestartAndFailedReadCannotOverrideLiveTables() = runTest {
        val disk = Disk()
        session(disk) { broker -> assertEquals(50,broker.ref()?.remainingNative) }
        session(disk) { broker -> assertEquals(50,broker.ref()?.remainingNative) }
        assertEquals(1,disk.writes)
        session(disk, configure = { rejectProductRms = true }) { broker ->
            val history = assertNotNull(broker.ref())
            assertEquals("RITHMIC_PF_HISTORY",history.status)
            assertNull(history.remainingNative)
            assertContains(history.message,"50")
            assertEquals(500,broker.openSession("ACC1").orderCapacity(request).maximumLotsHundredths)
            assertEquals(1,disk.writes)
        }
        session(disk,configure = { limits(2); productMaxOrder = mapOf("MES" to 7) }) { broker ->
            assertEquals(7,broker.ref()?.remainingNative)
            assertEquals(2,disk.writes)
            assertEquals(700,broker.openSession("ACC1").orderCapacity(request).maximumLotsHundredths)
        }
    }

    @Test fun holdingAnyProductAndWorkingOrdersNeverOverwriteAFlatBaseline() = runTest {
        val disk = Disk()
        session(disk) { broker -> assertEquals(50,broker.ref()?.remainingNative) }
        val original = disk.files.toMap()
        for (case in 1..3) session(disk, configure = {
            when (case) {
                1 -> positions.add(positionRow(7,5500.0))
                2 -> positions.add {
                    string(Rf.SYMBOL,"NQZ6"); string(Rf.EXCHANGE,"CME")
                    int32(Rf.NET_QUANTITY,2); double(Rf.AVG_OPEN_FILL_PRICE,20000.0)
                }
                else -> openOrders.add(limitEntry("E",RithmicEnums.BUY,3,5490.0))
            }
        }) { broker ->
            assertEquals(listOf(43L,30L,47L)[case-1],broker.ref()?.remainingNative)
            limits(4)
            broker.openSession("ACC1").refreshOrderCapacity(request)
            runCurrent()
            assertEquals(1,disk.writes)
            assertEquals(original,disk.files)
        }
    }

    @Test fun neitherOrderNorPositionPlantAloneReleasesLots() = runTest {
        val disk = Disk()
        session(disk) { broker ->
            fill("E","F1",RithmicEnums.BUY,7,5500.0)
            runCurrent()
            assertNull(broker.ref())
            position(7,5500.0)
            runCurrent()
            assertEquals(43,broker.ref()?.remainingNative)
            assertNull(broker.ref(side=Side.SELL))
            position(0,0.0)
            runCurrent()
            assertNull(broker.ref())
            fill("C","F2",RithmicEnums.SELL,7,5500.0)
            runCurrent()
            assertEquals(50,broker.ref()?.remainingNative)
            assertEquals(1,disk.writes)
        }
    }

    @Test fun rejectionInvalidatesAndLateDiskResultCannotResurrectIt() = runTest {
        val disk = Disk()
        session(disk) { broker -> assertEquals(50,broker.ref()?.remainingNative) }
        disk.stalled = CompletableDeferred()
        session(disk) { broker ->
            notifyOrder("denied","rejected") {
                string(Rf.ACCOUNT_ID,"ACC1"); string(Rf.SYMBOL,"MESZ6"); string(Rf.EXCHANGE,"CME")
            }
            runCurrent()
            disk.stalled?.complete(Unit)
            runCurrent()
            assertNull(broker.ref())
            assertEquals("{}",disk.files.values.single())
            limits(3)
            broker.openSession("ACC1").refreshOrderCapacity(request)
            runCurrent()
            assertEquals(30,broker.ref()?.remainingNative)
        }
    }

    @Test fun onlyCoherentLucidPaperEquityPairCanSupplyASibling() {
        val book = RmsBook(RmsLimits(20,2,2),mapOf(
            "MES" to ProductRms(RmsLimits(30,20,10)), "ES" to ProductRms(RmsLimits(5,2,2))))
        fun RmsBook.project(firm: String = "LucidTrading", env: RithmicEnvironment = RithmicEnvironment.PAPER) =
            pfProjection(firm,env)
        assertEquals(10,book.project().info("MNQ",Side.BUY).detected)
        assertNull(book.project().info("MNQ",Side.SELL).detected)
        assertNull(book.project().info("MCL",Side.BUY).detected)
        assertNull(book.project(env = RithmicEnvironment.LIVE).info("MNQ",Side.BUY).detected)
        assertNull(book.project("Apex").info("MNQ",Side.BUY).detected)
        assertNull(book.copy(incomplete=true).project().info("MNQ",Side.BUY).detected)
        val conflict = book.copy(products = book.products + ("MYM" to ProductRms(RmsLimits(null,8,20))))
        assertNull(conflict.project().info("MNQ",Side.BUY).detected)
        assertEquals(5,book.copy(manual=5).project().info("MNQ",Side.BUY).applied)
        assertNull(book.info("MNQ",Side.BUY).detected)
    }

    @Test fun diskFailureAndManualOverrideDoNotChangeTheLearnedPolicy() = runTest {
        val disk = Disk().apply { fail = true }
        session(disk) { broker ->
            assertContains(assertNotNull(broker.ref()).message,"本次会话有效")
            broker.setMicroRatio("ACC1",5)
            assertEquals(25,broker.ref()?.remainingNative)
            broker.setMicroRatio("ACC1",null)
            assertEquals(50,broker.ref()?.remainingNative)
            assertEquals(1,disk.writes)
        }
    }

    @Test fun roundTripOrRejectionDuringRmsReadCannotCommitAStaleResult() = runTest {
        val disk = Disk()
        val limits = RithmicPfLimits(backgroundScope,kotlinx.coroutines.sync.Mutex(),disk)
        limits.bind(login(),"FCM1","IB1",listOf(AccountInfo("A","A","USD")))
        runCurrent()
        val book = RmsBook(RmsLimits(30,3,3),mapOf("MES" to ProductRms(RmsLimits(30,30,30))))
        val before = assertNotNull(limits.stamp("A"))
        limits.touch("A")
        limits.touch("A")
        limits.accept("A",book,before,true,FAKE_TIME)
        runCurrent()
        assertEquals(0,disk.writes)
        val pending = assertNotNull(limits.stamp("A"))
        limits.invalidate("A")
        limits.accept("A",book,pending,true,FAKE_TIME)
        runCurrent()
        assertNull(limits.get("A")?.live)
        assertEquals("{}",disk.files.values.single())
        limits.close()
    }

    @Test fun rolloverDowngradesInsteadOfAutomaticallyReloadingTheOrderPlant() = runTest {
        val disk = Disk()
        val limits = RithmicPfLimits(backgroundScope,kotlinx.coroutines.sync.Mutex(),disk)
        limits.bind(login(),"FCM1","IB1",listOf(AccountInfo("A","A","USD")))
        runCurrent()
        val book = RmsBook(RmsLimits(30,3,3),mapOf("MES" to ProductRms(RmsLimits(30,30,30))))
        val stamp = assertNotNull(limits.stamp("A"))
        limits.accept("A",book,stamp,true,FAKE_TIME)
        runCurrent()
        limits.checkSession(FAKE_TIME + 60_000)
        assertNotNull(limits.get("A")?.live)
        limits.checkSession(FAKE_TIME + 86_400_000)
        assertNull(limits.get("A")?.live)
        assertNotNull(limits.get("A")?.historicalBook)
        assertEquals(1,disk.writes)
        limits.close()
    }

    @Test fun singleOrderCapCannotCreateAPositionPool() = runTest {
        val disk = Disk()
        session(disk,configure = {
            accountBuyLimit = null
            accountSellLimit = null
            productSides = emptyMap()
            productMaxOrder = mapOf("MES" to 40)
        }) { broker ->
            assertNull(broker.ref())
            assertEquals(4000,broker.openSession("ACC1").orderCapacity(request).maximumLotsHundredths)
            assertEquals(0,disk.writes)
        }
    }
}
