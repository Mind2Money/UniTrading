package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyGenerator

// Compare full data objects while treating arrays as values, including all na positions.
internal fun assertSameOutput(a: PineResult, b: PineResult) {
    check(a.backgrounds.contentEquals(b.backgrounds) && a.barColors.contentEquals(b.barColors) &&
        a.priceBackgrounds.contentEquals(b.priceBackgrounds))
    check(a.copy(plots = b.plots, alerts = b.alerts, fills = b.fills, candlePlots = b.candlePlots,
        backgrounds = b.backgrounds, priceBackgrounds = b.priceBackgrounds, barColors = b.barColors) == b)
    check(a.plots.size == b.plots.size && a.alerts.size == b.alerts.size &&
        a.fills.size == b.fills.size && a.candlePlots.size == b.candlePlots.size)
    a.plots.zip(b.plots).forEach { (x, y) ->
        check(x.values.contentEquals(y.values) && x.colors.contentEquals(y.colors))
        check(x.copy(values = y.values, colors = y.colors) == y)
    }
    a.alerts.zip(b.alerts).forEach { (x, y) ->
        check(x.values.contentEquals(y.values) && x.copy(values = y.values) == y)
    }
    a.fills.zip(b.fills).forEach { (x, y) ->
        check(x.colors.contentEquals(y.colors) && x.copy(colors = y.colors, gradient = y.gradient) == y)
        val g = x.gradient
        val h = y.gradient
        if (g == null || h == null) check(g == h)
        else check(g.top.contentEquals(h.top) && g.bottom.contentEquals(h.bottom) &&
            g.topColors.contentEquals(h.topColors) && g.bottomColors.contentEquals(h.bottomColors))
    }
    a.candlePlots.zip(b.candlePlots).forEach { (x, y) ->
        check(x.opens.contentEquals(y.opens) && x.closes.contentEquals(y.closes) &&
            x.highs.contentEquals(y.highs) && x.lows.contentEquals(y.lows) &&
            x.colors.contentEquals(y.colors) && x.wickColors.contentEquals(y.wickColors) &&
            x.borderColors.contentEquals(y.borderColors))
        check(x.copy(opens = y.opens, closes = y.closes, highs = y.highs, lows = y.lows,
            colors = y.colors, wickColors = y.wickColors, borderColors = y.borderColors) == y)
    }
}

/** Optional offline sweep. Pass a file or a directory of standalone .pine files. */
object ProtectedPineCorpus {
    @JvmStatic fun main(args: Array<String>) {
        val path = File(args.single())
        val samples = if (path.isFile) listOf(path)
            else path.listFiles()?.filter { it.extension.equals("pine", true) }?.sortedBy { it.name }
        require(!samples.isNullOrEmpty())
        val signer = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val keys = KeyGenerator.getInstance("AES").apply { init(256) }
        val spec = Instrument("ES", "Synthetic", "Futures", 2, 25, 12_500_000)
        val other = spec.copy(symbol = "@MNQ", isContinuous = true)
        val frames = listOf(Timeframe.M1, Timeframe.M5, Timeframe.M15, Timeframe.H1, Timeframe.D1,
            Timeframe.ofSeconds(1), Timeframe.ofMinutes(240))
        val feeds = frames.associateWith { frame ->
            val first = if (frame == Timeframe.D1) 1_735_689_600_000L else 1_754_307_600_000L
            List(512) { i ->
                val open = 520_000L + ((i * 17) % 163 - 80) * 25L
                val close = open + (i % 11 - 5) * 25L
                Candle(first + i * frame.millis, open, maxOf(open, close) + 50L,
                    minOf(open, close) - 75L, close, 1000L + i * 3L)
            }
        }
        val cross = feeds.map { (frame, candles) ->
            (other.symbol to frame) to candles.mapIndexed { i, c ->
                val offset = 1_700_000L + i % 29 * 25L
                c.copy(open = c.open + offset, high = c.high + offset,
                    low = c.low + offset, close = c.close + offset)
            }
        }.toMap()
        val candles = feeds.getValue(Timeframe.M1)
        fun run(s: PineScript) = runPine(s, candles, spec, Timeframe.M1, security = PineSecurityContext(
            feeds, asOf = candles.last().timeMs + Timeframe.M1.millis,
            instruments = listOf(spec, other), crossFeeds = cross))
        println("file\tstatus\tsource_bytes\tpacket_bytes\tplots\tdrawings\tbaseline_us\tpack_us\tload_us\tdetail")
        var failures = 0
        for ((i,f) in samples.withIndex()) {
            val source = f.readText()
            val id = PineArtifactId(i+1L,1)
            val key = keys.generateKey()
            var size = 0
            var plots = 0
            var drawings = 0
            var baseline = 0L
            var pack = 0L
            var load = 0L
            fun record(status: String, detail: String = "") {
                println(listOf(f.name,status,f.length(),size,plots,drawings,baseline,pack,load,detail).joinToString("\t"))
            }
            if (Regex("(?m)^\\s*import\\s").containsMatchIn(source)) {
                record("IMPORT_EXCLUDED")
                continue
            }
            val script = try {
                val start = System.nanoTime()
                compilePine(source).also { baseline = (System.nanoTime() - start) / 1000 }
            } catch (e: Exception) {
                record("BASELINE_COMPILE",e.javaClass.simpleName)
                continue
            }
            try {
                val start = System.nanoTime()
                val packet = ProtectedPine.pack(script,id,key,signer.private)
                pack = (System.nanoTime() - start) / 1000
                size = packet.size
                val before = System.nanoTime()
                val restored = ProtectedPine.open(packet,id,key,signer.public)
                load = (System.nanoTime() - before) / 1000
                check(script.program == restored.program && script.inputs == restored.inputs)
                check(PineProgramCodec.encode(script.program).contentEquals(PineProgramCodec.encode(restored.program)))
                val expected = try { run(script) } catch (e: Exception) {
                    record("BASELINE_RUNTIME",e.javaClass.simpleName)
                    continue
                }
                plots = expected.plots.size
                drawings = expected.drawings.size
                val got = run(restored)
                assertSameOutput(expected,got)
                record("PASS")
            } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                failures++
                record("MISMATCH",e.javaClass.simpleName)
                System.err.println(f.name + " " + e.stackTrace.take(5).joinToString(" "))
            }
        }
        check(failures == 0)
    }
}
