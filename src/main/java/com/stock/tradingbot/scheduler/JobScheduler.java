package com.stock.tradingbot.scheduler;

import com.stock.tradingbot.agents.LearningAgent;
import com.stock.tradingbot.agents.PositionRepository;
import com.stock.tradingbot.agents.ResearchAgent;
import com.stock.tradingbot.agents.TradingAgent;
import com.stock.tradingbot.agents.WatchListAgent;
import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.core.AlpacaClient;
import com.stock.tradingbot.core.model.Position;
import com.stock.tradingbot.market.MarketCalendar;
import com.stock.tradingbot.market.VixRegime;
import com.stock.tradingbot.market.VolatilityScreener;
import com.stock.tradingbot.ops.Watchdog;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * APScheduler replacement — Spring {@code @Scheduled} cron jobs on the ET zone, matching the
 * Python {@code main.py} schedule. Trade/monitor jobs apply the 9:30–3:55 window guard.
 */
@Component
public class JobScheduler {

    private static final Logger log = LoggerFactory.getLogger(JobScheduler.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final String Z = "America/New_York";

    private final AppProperties props;
    private final BotPaths paths;
    private final StateStore store;
    private final VolatilityScreener screener;
    private final VixRegime vixRegime;
    private final WatchListAgent watchList;
    private final ResearchAgent research;
    private final TradingAgent trading;
    private final LearningAgent learning;
    private final PositionRepository positions;
    private final AlpacaClient alpaca;
    private final MarketCalendar marketCalendar;
    private final Watchdog watchdog;

    public JobScheduler(AppProperties props, BotPaths paths, StateStore store,
                        VolatilityScreener screener, VixRegime vixRegime, WatchListAgent watchList,
                        ResearchAgent research, TradingAgent trading, LearningAgent learning,
                        PositionRepository positions, AlpacaClient alpaca, MarketCalendar marketCalendar,
                        Watchdog watchdog) {
        this.props = props;
        this.paths = paths;
        this.store = store;
        this.screener = screener;
        this.vixRegime = vixRegime;
        this.watchList = watchList;
        this.research = research;
        this.trading = trading;
        this.learning = learning;
        this.positions = positions;
        this.alpaca = alpaca;
        this.marketCalendar = marketCalendar;
        this.watchdog = watchdog;
    }

    /** Market-holiday gate: cron fires on weekdays, but Juneteenth/Thanksgiving/etc. are closed. */
    private boolean marketClosedToday() {
        return !marketCalendar.isTradingDay(LocalDate.now(ET));
    }

    /** True on weekdays between 9:30 AM and 3:55 PM ET. */
    static boolean withinTradingWindow(ZonedDateTime now) {
        if (now.getDayOfWeek() == DayOfWeek.SATURDAY || now.getDayOfWeek() == DayOfWeek.SUNDAY) {
            return false;
        }
        int h = now.getHour();
        int m = now.getMinute();
        if (h < 9 || (h == 9 && m < 30)) {
            return false;
        }
        return h <= 15 && !(h == 15 && m >= 55);
    }

    @Scheduled(cron = "0 45 8 * * MON-FRI", zone = Z)
    public void jobVolatilityScreener() {
        if (marketClosedToday()) {
            log.info("Market closed today (holiday) — skipping volatility screener.");
            return;
        }
        log.info("━━━ VOLATILITY SCREENER ━━━");
        screener.run();
    }

    @Scheduled(cron = "0 55 8 * * MON-FRI", zone = Z)
    public void jobVixRegime() {
        if (marketClosedToday()) {
            return;
        }
        log.info("━━━ VIX REGIME ━━━");
        vixRegime.fetch();
    }

    @Scheduled(cron = "0 0 9 * * MON-FRI", zone = Z)
    public void jobWatchList() {
        if (marketClosedToday()) {
            return;
        }
        log.info("━━━ WATCH LIST AGENT ━━━");
        positions.resetDailyClosed();
        watchList.run();
    }

    @Scheduled(cron = "0 15 9 * * MON-FRI", zone = Z)
    public void jobResearch() {
        if (marketClosedToday()) {
            return;
        }
        log.info("━━━ RESEARCH AGENT ━━━");
        research.run(researchWatchList());
    }

    @Scheduled(cron = "0 */10 9-15 * * MON-FRI", zone = Z)
    public void jobTrading() {
        if (marketClosedToday() || !withinTradingWindow(ZonedDateTime.now(ET))) {
            return;
        }
        log.info("━━━ TRADING CYCLE ━━━");
        trading.runTradingCycle();
    }

    // Fires at :30s every minute — deliberately offset from jobTrading (:00s every 10 min) so the
    // monitor never runs in the same second an entry order is placed. The order-status confirmation
    // in reconcileBracket() is the real guard against phantom fills; this is defense in depth.
    @Scheduled(cron = "30 * 9-15 * * MON-FRI", zone = Z)
    public void jobPositionMonitor() {
        if (marketClosedToday() || !withinTradingWindow(ZonedDateTime.now(ET))) {
            return;
        }
        trading.runPositionMonitor();
    }

    @Scheduled(cron = "0 55 15 * * MON-FRI", zone = Z)
    public void jobForceClose() {
        if (marketClosedToday()) {
            return;   // nothing opened today; can't trade on a holiday anyway
        }
        log.info("━━━ FORCE CLOSE ALL POSITIONS ━━━");
        trading.forceCloseAll();
    }

    @Scheduled(cron = "0 15 16 * * MON-FRI", zone = Z)
    public void jobLearning() {
        if (marketClosedToday()) {
            return;
        }
        log.info("━━━ LEARNING AGENT ━━━");
        learning.run();
    }

    @Scheduled(cron = "0 */30 * * * MON-FRI", zone = Z)
    public void jobHeartbeat() {
        String now = ZonedDateTime.now(ET).toLocalTime().withNano(0).toString();
        int n = positions.loadOpenPositions().size();
        try {
            var acct = alpaca.getAccount();
            double dayPnl = acct.lastEquity() > 0 ? acct.portfolioValue() - acct.lastEquity() : 0.0;
            java.util.Collection<Position> live = alpaca.getPositions().values();
            double unrealized = live.stream().mapToDouble(Position::unrealizedPl).sum();
            log.info("♥ HEARTBEAT {} ET | open: {} | equity ${} | day P&L ${} | unrealized ${}",
                    now, n, fmt(acct.portfolioValue()), fmt(dayPnl), fmt(unrealized));
            for (Position p : live) {
                log.info("    {} {}x @ ${} | mkt ${} | uP&L ${} ({}%)", p.symbol(), (long) p.qty(),
                        fmt(p.avgEntryPrice()), fmt(p.marketValue()), fmt(p.unrealizedPl()),
                        fmt(p.unrealizedPlpc() * 100));
            }
        } catch (RuntimeException e) {
            log.info("♥ HEARTBEAT {} ET | open: {} (account snapshot unavailable: {})", now, n, e.getMessage());
        }
        watchdog.beat();
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.US, "%.2f", v);
    }

    List<String> researchWatchList() {
        List<String> wl = store.readLines(paths.watchListFile());
        if (!wl.isEmpty()) {
            return wl;
        }
        List<String> universe = watchList.loadUniverse();
        return universe.size() > props.watchListMax() ? universe.subList(0, props.watchListMax()) : universe;
    }
}
