package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.spec.SecretKeySpec
import kotlin.test.*

private val instrument = Instrument("MNQ", "Synthetic", "Futures", 2, 25, 500_000)
private val frame = Timeframe.M1
private val id = PineArtifactId(71, 3)
private fun key() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
private fun issuer() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
private fun bars(n: Int) = List(n) { i ->
    val open = 2_740_000L + ((i * 17) % 163 - 80) * 25L
    val close = open + (i % 11 - 5) * 25L
    Candle(1_766_000_040_000L + i * 60_000L, open, maxOf(open,close) + 50L, minOf(open,close) - 75L,
        close, 1_000L + i * 3L)
}

private fun scenario(script: PineScript): List<PineResult> {
    val candles = bars(2001)
    val history = candles.take(2000)
    val param = mapOf(script.inputs.first().key to "19")
    val defaults = runPine(script, history, instrument, frame)
    val override = runPine(script, history, instrument, frame, inputOverrides = param)
    check(!defaults.plots.first().values.contentEquals(override.plots.first().values))
    val session = PineRealtimeSession(script,instrument,frame,0xff303030.toInt(),-1,param)
    val tick = candles.last()
    val changed = history + tick.copy(high = tick.high + 200L, close = tick.high + 100L)
    return listOf(defaults, override, runPine(script,history.take(333),instrument,frame),
        checkNotNull(session.update(history,false,true)),
        checkNotNull(session.update(candles,true,false)),
        checkNotNull(session.update(changed,true,false)),
        checkNotNull(session.update(changed,true,true)))
}

private fun digest(results: List<PineResult>): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256")
    results.forEach { result ->
        result.plots.forEach { p ->
            hash.update(p.title.encodeToByteArray())
            hash.update(p.values.contentToString().encodeToByteArray())
            hash.update(p.colors.contentToString().encodeToByteArray())
        }
        result.alerts.forEach { hash.update(it.values.contentToString().encodeToByteArray()) }
    }
    return hash.digest()
}

private fun DataOutputStream.blob(b: ByteArray) { writeInt(b.size); write(b) }
private fun DataInputStream.blob(): ByteArray = ByteArray(readInt().also { require(it in 1..5_000_000) }).also(::readFully)

/** Child fixture. No source argument, source file, disk key or compiler cache from the author. */
object PinePacketChild {
    @JvmStatic fun main(args: Array<String>) {
        val input = DataInputStream(System.`in`)
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(input.blob()))
        val key = SecretKeySpec(input.blob(),"AES")
        val packet = input.blob()
        check(input.read() == -1)
        val program = ProtectedPine.open(packet,id,key,pub)
        System.out.write(digest(scenario(program)))
        System.out.flush()
    }
}

class ProtectedPineTest {
    private val signing = issuer()
    private val aes = key()
    private val marker = UUID.randomUUID().toString()
    private val source = """
        //@version=6
        // $marker
        indicator("Phase 1 · 离线验证", overlay=true)
        n = input.int(8, "Length", minval=1)
        blend(float a, float b) => (a + b) / 2.0
        f = ta.ema(close, n)
        g = ta.sma(close, 13)
        v = blend(f, g)
        plot(v, "Trend", color = close >= v ? color.green : color.red)
        plot(v[1], "Lag")
        alertcondition(ta.crossover(close, v), "Above", "Cross")
    """.trimIndent()

    @Test fun localRebuild() {
        val original = compilePine(source)
        val wire = PineProgramCodec.encode(original.program)
        assertFalse(wire.decodeToString().contains(marker))
        val packet = ProtectedPine.pack(original,id,aes,signing.private)
        assertFalse(packet.decodeToString().contains(original.title))
        val copy = ProtectedPine.open(packet,id,aes,signing.public)
        assertEquals(original.program,copy.program)
        assertEquals(original.inputs,copy.inputs)
        assertContentEquals(wire,PineProgramCodec.encode(copy.program))
        val first = scenario(original)
        val second = scenario(copy)
        first.zip(second).forEach { (a,b) -> assertSameOutput(a,b) }
        assertTrue(first.first().plots.first().values.any { it.isFinite() })
        assertTrue(first.first().alerts.single().values.any { it })
        println("local: 7 snapshots; 2000 bars; 2 plots; alerts; packet=${packet.size} B")
    }

    @Test fun rejectInvalidPackets() {
        val script = compilePine(source)
        val packet = ProtectedPine.pack(script,id,aes,signing.private)
        fun reject(bytes: ByteArray) = assertFailsWith<PineArtifactRejected> {
            ProtectedPine.open(bytes,id,aes,signing.public)
        }
        for (i in listOf(0,7,15,23,25,39,40,packet.size/2,packet.lastIndex)) {
            reject(packet.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() })
        }
        reject(byteArrayOf()); reject(packet.copyOf(41)); reject(packet.copyOf(packet.size-1)); reject(packet+0.toByte())
        assertFailsWith<PineArtifactRejected> { ProtectedPine.open(packet,id,key(),signing.public) }
        assertFailsWith<PineArtifactRejected> { ProtectedPine.open(packet,id,aes,issuer().public) }
        assertFailsWith<PineArtifactRejected> { ProtectedPine.open(packet,id.copy(script=82),aes,signing.public) }
        assertFailsWith<PineArtifactRejected> { ProtectedPine.open(packet,id.copy(revision=4),aes,signing.public) }
        assertFailsWith<IllegalArgumentException> { PineProgramCodec.decode(byteArrayOf(0,0,127,127,127,127)) }
        assertFailsWith<IllegalArgumentException> { PineProgramCodec.decode(PineProgramCodec.encode(script.program)+0.toByte()) }
        assertFailsWith<IllegalArgumentException> { PineProgramCodec.encode(script.program.copy(libraryPrivateTypes=setOf("hidden"))) }
        assertFailsWith<PineException> { compilePine("strategy(\"blocked\")") }
    }

    @Test fun freshProcessWithoutSource() {
        // Randomize actual logic so the child cannot replay a hardcoded result.
        val shift = java.security.SecureRandom().nextInt(200) + 1
        val script = compilePine(source.replace("v = blend(f, g)", "v = blend(f, g) + $shift * 0.001"))
        val packet = ProtectedPine.pack(script,id,aes,signing.private)
        val expected = digest(scenario(script))
        val path = File(System.getProperty("java.home"), "bin/java").absolutePath
        val loaderCp = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<java.net.URLClassLoader>().flatMap { it.getURLs().asSequence() }
            .filter { it.protocol == "file" }.map { File(it.toURI()).absolutePath }.toList()
        val childCp = (System.getProperty("java.class.path").split(File.pathSeparator) + loaderCp)
            .distinct().joinToString(File.pathSeparator)
        val child = ProcessBuilder(path,"-cp",childCp,PinePacketChild::class.java.name)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            DataOutputStream(child.outputStream).use { out ->
                out.blob(signing.public.encoded); out.blob(aes.encoded); out.blob(packet)
            }
            assertTrue(child.waitFor(90,TimeUnit.SECONDS))
            assertEquals(0,child.exitValue())
            assertContentEquals(expected,child.inputStream.readBytes())
        } finally { child.destroyForcibly() }
    }
}
