package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.ui.*
import java.io.File
import java.util.Base64
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Optional isolated Flask + SQLite integration, no connections or broker credentials. */
object CommunityPhase2Test {
    @JvmStatic fun main(args: Array<String>) = runBlocking {
        val app = ProcessBuilder("python3","-B",File(args.first()).absolutePath)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val input = app.inputStream.bufferedReader()
        val output = app.outputStream.bufferedWriter()
        var offline = false
        var calls = 0
        var tamper = false
        var replay = false
        var previous = byteArrayOf()
        var now = 0L
        var epoch = 1L
        fun post(user: String, op: String, payload: ByteArray): ByteArray = synchronized(output) {
            if (offline) throw java.io.IOException()
            if (op == "pine-seal") {
                val msg = Json.parseToJsonElement(payload.decodeToString()).jsonObject
                check(msg.keys == setOf("access","title","engine","program"))
            }
            if (op == "pine-license") {
                calls++
                if (replay) return@synchronized previous
            }
            output.write("$user $op "+Base64.getEncoder().encodeToString(payload)+"\n")
            output.flush()
            val line = checkNotNull(input.readLine())
            val status = line.substringBefore(" ").toInt()
            if (status != 200) throw PineHttpError(status)
            val bytes = Base64.getDecoder().decode(line.substringAfter(" "))
            if (op == "pine-license") {
                previous = bytes
                if (tamper) return@synchronized bytes.decodeToString().replace(Regex("\"expires\":\\d+"),"\"expires\":9999999999").encodeToByteArray()
            }
            bytes
        }
        fun api(user: String) = CommunityPine({epoch}) { _, op, data -> post(user,op,data) }.apply {
            protection = CommunityLicenses(this, { now }, { now })
        }
        fun script(name: String) = """//@version=6
            |// PrivateMarker
            |indicator("$name",overlay=true)
            |n=input.int(10,"Length")
            |plot(ta.ema(close,n),"Fast")
        """.trimMargin()
        try {
            val author = api("alice")
            if (args.size > 1) {
                var passed = 0
                var imported = 0
                val consumer = api("bobby")
                for (file in File(args[1]).listFiles()!!.filter { it.extension == "pine" }.sortedBy { it.name }) {
                    val source = file.readText()
                    if (Regex("(?m)^\\s*import\\s").containsMatchIn(source)) {
                        imported++
                        continue
                    }
                    val closed = author.publish(1,source,"protected")
                    val restored = consumer.protection!!.resolve(closed.id)
                    val original = pineCompileCache.compile(source)
                    check(original.program == restored.program && original.inputs == restored.inputs)
                    check(PineProgramCodec.encode(original.program).contentEquals(PineProgramCodec.encode(restored.program)))
                    author.remove(1,closed)
                    passed++
                    println("PASS "+file.name)
                }
                println("passed=$passed import_excluded=$imported")
                check(passed>0)
                return@runBlocking
            }
            val user = api("bobby")
            val stranger = api("carol")
            activePineLicenses.value = user.protection
            val open = author.publish(1,script("Public"))
            val closed = author.publish(1,script("PrivateMarker"),"protected")
            val invited = author.publish(1,script("Invite"),"invite")
            assertEquals(3,user.list(1).items.size)
            assertFalse(user.list(1).items.first().allowed)
            assertEquals(script("Public"),user.source(1,open))
            assertFailsWith<PineHttpError> { user.call(1,"pine-get",buildJsonObject { put("id",closed.id) }) }.also { assertEquals(404,it.status) }
            val legacy = user.call(1,"pine-index",buildJsonObject {})
            assertTrue("Public" in legacy && "Invite" !in legacy && "PrivateMarker" !in legacy && "allowed" !in legacy)
            println("PASS open source, encrypted storage, legacy client isolation")
            assertFailsWith<PineException> { user.reference(1,invited) }
            assertFailsWith<PineHttpError> { stranger.change(1,invited,"bobby",0) }.also { assertEquals(403,it.status) }
            author.change(1,invited,"bobby",30)
            assertTrue(author.members(1,invited).single().expires > 0)
            author.change(1,invited,"bobby",0)
            assertEquals(0L,author.members(1,invited).single().expires)
            assertTrue(user.list(1).items.first().allowed)
            println("PASS author-only grant, renewal, permanent access and list")
            val ref = user.reference(1,invited)
            assertEquals(LICENSED_PINE + invited.id,ref)
            val licensed = pineCompileCache.compile(ref)
            val bars = List(2000) { i -> Candle(1_700_000_000_000L+i*60_000L,100L,150L,90L,110L+i%25,1000L) }
            val spec = Instrument("MNQ","Synthetic","Futures",2,25,500_000)
            fun plot(s: PineScript) = runPine(s,bars,spec,Timeframe.M1).plots.single().values
            assertContentEquals(plot(compilePine(script("Invite"))),plot(licensed))
            assertFailsWith<IllegalArgumentException> { user.publish(1,ref) }
            val before = calls
            coroutineScope { repeat(12) { launch { assertSame(licensed,pineCompileCache.compile(ref)) } } }
            assertEquals(before,calls)
            println("PASS Flask UTP1 -> JVM, 2000 bars, 12 parallel reuses, no republishing by reference")
            author.change(1,invited,"bobby",null)
            assertTrue(author.members(1,invited).isEmpty())
            offline = true
            now = 850_000
            assertSame(licensed,pineCompileCache.compile(ref))
            now = 900_000
            assertFalse(user.protection!!.valid(invited.id,licensed))
            assertFailsWith<PineException> { pineCompileCache.compile(ref) }
            offline = false
            assertFailsWith<PineException> { pineCompileCache.compile(ref) }
            println("PASS offline grace, hard expiry and revoked authorization")
            val regular = user.reference(1,closed)
            val first = pineCompileCache.compile(regular)
            epoch++
            assertFalse(user.protection!!.valid(closed.id, first))
            replay = true
            assertFailsWith<PineException> { user.reference(epoch,closed) }
            replay = false
            tamper = true
            assertFailsWith<PineException> { user.reference(epoch,closed) }
            tamper = false
            assertEquals(regular,user.reference(epoch,closed))
            author.remove(epoch,closed)
            now += 841_000
            assertFailsWith<PineException> { pineCompileCache.compile(regular) }
            println("PASS session invalidation, replay, tampering, deletion and online recheck")
        } finally {
            activePineLicenses.value = null
            output.close()
            if (!app.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) app.destroyForcibly()
        }
    }
}
