import com.unitrading.broker.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.*;
import kotlinx.datetime.LocalDate;

/** Verifies normalized, dated-contract exports. No continuous vendor candles enter the roll calculation. */
public final class VerifyTradovateMonths {
    private static final int SCALE = 6;
    private record Reference(long id, LocalDate date, FuturesReferencePriceType type, long close, long observed, Long published) {}

    private static List<String[]> csv(Path file, String header) throws IOException {
        var lines = Files.readAllLines(file);
        if (lines.isEmpty() || !lines.removeFirst().equals(header)) throw new IllegalArgumentException("Unexpected header " + file);
        return lines.stream().filter(line -> !line.isBlank()).map(line -> line.split(",", -1)).toList();
    }
    private static LocalDate date(String text) { return new LocalDate(java.time.LocalDate.parse(text)); }
    private static long stamp(String text) { return OffsetDateTime.parse(text).toInstant().toEpochMilli(); }
    private static long price(String value) { return new BigDecimal(value).movePointRight(SCALE).longValueExact(); }
    private static String rendered(long value) { return BigDecimal.valueOf(value, SCALE).toPlainString(); }

    private static FuturesReferenceQuote quote(BrokerFuturesId id, Reference ref) {
        return new FuturesReferenceQuote(id, ref.date(), ref.type(), ref.close(), "ETH", "dated-reference-export", ref.observed(),
            "tradovate-normalized-export", ref.published(), null);
    }

