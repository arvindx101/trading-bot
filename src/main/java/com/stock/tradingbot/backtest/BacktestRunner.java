package com.stock.tradingbot.backtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.agents.WeightsStore;
import com.stock.tradingbot.core.AlpacaClient;
import com.stock.tradingbot.core.IndicatorEngine;
import com.stock.tradingbot.core.IndicatorValues;
import com.stock.tradingbot.core.model.Bar;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Event-driven backtest — Java port of {@code scripts/backtest.py}. Replays 5-min bars with
 * the same indicator/composite logic (no Claude), T+1 entry, SL/TP, slippage, daily loss
 * breaker and EOD force-close. Run: {@code java -jar … --spring.profiles.active=backtest}.
 */
@Component
@Profile("backtest")
public class BacktestRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BacktestRunner.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");

    private static final double STARTING_CAPITAL = 100_000.0;
    private static final double SLIPPAGE = 0.0005;
    private static final double STOP_LOSS_PCT = 4.0;
    private static final double TAKE_PROFIT_PCT = 5.0;
    private static final int MAX_POSITIONS = 5;
    private static final double MAX_POSITION_PCT = 0.05;
    private static final double RISK_PER_TRADE = 0.005;
    private static final double MIN_COMPOSITE = 15.0;
    private static final double MAX_DAILY_LOSS = 0.03;
    private static final double RSI_BUY_MAX = 45.0;
    private static final double RSI_BUY_MAX_HV = 35.0;
    private static final double VWAP_SLOPE_MIN = -0.3;
    private static final int ENTRY_START_H = 10;
    private static final int ENTRY_END_H = 15;
    private static final double HIGH_VOL_MULT = 0.5;
    private static final int FORCE_CLOSE_H = 15;
    private static final int FORCE_CLOSE_M = 55;
    private static final int LOOKBACK = 100;
    private static final int WATCH_LIST_SIZE = 25;
    private static final List<LocalDate> TRADING_DAYS = List.of(
            LocalDate.of(2026, 4, 14), LocalDate.of(2026, 4, 15), LocalDate.of(2026, 4, 16),
            LocalDate.of(2026, 4, 17), LocalDate.of(2026, 4, 18), LocalDate.of(2026, 4, 21),
            LocalDate.of(2026, 4, 22));

    private final AlpacaClient alpaca;
    private final IndicatorEngine engine;
    private final WeightsStore weightsStore;
    private final BotPaths paths;
    private final StateStore store;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public BacktestRunner(AlpacaClient alpaca, IndicatorEngine engine, WeightsStore weightsStore,
                          BotPaths paths, StateStore store, ObjectMapper mapper) {
        this.alpaca = alpaca;
        this.engine = engine;
        this.weightsStore = weightsStore;
        this.paths = paths;
        this.store = store;
        this.mapper = mapper;
    }

    private record Trade(String symbol, String date, String entryTs, String exitTs, double entryPrice,
                         double exitPrice, double qty, String exitReason, double pnl, double pnlPct) {
    }

    private static final class Pos {
        double qty, entry, sl, tp;
        String entryTs;
    }

    private double cash = STARTING_CAPITAL;
    private final Map<String, Pos> positions = new LinkedHashMap<>();
    private final java.util.Set<String> dailyClosed = new java.util.HashSet<>();
    private final List<Map<String, Object>> equityCurve = new ArrayList<>();
    private final List<Trade> trades = new ArrayList<>();
    private final Map<String, Double> weights = new LinkedHashMap<>();

    @Override
    public void run(ApplicationArguments args) {
        weights.putAll(weightsStore.load());
        log.info("Loading tickers…");
        List<String> tickers = store.readLines(paths.tickersFile()).stream().map(String::toUpperCase).toList();
        log.info("  {} tickers loaded.", tickers.size());

        Instant fetchStart = TRADING_DAYS.get(0).minusDays(5).atStartOfDay(ET).toInstant();
        Instant fetchEnd = TRADING_DAYS.get(TRADING_DAYS.size() - 1).plusDays(1).atStartOfDay(ET).toInstant();
        log.info("Fetching 5-min bars for {} tickers…", tickers.size());
        Map<String, List<Bar>> allBars = new LinkedHashMap<>();
        for (String t : tickers) {
            try {
                List<Bar> bars = alpaca.getBarsBetween(t, "5Min", fetchStart, fetchEnd);
                if (!bars.isEmpty()) {
                    allBars.put(t, bars);
                }
            } catch (RuntimeException e) {
                log.debug("  bars fetch failed {}: {}", t, e.getMessage());
            }
        }
        log.info("  Bars received for {} symbols.", allBars.size());

        for (LocalDate day : TRADING_DAYS) {
            String regime = fetchVixRegime(day);
            List<String> watch = selectWatchList(tickers, day.minusDays(1));
            watch = watch.stream().filter(allBars::containsKey).toList();
            if (watch.isEmpty()) {
                log.warn("  {}: no watch-list symbols with data — skipping.", day);
                continue;
            }
            simulateDay(day, watch, allBars, regime);
        }
        printReport();
        System.exit(0);
    }

    private void simulateDay(LocalDate day, List<String> watch, Map<String, List<Bar>> allBars, String regime) {
        String dateStr = day.toString();
        double rsiMax = ("HIGH_VOL".equals(regime) || "CRISIS".equals(regime)) ? RSI_BUY_MAX_HV : RSI_BUY_MAX;
        double posMult = ("HIGH_VOL".equals(regime) || "CRISIS".equals(regime)) ? HIGH_VOL_MULT : 1.0;
        log.info("=== {} === regime={} rsi_max={} pos_mult={}", dateStr, regime, rsiMax, posMult);
        dailyClosed.clear();

        Instant mktOpen = day.atTime(9, 30).atZone(ET).toInstant();
        Instant nextDay = day.plusDays(1).atStartOfDay(ET).toInstant();
        Instant forceTs = day.atTime(FORCE_CLOSE_H, FORCE_CLOSE_M).atZone(ET).toInstant();
        Instant entryStart = day.atTime(ENTRY_START_H, 0).atZone(ET).toInstant();
        Instant entryEnd = day.atTime(ENTRY_END_H, 0).atZone(ET).toInstant();
        double dayStartEquity = cash;
        boolean halted = "CRISIS".equals(regime);
        if (halted) {
            log.info("  CRISIS regime — skipping all new entries today.");
        }

        Map<String, Map<Instant, Bar>> dayBars = new LinkedHashMap<>();
        TreeSet<Instant> allTs = new TreeSet<>();
        for (String sym : watch) {
            List<Bar> bars = allBars.get(sym);
            if (bars == null) {
                continue;
            }
            Map<Instant, Bar> dmap = new LinkedHashMap<>();
            for (Bar b : bars) {
                if (!b.timestamp().isBefore(mktOpen) && b.timestamp().isBefore(nextDay)) {
                    dmap.put(b.timestamp(), b);
                    allTs.add(b.timestamp());
                }
            }
            if (!dmap.isEmpty()) {
                dayBars.put(sym, dmap);
            }
        }
        if (allTs.isEmpty()) {
            log.info("  No bars for this day — skipping.");
            return;
        }

        List<Instant> sortedTs = new ArrayList<>(allTs);
        Map<String, double[]> pending = new LinkedHashMap<>();   // symbol → {score, atr}

        for (int i = 0; i < sortedTs.size(); i++) {
            Instant ts = sortedTs.get(i);
            boolean isForce = !ts.isBefore(forceTs);

            // SL/TP/force-close existing positions.
            for (String sym : new ArrayList<>(positions.keySet())) {
                Map<Instant, Bar> dmap = dayBars.get(sym);
                if (dmap == null || !dmap.containsKey(ts)) {
                    continue;
                }
                Bar bar = dmap.get(ts);
                Pos pos = positions.get(sym);
                String reason = null;
                double exitPrice = 0;
                if (bar.high() >= pos.tp) {
                    reason = "TP";
                    exitPrice = pos.tp;
                } else if (bar.low() <= pos.sl) {
                    reason = "SL";
                    exitPrice = pos.sl;
                } else if (isForce) {
                    reason = "FORCE_CLOSE";
                    exitPrice = bar.close();
                }
                if (reason != null) {
                    closeTrade(sym, ts.toString(), exitPrice, reason, dateStr);
                }
            }
            if (isForce) {
                continue;
            }

            // Daily loss circuit breaker.
            if (!halted) {
                double equity = cash + posValueAt(dayBars, ts);
                if ((equity - dayStartEquity) / dayStartEquity <= -MAX_DAILY_LOSS) {
                    log.info("    [CIRCUIT BREAKER] daily loss — halting entries for {}", dateStr);
                    halted = true;
                    pending.clear();
                }
            }

            // Act on previous-bar signals (T+1, no look-ahead).
            boolean inWindow = !ts.isBefore(entryStart) && ts.isBefore(entryEnd);
            if (!pending.isEmpty() && i > 0 && !halted && inWindow) {
                int nOpen = positions.size();
                for (var e : new ArrayList<>(pending.entrySet())) {
                    if (nOpen >= MAX_POSITIONS) {
                        break;
                    }
                    String sym = e.getKey();
                    if (positions.containsKey(sym) || dailyClosed.contains(sym)) {
                        continue;
                    }
                    Map<Instant, Bar> dmap = dayBars.get(sym);
                    if (dmap == null || !dmap.containsKey(ts)) {
                        continue;
                    }
                    openTrade(sym, ts.toString(), dmap.get(ts).open(), e.getValue()[1], posMult);
                    nOpen++;
                }
                pending.clear();
            }

            // Compute indicators at this bar → signals for next bar.
            for (String sym : watch) {
                if (positions.containsKey(sym) || dailyClosed.contains(sym)) {
                    continue;
                }
                List<Bar> full = allBars.get(sym);
                if (full == null) {
                    continue;
                }
                List<Bar> window = windowUpTo(full, ts, LOOKBACK);
                if (window.size() < 30) {
                    continue;
                }
                IndicatorValues iv = engine.compute(sym, window, null,
                        ts.atZone(ET).toOffsetDateTime(), weights);
                if (iv == null) {
                    continue;
                }
                if (iv.compositeScore() > MIN_COMPOSITE && "BUY".equals(iv.signal())
                        && iv.rsi() <= rsiMax && iv.vwapSlope() >= VWAP_SLOPE_MIN) {
                    pending.put(sym, new double[]{iv.compositeScore(), iv.atr()});
                }
            }

            equityCurve.add(Map.of("ts", ts.toString(), "equity", round(cash + posValueAt(dayBars, ts), 2)));
        }

        // EOD: close leftovers at last bar close.
        Instant last = sortedTs.get(sortedTs.size() - 1);
        for (String sym : new ArrayList<>(positions.keySet())) {
            Map<Instant, Bar> dmap = dayBars.get(sym);
            double lastPrice = dmap != null && dmap.containsKey(last) ? dmap.get(last).close()
                    : lastClose(dmap, positions.get(sym).entry);
            closeTrade(sym, last + "_EOD", lastPrice, "EOD", dateStr);
        }
        double pv = cash + positions.values().stream().mapToDouble(p -> p.qty * p.entry).sum();
        log.info("  End of day equity ~ ${} cash (portfolio ~${})", round(cash, 2), round(pv, 2));
    }

    private List<Bar> windowUpTo(List<Bar> full, Instant ts, int lookback) {
        List<Bar> w = new ArrayList<>();
        for (Bar b : full) {
            if (!b.timestamp().isAfter(ts)) {
                w.add(b);
            }
        }
        return w.size() <= lookback ? w : w.subList(w.size() - lookback, w.size());
    }

    private double lastClose(Map<Instant, Bar> dmap, double fallback) {
        Bar last = null;
        if (dmap != null) {
            for (Bar b : dmap.values()) {
                last = b;
            }
        }
        return last != null ? last.close() : fallback;
    }

    private double posValueAt(Map<String, Map<Instant, Bar>> dayBars, Instant ts) {
        double total = 0;
        for (var e : positions.entrySet()) {
            Map<Instant, Bar> dmap = dayBars.get(e.getKey());
            double price = e.getValue().entry;
            if (dmap != null) {
                for (var be : dmap.entrySet()) {
                    if (!be.getKey().isAfter(ts)) {
                        price = be.getValue().close();
                    }
                }
            }
            total += e.getValue().qty * price;
        }
        return total;
    }

    private double calcQty(double pv, double price, double atr) {
        if (price <= 0) {
            return 0;
        }
        double riskDollars = pv * RISK_PER_TRADE;
        double slDollars = price * STOP_LOSS_PCT / 100;
        if (slDollars <= 0) {
            slDollars = atr > 0 ? atr : price * 0.02;
        }
        double qty = Math.min(riskDollars / slDollars, pv * MAX_POSITION_PCT / price);
        return Math.max(1.0, Math.rint(qty));
    }

    private void openTrade(String sym, String ts, double barOpen, double atr, double posMult) {
        double pv = cash + positions.values().stream().mapToDouble(p -> p.qty * p.entry).sum();
        double entry = round(barOpen * (1 + SLIPPAGE), 4);
        double qty = Math.max(1.0, Math.rint(calcQty(pv, entry, atr) * posMult));
        double cost = entry * qty;
        if (cost > cash) {
            qty = Math.max(1.0, Math.rint(cash / entry));
            cost = entry * qty;
        }
        if (qty < 1 || cost > cash) {
            return;
        }
        Pos pos = new Pos();
        pos.qty = qty;
        pos.entry = entry;
        pos.sl = round(entry * (1 - STOP_LOSS_PCT / 100), 4);
        pos.tp = round(entry * (1 + TAKE_PROFIT_PCT / 100), 4);
        pos.entryTs = ts;
        cash -= cost;
        positions.put(sym, pos);
    }

    private void closeTrade(String sym, String exitTs, double exitRaw, String reason, String dateStr) {
        Pos pos = positions.remove(sym);
        double ep = round(exitRaw * (1 - SLIPPAGE), 4);
        cash += ep * pos.qty;
        double pnl = ep * pos.qty - pos.entry * pos.qty;
        double pnlPct = (ep / pos.entry - 1) * 100;
        trades.add(new Trade(sym, dateStr, pos.entryTs, exitTs, pos.entry, ep, pos.qty, reason,
                round(pnl, 2), round(pnlPct, 2)));
        dailyClosed.add(sym);
    }

    // ── Watch-list selection (prior-day ATR%) ──

    private List<String> selectWatchList(List<String> tickers, LocalDate priorDay) {
        log.info("  Ranking {} tickers by volatility…", tickers.size());
        Instant start = priorDay.minusDays(20).atStartOfDay(ET).toInstant();
        Instant end = priorDay.plusDays(1).atStartOfDay(ET).toInstant();
        Map<String, Double> scores = new LinkedHashMap<>();
        for (String sym : tickers) {
            try {
                List<Bar> df = alpaca.getBarsBetween(sym, "1Day", start, end);
                if (df.size() < 5) {
                    continue;
                }
                int n = df.size();
                double num = 0, den = 0;
                double atr = Double.NaN;
                int count = 0;
                double decay = 1 - 1.0 / 14;     // com=13
                for (int i = 0; i < n; i++) {
                    double tr = i == 0 ? df.get(0).high() - df.get(0).low()
                            : Math.max(df.get(i).high() - df.get(i).low(),
                            Math.max(Math.abs(df.get(i).high() - df.get(i - 1).close()),
                                    Math.abs(df.get(i).low() - df.get(i - 1).close())));
                    num = tr + decay * num;
                    den = 1 + decay * den;
                    count++;
                    if (count >= 5) {
                        atr = num / den;     // ewm(com=13, min_periods=5)
                    }
                }
                double price = df.get(n - 1).close();
                scores.put(sym, (price > 0 && !Double.isNaN(atr)) ? atr / price : 0.0);
            } catch (RuntimeException ignored) {
                // skip
            }
        }
        List<String> ranked = scores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .map(Map.Entry::getKey).toList();
        List<String> watch = ranked.size() >= WATCH_LIST_SIZE ? ranked.subList(0, WATCH_LIST_SIZE) : ranked;
        log.info("  Watch list ({}): {}", watch.size(), watch.size() > 10 ? watch.subList(0, 10) + "…" : watch);
        return watch;
    }

    // ── VIX regime for a backtest day ──

    private String fetchVixRegime(LocalDate day) {
        try {
            long dayTs = day.atStartOfDay(ET).toEpochSecond();
            List<double[]> vix = yahooPairs("%5EVIX", "120d");
            List<double[]> spy = yahooPairs("SPY", "10d");
            List<double[]> pastVix = vix.stream().filter(p -> p[0] < dayTs).toList();
            if (pastVix.isEmpty()) {
                return "NORMAL";
            }
            double vixCurrent = pastVix.get(pastVix.size() - 1)[1];
            double vixPrev = pastVix.size() >= 2 ? pastVix.get(pastVix.size() - 2)[1] : vixCurrent;
            boolean rising = vixCurrent > vixPrev;
            int lookback = Math.min(90, pastVix.size() - 1);
            double avg = vixCurrent;
            if (lookback > 0) {
                double s = 0;
                for (int i = pastVix.size() - lookback - 1; i < pastVix.size() - 1; i++) {
                    s += pastVix.get(i)[1];
                }
                avg = s / lookback;
            }
            List<double[]> pastSpy = spy.stream().filter(p -> p[0] < dayTs).toList();
            double spyChange = 0;
            if (pastSpy.size() >= 2) {
                spyChange = (pastSpy.get(pastSpy.size() - 1)[1] - pastSpy.get(pastSpy.size() - 2)[1])
                        / pastSpy.get(pastSpy.size() - 2)[1] * 100;
            }
            if (vixCurrent > avg && rising && spyChange < -1.0) {
                return "CRISIS";
            }
            return vixCurrent > avg ? "HIGH_VOL" : "NORMAL";
        } catch (RuntimeException e) {
            log.warn("VIX regime fetch failed for {}: {} — NORMAL", day, e.getMessage());
            return "NORMAL";
        }
    }

    private List<double[]> yahooPairs(String symbol, String range) {
        try {
            String url = "https://query1.finance.yahoo.com/v8/finance/chart/" + symbol
                    + "?interval=1d&range=" + range;
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "Mozilla/5.0").timeout(Duration.ofSeconds(10)).GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode result = mapper.readTree(resp.body()).path("chart").path("result").path(0);
            JsonNode tsNode = result.path("timestamp");
            JsonNode clNode = result.path("indicators").path("quote").path(0).path("close");
            List<double[]> out = new ArrayList<>();
            for (int i = 0; i < tsNode.size(); i++) {
                if (!clNode.path(i).isNull()) {
                    out.add(new double[]{tsNode.path(i).asLong(), clNode.path(i).asDouble()});
                }
            }
            return out;
        } catch (IOException e) {
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    // ── Reporting ──

    private void printReport() {
        if (trades.isEmpty()) {
            System.out.println("\nNo trades executed.");
            return;
        }
        double totalPnl = trades.stream().mapToDouble(Trade::pnl).sum();
        long wins = trades.stream().filter(t -> t.pnl() > 0).count();
        long losses = trades.stream().filter(t -> t.pnl() < 0).count();
        double winRate = (double) wins / trades.size() * 100;
        double avgWin = trades.stream().filter(t -> t.pnl() > 0).mapToDouble(Trade::pnl).average().orElse(0);
        double avgLoss = trades.stream().filter(t -> t.pnl() < 0).mapToDouble(Trade::pnl).average().orElse(0);

        double peak = STARTING_CAPITAL, maxDd = 0;
        for (Map<String, Object> e : equityCurve) {
            double eq = ((Number) e.get("equity")).doubleValue();
            peak = Math.max(peak, eq);
            maxDd = Math.max(maxDd, (peak - eq) / peak * 100);
        }
        double finalEquity = equityCurve.isEmpty() ? STARTING_CAPITAL + totalPnl
                : ((Number) equityCurve.get(equityCurve.size() - 1).get("equity")).doubleValue();
        double totalReturn = (finalEquity / STARTING_CAPITAL - 1) * 100;

        System.out.println("\n" + "=".repeat(70));
        System.out.println("  BACKTEST RESULTS  —  Apr 14-22, 2026  —  $100,000 starting capital");
        System.out.println("=".repeat(70));
        System.out.printf("  Final equity        : $%,12.2f%n", finalEquity);
        System.out.printf("  Total P&L           : $%+,12.2f   (%+.2f%%)%n", totalPnl, totalReturn);
        System.out.printf("  Max drawdown        : %.2f%%%n", maxDd);
        System.out.printf("  Total trades        : %d%n", trades.size());
        System.out.printf("  Win / Loss          : %d / %d  (win rate %.1f%%)%n", wins, losses, winRate);
        System.out.printf("  Avg winning trade   : $%+.2f%n", avgWin);
        System.out.printf("  Avg losing trade    : $%+.2f%n", avgLoss);
        System.out.println("=".repeat(70));

        writeCsv();
        store.writeJson(paths.baseDir().resolve("backtest_equity.json"), equityCurve);
        System.out.println("\n  Trade log saved to: " + paths.baseDir().resolve("backtest_trades.csv"));
        System.out.println("  Equity curve saved to: " + paths.baseDir().resolve("backtest_equity.json"));
    }

    private void writeCsv() {
        StringBuilder sb = new StringBuilder("symbol,date,entry_ts,exit_ts,entry_price,exit_price,qty,exit_reason,pnl,pnl_pct\n");
        for (Trade t : trades) {
            sb.append(String.format("%s,%s,%s,%s,%s,%s,%s,%s,%s,%s%n", t.symbol(), t.date(), t.entryTs(),
                    t.exitTs(), t.entryPrice(), t.exitPrice(), t.qty(), t.exitReason(), t.pnl(), t.pnlPct()));
        }
        try {
            Files.writeString(paths.baseDir().resolve("backtest_trades.csv"), sb.toString());
        } catch (IOException e) {
            log.warn("Could not write trade CSV: {}", e.getMessage());
        }
    }

    private static double round(double v, int dp) {
        return BigDecimal.valueOf(v).setScale(dp, RoundingMode.HALF_EVEN).doubleValue();
    }
}
