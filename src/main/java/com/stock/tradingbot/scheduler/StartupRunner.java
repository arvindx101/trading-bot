package com.stock.tradingbot.scheduler;

import com.stock.tradingbot.agents.PositionRepository;
import com.stock.tradingbot.agents.TradeJournal;
import com.stock.tradingbot.agents.TradingAgent;
import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.core.AlpacaClient;
import com.stock.tradingbot.core.model.Position;
import com.stock.tradingbot.ops.SingleInstanceLock;
import com.stock.tradingbot.ops.Watchdog;
import com.stock.tradingbot.persistence.BotPaths;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Startup sequence — Java port of {@code main.main()}: single-instance lock, key validation,
 * watchdog, position reconciliation, and pre-market agent catch-up. Disabled in tests
 * ({@code bot.startup.enabled=false}).
 */
@Component
@ConditionalOnProperty(name = "bot.startup.enabled", havingValue = "true", matchIfMissing = true)
public class StartupRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StartupRunner.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");

    private final AppProperties props;
    private final BotPaths paths;
    private final AlpacaClient alpaca;
    private final PositionRepository positions;
    private final TradeJournal journal;
    private final TradingAgent trading;
    private final JobScheduler jobs;
    private final SingleInstanceLock lock;
    private final Watchdog watchdog;

    public StartupRunner(AppProperties props, BotPaths paths, AlpacaClient alpaca,
                         PositionRepository positions, TradeJournal journal, TradingAgent trading,
                         JobScheduler jobs, SingleInstanceLock lock, Watchdog watchdog) {
        this.props = props;
        this.paths = paths;
        this.alpaca = alpaca;
        this.positions = positions;
        this.journal = journal;
        this.trading = trading;
        this.jobs = jobs;
        this.lock = lock;
        this.watchdog = watchdog;
    }

    @Override
    public void run(ApplicationArguments args) {
        lock.acquire();
        log.info("Trading Bot initialising…");

        if (isBlank(props.alpacaApiKey()) || isBlank(props.alpacaSecretKey())) {
            log.error("Missing ALPACA_API_KEY / ALPACA_SECRET_KEY in .env");
            System.exit(1);
        }
        if (isBlank(props.anthropicApiKey())) {
            log.error("Missing ANTHROPIC_API_KEY in .env");
            System.exit(1);
        }

        if ("cash".equalsIgnoreCase(props.accountMode())) {
            try {
                var acct = alpaca.getAccount();
                if (!acct.isCashAccount()) {
                    // Refuse to run: cash-mode logic (GFV/settlement firewall) assumes a cash
                    // account, and a margin account is subject to FINRA Pattern-Day-Trader rules
                    // (≤3 day trades / 5 business days under $25k). Trading this intraday strategy
                    // on a margin account would trip PDT. Abort rather than silently mismatch.
                    log.error("FATAL: account-mode=cash but Alpaca reports a MARGIN account "
                            + "(multiplier={}). This intraday strategy would trip Pattern-Day-Trader "
                            + "rules on margin. Convert the Alpaca account to cash, or set "
                            + "account-mode=standard if you accept PDT exposure. Aborting.",
                            acct.multiplier());
                    System.exit(1);
                }
                log.info("Cash-account mode active (multiplier=1) — PDT rules do not apply.");
            } catch (RuntimeException e) {
                // A transient API error must not brick startup, but we also must not trade blind:
                // warn loudly so the mismatch can't pass silently.
                log.warn("Could not verify Alpaca account type for cash-mode PDT check: {} "
                        + "— proceeding, but confirm the account is cash (multiplier=1).", e.getMessage());
            }
        }

        watchdog.start();
        reconcilePositions();
        catchupMissedAgents();
        log.info("Bot is live.");
    }

    void reconcilePositions() {
        log.info("RECONCILE: Checking Alpaca positions against local state…");
        try {
            Map<String, Position> alpacaPositions = alpaca.getPositions();
            Map<String, Map<String, Object>> local = positions.loadOpenPositions();
            String now = OffsetDateTime.now(ET).toString();
            boolean changed = false;

            // 1. Open in Alpaca but missing locally → restore with default SL/TP.
            for (var e : alpacaPositions.entrySet()) {
                if (!local.containsKey(e.getKey())) {
                    Position ap = e.getValue();
                    double entry = ap.avgEntryPrice();
                    Map<String, Object> pos = new LinkedHashMap<>();
                    pos.put("symbol", e.getKey());
                    pos.put("qty", (double) (long) ap.qty());
                    pos.put("entry_price", entry);
                    pos.put("stop_loss_pct", props.stopLossPct());
                    pos.put("take_profit_pct", props.takeProfitPct());
                    pos.put("stop_loss_price", round(entry * (1 - props.stopLossPct() / 100), 2));
                    pos.put("take_profit_price", round(entry * (1 + props.takeProfitPct() / 100), 2));
                    pos.put("bracket_order_id", null);
                    pos.put("timestamp", now);
                    pos.put("entry_composite_score", null);
                    pos.put("entry_sentiment_score", null);
                    pos.put("claude_reasoning", "Restored at startup — original entry data unavailable.");
                    pos.put("indicator_signals", Map.of());
                    pos.put("entry_indicators", Map.of());
                    local.put(e.getKey(), pos);
                    changed = true;
                    log.warn("RECONCILE: {} open in Alpaca but missing locally — restored.", e.getKey());
                }
            }

            // 2. In local state but gone from Alpaca → a bracket filled while offline.
            for (String symbol : new ArrayList<>(local.keySet())) {
                if (!alpacaPositions.containsKey(symbol)) {
                    Map<String, Object> pos = local.get(symbol);
                    double exitPrice;
                    try {
                        exitPrice = alpaca.getLatestPrice(symbol);
                    } catch (RuntimeException ex) {
                        exitPrice = ((Number) pos.get("entry_price")).doubleValue();
                    }
                    Map<String, Object> record = journal.buildCloseRecord(
                            symbol, pos, exitPrice, "bracket_filled_while_bot_offline", now, null);
                    journal.append(record);
                    local.remove(symbol);
                    changed = true;
                    log.warn("RECONCILE: {} gone from Alpaca — bracket fired offline. P&L≈{}%",
                            symbol, record.get("pnl_pct"));
                }
            }

            if (changed) {
                positions.saveOpenPositions(local);
            }
            log.info("RECONCILE: {} position(s) active{}.", local.size(),
                    changed ? " (state updated)" : " — in sync");

            // 3. Starting after 3:55 PM ET with open positions → force-close now.
            ZonedDateTime z = ZonedDateTime.now(ET);
            boolean pastForceClose = z.getHour() > 15 || (z.getHour() == 15 && z.getMinute() >= 55);
            if (pastForceClose && !local.isEmpty()) {
                log.warn("RECONCILE: after 3:55 PM with {} open — force-closing now.", local.size());
                trading.forceCloseAll();
            }
        } catch (RuntimeException e) {
            log.error("RECONCILE: Failed — {} (check Alpaca dashboard manually)", e.toString());
        }
    }

    void catchupMissedAgents() {
        ZonedDateTime now = ZonedDateTime.now(ET);
        if (now.getDayOfWeek().getValue() >= 6) {
            return;
        }
        int h = now.getHour();
        int m = now.getMinute();
        if (h > 16 || (h == 16 && m >= 15)) {
            log.info("CATCHUP: post-market start — skipping.");
            return;
        }
        if (!(h > 8 || (h == 8 && m >= 45))) {
            log.info("CATCHUP: too early (before 8:45) — skipping.");
            return;
        }
        log.info("CATCHUP: checking for missed pre-market agents…");

        if (!fileFromToday(paths.dailyTradeableFile())) {
            jobs.jobVolatilityScreener();
        }
        if (!fileFromToday(paths.vixRegimeFile())) {
            jobs.jobVixRegime();
        }
        if (!fileFromToday(paths.watchListFile())) {
            jobs.jobWatchList();
        }
        boolean marketStillOpen = h < 15 || (h == 15 && m < 50);
        if (marketStillOpen && !fileFromToday(paths.researchReportFile())) {
            log.info("CATCHUP: research stale — launching in background thread…");
            Thread t = new Thread(jobs::jobResearch, "catchup-research");
            t.setDaemon(true);
            t.start();
        }
        log.info("CATCHUP: done.");
    }

    private boolean fileFromToday(Path path) {
        try {
            if (!Files.exists(path)) {
                return false;
            }
            LocalDate mod = Files.getLastModifiedTime(path).toInstant().atZone(ET).toLocalDate();
            return mod.equals(LocalDate.now(ET));
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static double round(double v, int dp) {
        return BigDecimal.valueOf(v).setScale(dp, RoundingMode.HALF_EVEN).doubleValue();
    }
}
