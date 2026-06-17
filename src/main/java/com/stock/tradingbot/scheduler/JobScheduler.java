package com.stock.tradingbot.scheduler;

import com.stock.tradingbot.agents.LearningAgent;
import com.stock.tradingbot.agents.PositionRepository;
import com.stock.tradingbot.agents.ResearchAgent;
import com.stock.tradingbot.agents.TradingAgent;
import com.stock.tradingbot.agents.WatchListAgent;
import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.market.VixRegime;
import com.stock.tradingbot.market.VolatilityScreener;
import com.stock.tradingbot.ops.Watchdog;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.time.DayOfWeek;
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
    private final Watchdog watchdog;

    public JobScheduler(AppProperties props, BotPaths paths, StateStore store,
                        VolatilityScreener screener, VixRegime vixRegime, WatchListAgent watchList,
                        ResearchAgent research, TradingAgent trading, LearningAgent learning,
                        PositionRepository positions, Watchdog watchdog) {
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
        this.watchdog = watchdog;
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
        log.info("━━━ VOLATILITY SCREENER ━━━");
        screener.run();
    }

    @Scheduled(cron = "0 55 8 * * MON-FRI", zone = Z)
    public void jobVixRegime() {
        log.info("━━━ VIX REGIME ━━━");
        vixRegime.fetch();
    }

    @Scheduled(cron = "0 0 9 * * MON-FRI", zone = Z)
    public void jobWatchList() {
        log.info("━━━ WATCH LIST AGENT ━━━");
        positions.resetDailyClosed();
        watchList.run();
    }

    @Scheduled(cron = "0 15 9 * * MON-FRI", zone = Z)
    public void jobResearch() {
        log.info("━━━ RESEARCH AGENT ━━━");
        research.run(researchWatchList());
    }

    @Scheduled(cron = "0 */10 9-15 * * MON-FRI", zone = Z)
    public void jobTrading() {
        if (!withinTradingWindow(ZonedDateTime.now(ET))) {
            return;
        }
        log.info("━━━ TRADING CYCLE ━━━");
        trading.runTradingCycle();
    }

    @Scheduled(cron = "0 * 9-15 * * MON-FRI", zone = Z)
    public void jobPositionMonitor() {
        if (!withinTradingWindow(ZonedDateTime.now(ET))) {
            return;
        }
        trading.runPositionMonitor();
    }

    @Scheduled(cron = "0 55 15 * * MON-FRI", zone = Z)
    public void jobForceClose() {
        log.info("━━━ FORCE CLOSE ALL POSITIONS ━━━");
        trading.forceCloseAll();
    }

    @Scheduled(cron = "0 15 16 * * MON-FRI", zone = Z)
    public void jobLearning() {
        log.info("━━━ LEARNING AGENT ━━━");
        learning.run();
    }

    @Scheduled(cron = "0 */30 * * * MON-FRI", zone = Z)
    public void jobHeartbeat() {
        int n = positions.loadOpenPositions().size();
        log.info("♥ HEARTBEAT — bot alive | {} ET | open positions: {}",
                ZonedDateTime.now(ET).toLocalTime().withNano(0), n);
        watchdog.beat();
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
