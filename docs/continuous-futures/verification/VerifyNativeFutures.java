import com.unitrading.broker.*;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;
import kotlinx.datetime.LocalDate;

/** Runs against broker-api-desktop.jar. Only OHLC, bar time, completion, and EMA are read. */
public final class VerifyNativeFutures {
    private record Row(Candle candle, boolean closed, double ema) {}
    private static final FuturesProductId ES = new FuturesProductId("CME", "ES", "America/Chicago");
    private static final Timeframe HOUR = Timeframe.Companion.getH1();
    private static final Timeframe MINUTE = Timeframe.Companion.getM1();
    private static final ZoneId CHICAGO = ZoneId.of("America/Chicago");
    private static volatile long sink;

    private static long time(String s) { return OffsetDateTime.parse(s).toInstant().toEpochMilli(); }
    private static LocalDate date(String s) { return new LocalDate(java.time.LocalDate.parse(s)); }
    private static long price(String s) { return new BigDecimal(s).movePointRight(2).longValueExact(); }

    private static Map<Long, Row> read(String file) throws Exception {
        var rows = new TreeMap<Long, Row>();
        try (var input = Files.newBufferedReader(Path.of(file))) {
            var names = Arrays.asList(input.readLine().split(",", -1));
            int closed = names.indexOf("研究_已收盘"), ema = names.indexOf("EMA");
            if (closed < 0) throw new IllegalArgumentException("CSV must identify closed bars");
            for (String line; (line = input.readLine()) != null;) {
                var x = line.split(",", -1);
                var bar = new Candle(time(x[0]), price(x[1]), price(x[2]), price(x[3]), price(x[4]), null);
                double e = ema < 0 || x[ema].isBlank() ? Double.NaN : Double.parseDouble(x[ema]);
                if (rows.put(bar.getTimeMs(), new Row(bar, x[closed].equals("1"), e)) != null)
                    throw new AssertionError("Duplicate timestamp");
            }
        }
        return rows;
    }

    private static DatedFuturesContract month(long id, String symbol, String expiry) {
        var day = date(expiry);
        return new DatedFuturesContract(ES, new BrokerFuturesId("csv-fixture", 1, id, id, symbol),
            day.getYear(), java.time.LocalDate.parse(expiry).getMonthValue(), day, FuturesRollPolicyKt.cmeIndexLastTradeAt(day),
            2, 25, 50, "USD", true);
    }

    private static FuturesRollBoundary cut(DatedFuturesContract a, DatedFuturesContract b, String time, String day, String prior) {
        return new FuturesRollBoundary(a, b, time(time), date(day), date(prior), "TV_CSV_OBSERVED", "1");
    }

    private static FuturesRollRecord record(long revision, FuturesRollBoundary roll, long difference, long observed) {
        // The exports expose the difference. The sample base is not a historical settlement or close.
        long base = 700_000;
        var old = new FuturesReferenceQuote(roll.getOld().getBroker(), roll.getReferenceDate(), FuturesReferencePriceType.DAILY_CLOSE,
            base, "ETH", "paired-CSV-difference-synthetic-base", observed, null, null, null);
        var next = new FuturesReferenceQuote(roll.getNext().getBroker(), roll.getReferenceDate(), FuturesReferencePriceType.DAILY_CLOSE,
            base + difference, "ETH", "paired-CSV-difference-synthetic-base", observed, null, null, null);
        return new FuturesRollRecord(revision, new FuturesRollEvidence(roll, old, next), observed, null);
    }

    private static NativeFuturesHistory history(FuturesTimeline schedule, List<Candle> source, Timeframe frame,
        List<FuturesRollRecord> records) {
        var rows = new ArrayList<DatedFuturesBar>(source.size());
        for (var candle : source) {
            var open = Instant.ofEpochMilli(candle.getTimeMs()).atZone(CHICAGO);
            var day = open.toLocalDate().plusDays(open.getHour() >= 17 ? 1 : 0);
            long session = day.minusDays(1).atTime(17, 0).atZone(CHICAGO).toInstant().toEpochMilli();
            var contract = Objects.requireNonNull(schedule.at(candle.getTimeMs())).getBroker();
            rows.add(new DatedFuturesBar(contract, candle, new LocalDate(day),
                candle.getTimeMs() + frame.getMillis(), session, "offline-fixture", Long.MAX_VALUE));
        }
        return new NativeFuturesHistory(schedule, rows, frame, List.of(), records, null, null, Map.of(), null, null, 0L);
    }