    private static void writeProjection(Path path, NativeFuturesProjection projection) throws IOException {
        try (var writer = Files.newBufferedWriter(path)) {
            writer.write("time_ms,open,high,low,close,volume\n");
            for (var candle : projection.getCandles())
                writer.write(String.join(",", Long.toString(candle.getTimeMs()), rendered(candle.getOpen()),
                    rendered(candle.getHigh()), rendered(candle.getLow()), rendered(candle.getClose()), String.valueOf(candle.getVolume())) + "\n");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("VerifyTradovateMonths <input> <ES|MES|NQ|MNQ> <source minutes> <as-of ISO-8601> <output>");
        Path input = Path.of(args[0]), output = Files.createDirectories(Path.of(args[4]));
        var product = new FuturesProductId("CME", args[1], "America/Chicago");
        int sourceMinutes = Integer.parseInt(args[2]);
        long asOf = stamp(args[3]);
        var frame = Timeframe.Companion.ofMinutes(sourceMinutes);
        var contracts = new LinkedHashMap<Long, DatedFuturesContract>();
        for (var fields : csv(input.resolve("months.csv"), "product_id,maturity_id,contract_id,symbol,expiration_date,tick_size,point_value")) {
            long id = Long.parseLong(fields[2]);
            var expiry = date(fields[4]);
            var brokerId = new BrokerFuturesId("tradovate-export", Long.parseLong(fields[0]), Long.parseLong(fields[1]), id, fields[3]);
            var contract = new DatedFuturesContract(product, brokerId, expiry.getYear(), java.time.LocalDate.parse(fields[4]).getMonthValue(), expiry,
                FuturesRollPolicyKt.cmeIndexLastTradeAt(expiry), SCALE, price(fields[5]), Double.parseDouble(fields[6]), "USD", true);
            if (contracts.put(id, contract) != null) throw new IllegalArgumentException("Duplicate contract id");
        }
        var sessions = csv(input.resolve("sessions.csv"), "trade_date,opens_at,closes_at").stream()
            .map(fields -> new FuturesExchangeSession(date(fields[0]), stamp(fields[1]), stamp(fields[2]))).toList();
        var calendar = new FuturesExchangeCalendar("verified-eth-export", sessions);
        var registry = new FuturesContractRegistry(product, "tradovate-export", "verified-ids-export", asOf, asOf+1,
            List.copyOf(contracts.values()));
        var timeline = FuturesRollPolicyKt.cmeCalendarTimeline(registry, calendar);
        var quotes = new HashMap<String, Reference>();
        for (var f : csv(input.resolve("references.csv"), "contract_id,trade_date,type,price,observed_at,market_available_at")) {
            var row = new Reference(Long.parseLong(f[0]), date(f[1]), FuturesReferencePriceType.valueOf(f[2]), price(f[3]), stamp(f[4]),
                f[5].isBlank() ? null : stamp(f[5]));
            if (quotes.put(row.id() + "/" + row.date(), row) != null) throw new IllegalArgumentException("Provide one reference version per contract and day");
        }
        var rolls = new ArrayList<FuturesRollRecord>();
        try (var report = Files.newBufferedWriter(output.resolve("rolls.csv"))) {
            report.write("effective_at_ms,trading_date,reference_date,outgoing_id,incoming_id,reference_type,outgoing,incoming,delta,observed_at_ms,usable_at_ms\n");
            for (var roll : timeline.getBoundaries()) {
                if (roll.getEffectiveAt() > asOf) continue;
                var a = Objects.requireNonNull(quotes.get(roll.getOld().getBroker().getContractId()+"/"+roll.getReferenceDate()), "Outgoing reference missing");
                var b = Objects.requireNonNull(quotes.get(roll.getNext().getBroker().getContractId()+"/"+roll.getReferenceDate()), "Incoming reference missing");
                var evidence = new FuturesRollEvidence(roll, quote(roll.getOld().getBroker(), a), quote(roll.getNext().getBroker(), b));
                if (evidence.getDifference() != Math.subtractExact(b.close(), a.close())) throw new AssertionError("Delta");
                var record = new FuturesRollRecord(rolls.size()+1L, evidence, evidence.getAvailableAt(), null);
                rolls.add(record);
                report.write("%d,%s,%s,%d,%d,%s,%s,%s,%s,%d,%d\n".formatted(roll.getEffectiveAt(), roll.getTradingDate(), roll.getReferenceDate(),
                    a.id(), b.id(), a.type(), rendered(a.close()), rendered(b.close()), rendered(evidence.getDifference()),
                    evidence.getAvailableAt(), record.getPointInTimeAvailableAt()));
            }
        }
        var dated = new ArrayList<DatedFuturesBar>();
        var overlaps = new TreeMap<Long, Set<Long>>();
        var unique = new HashSet<String>();
        for (var f : csv(input.resolve("bars.csv"), "contract_id,bar_open,open,high,low,close,volume")) {
            long id = Long.parseLong(f[0]), time = stamp(f[1]);
            var actual = Objects.requireNonNull(contracts.get(id), "Unverified contract id");
            var session = Objects.requireNonNull(calendar.at(time), "Bar outside supplied ETH calendar");
            if (!unique.add(id + "/" + time) || time >= actual.getLastTradeAt()) throw new IllegalArgumentException("Invalid or duplicate dated bar: " + id + "/" + time);
            long end = Math.min(time+frame.getMillis(), session.getClosesAt());
            if (end > asOf) continue;
            var bar = new Candle(time,price(f[2]),price(f[3]),price(f[4]),price(f[5]),Long.parseLong(f[6]));
            if (bar.getLow() > Math.min(bar.getOpen(),bar.getClose()) || bar.getHigh() < Math.max(bar.getOpen(),bar.getClose()) ||
                bar.getVolume() < 0) throw new IllegalArgumentException("Invalid dated OHLCV");
            dated.add(new DatedFuturesBar(actual.getBroker(),bar,session.getTradingDate(),end,session.getOpensAt(),
                "dated-ohlcv-export",session.getClosesAt()));
            overlaps.computeIfAbsent(time,k -> new TreeSet<>()).add(id);
        }
        dated.sort(Comparator.comparingLong(row -> row.getCandle().getTimeMs()));
        var history = new NativeFuturesHistory(timeline,dated,frame,List.of(),rolls,null,null,Map.of(),null,"tradovate-normalized-export",0L);
        var raw = history.project(frame,NativeFuturesMode.UNADJUSTED,asOf);
        var adjusted = history.project(frame,NativeFuturesMode.BACK_ADJUSTED,asOf);
        writeProjection(output.resolve("unadjusted.csv"),raw);
        writeProjection(output.resolve("back-adjusted.csv"),adjusted);
        if (sourceMinutes <= 60 && 60 % sourceMinutes == 0)
            writeProjection(output.resolve("back-adjusted-hourly.csv"),history.project(Timeframe.Companion.getH1(),NativeFuturesMode.BACK_ADJUSTED,asOf));
        System.out.printf("product=%s dated_bars=%d overlap_timestamps=%d evidence_rows=%d raw_bars=%d adjusted_bars=%d adjustment_complete=%b%n",
            product.getRoot(),dated.size(),overlaps.values().stream().filter(ids -> ids.size()>1).count(),rolls.size(),
            raw.getCandles().size(),adjusted.getCandles().size(),adjusted.getAdjustmentComplete());
    }
}