    private static void verify(FuturesTimeline timeline, FuturesRollBoundary june, FuturesRollBoundary sep,
        String rawFile, String adjustedFile) throws Exception {
        var raw = read(rawFile);
        var expected = read(adjustedFile);
        var source = new ArrayList<Candle>();
        var reference = new ArrayList<Candle>();
        int unfinished = 0;
        for (var entry : raw.entrySet()) {
            var target = expected.get(entry.getKey());
            if (target == null) throw new AssertionError("Missing matched export timestamp");
            if (!entry.getValue().closed() || !target.closed()) { unfinished++; continue; }
            source.add(entry.getValue().candle());
            reference.add(target.candle());
        }
        long end = source.getLast().getTimeMs() + HOUR.getMillis();
        var data = history(timeline, source, HOUR, List.of(record(1, june, 6_225, end), record(2, sep, 6_775, end)));
        var inverse = history(timeline, reference, HOUR, List.of(record(1, june, -6_225, end), record(2, sep, -6_775, end)));
        var result = data.project(HOUR, NativeFuturesMode.BACK_ADJUSTED, end);
        if (!result.getAdjustmentComplete() || !result.getCandles().equals(reference) ||
            !inverse.project(HOUR, NativeFuturesMode.BACK_ADJUSTED, end).getCandles().equals(source) ||
            !data.project(HOUR, NativeFuturesMode.UNADJUSTED, end).getCandles().equals(source))
            throw new AssertionError("Price, mode or bar time mismatch");
        System.out.printf(Locale.ROOT,
            "closed_matched=%d%nmatched_ohlc_fields=%d%nraw_to_badj_errors=0%nbadj_to_raw_errors=0%nraw_projection_errors=0%nunfinished=%d%nadjusted_only=%d%n",
            source.size(), 4 * source.size(), unfinished, expected.size() - raw.size());
        ema("raw", source, raw);
        ema("adjusted", result.getCandles(), expected);
    }

    private static void ema(String mode, List<Candle> candles, Map<Long, Row> csv) {
        double k = 2.0 / 21, max = 0;
        int count = 0;
        double ema = Double.NaN;
        for (var bar : candles) {
            double expected = csv.get(bar.getTimeMs()).ema();
            if (!Double.isFinite(ema)) { ema = expected; continue; }
            ema = k * (bar.getClose() / 100.0) + (1 - k) * ema;
            if (Double.isFinite(expected)) { max = Math.max(max, Math.abs(ema - expected)); count++; }
        }
        System.out.printf(Locale.ROOT, "%s_ema20_rows=%d max_abs_error=%.12g%n", mode, count, max);
    }

    private static void benchmark(FuturesTimeline timeline, FuturesRollBoundary first, FuturesRollBoundary second,
        List<Integer> sizes) {
        long start = time("2026-05-01T17:00:00Z"), end = time("2026-12-11T18:00:00Z");
        var one = record(1, first, 6_225, first.getEffectiveAt());
        var two = record(2, second, 6_775, second.getEffectiveAt());
        var correction = record(3, second, 6_800, end);
        System.out.println("bars,projection,p50_ms,p95_ms,output_bars");
        for (int size : sizes) {
            var rows = new ArrayList<Candle>(size);
            for (int i = 0; i < size; i++) {
                long stamp = start + (end - start - MINUTE.getMillis()) * i / size;
                long value = 700_000 + (i % 20) * 25L;
                rows.add(new Candle(stamp, value, value + 50, value - 50, value, 50L));
            }
            var snapshot = history(timeline, rows, MINUTE, List.of(one, two, correction));
            for (var mode : List.of(NativeFuturesMode.UNADJUSTED, NativeFuturesMode.BACK_ADJUSTED)) {
                for (int i = 0; i < 160; i++) sink = snapshot.project(MINUTE, mode, end).getCandles().getLast().getClose();
                var durations = new long[60];
                for (int i = 0; i < durations.length; i++) {
                    long t = System.nanoTime();
                    var result = snapshot.project(MINUTE, mode, end);
                    durations[i] = System.nanoTime() - t;
                    if (result.getCandles().size() != size) throw new AssertionError("Benchmark lost candles");
                    sink = result.getCandles().getLast().getClose();
                }
                Arrays.sort(durations);
                System.out.printf(Locale.ROOT, "%d,%s,%.3f,%.3f,%d%n", size, mode,
                    durations[29] / 1_000_000.0, durations[56] / 1_000_000.0, size);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var june = month(10, "ESM6", "2026-06-18");
        var sep = month(11, "ESU6", "2026-09-18");
        var dec = month(12, "ESZ6", "2026-12-18");
        var first = cut(june, sep, "2026-06-14T22:00:00Z", "2026-06-15", "2026-06-12");
        var second = cut(sep, dec, "2026-09-14T22:00:00Z", "2026-09-15", "2026-09-14");
        var timeline = new FuturesTimeline(june, List.of(first, second));
        if (args.length == 1 && args[0].equals("benchmark")) benchmark(timeline, first, second, List.of(5_000, 10_000, 20_000));
        else if (args.length == 2 && args[0].equals("benchmark")) benchmark(timeline, first, second, List.of(Integer.parseInt(args[1])));
        else if (args.length == 2) verify(timeline, first, second, args[0], args[1]);
        else throw new IllegalArgumentException("Pass raw.csv and adjusted.csv, or benchmark [bar-count]");
    }
}
