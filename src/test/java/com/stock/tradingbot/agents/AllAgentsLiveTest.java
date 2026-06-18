package com.stock.tradingbot.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.core.AlpacaClient;
import com.stock.tradingbot.core.IndicatorEngine;
import com.stock.tradingbot.core.IndicatorValues;
import com.stock.tradingbot.market.VixRegime;
import com.stock.tradingbot.market.VixRegimeData;
import com.stock.tradingbot.market.VolatilityScreener;
import com.stock.tradingbot.scheduler.JobScheduler;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * End-to-end live smoke test: invokes every agent in pipeline order and confirms each returns
 * data. Hits real Alpaca / Yahoo / Claude / RSS with the .env keys. Run with:
 * {@code mvn test -Plive -Dtest=AllAgentsLiveTest}
 *
 * <p>Does NOT place orders — it exercises the trading agent's decision brain (indicators +
 * Claude) directly rather than running a full cycle.
 */
@Tag("live")
@SpringBootTest
class AllAgentsLiveTest {

    @Autowired private VolatilityScreener screener;
    @Autowired private VixRegime vix;
    @Autowired private WatchListAgent watchList;
    @Autowired private ResearchAgent research;
    @Autowired private TradingAgent trading;
    @Autowired private LearningAgent learning;
    @Autowired private AlpacaClient alpaca;
    @Autowired private IndicatorEngine engine;
    @Autowired private WeightsStore weights;
    @Autowired private JobScheduler scheduler;
    @Autowired private AppProperties props;

    @Test
    void everyAgentReturnsData() {
        System.out.println("\n══════════ ALL-AGENTS LIVE CHECK ══════════");

        // 1) Volatility screener → tradeable universe
        List<String> tradeable = screener.run();
        assertThat(tradeable).as("screener output").isNotEmpty();
        System.out.printf("1. Screener        → %d tradeable tickers (e.g. %s)%n",
                tradeable.size(), tradeable.subList(0, Math.min(5, tradeable.size())));

        // 2) VIX regime
        VixRegimeData regime = vix.fetch();
        assertThat(regime.regime()).isIn("NORMAL", "HIGH_VOL", "CRISIS");
        assertThat(regime.vixCurrent()).isGreaterThan(0);
        System.out.printf("2. VIX regime      → %s (VIX=%.2f, 90d=%.2f, SPY=%+.2f%%)%n",
                regime.regime(), regime.vixCurrent(), regime.vixAvg90d(), regime.spyChangePct());

        // 3) Watch-list agent (Claude pick)
        List<String> watch = watchList.run();
        assertThat(watch).as("watch list").isNotEmpty();
        System.out.printf("3. Watch list      → %d stocks: %s%n", watch.size(), watch);

        // 4) Research agent (limit to 2 symbols to keep it quick)
        List<String> subset = watch.subList(0, Math.min(2, watch.size()));
        Map<String, Object> report = research.run(subset);
        assertThat(report).containsKeys(subset.toArray(new String[0]));
        for (String s : subset) {
            @SuppressWarnings("unchecked")
            Map<String, Object> e = (Map<String, Object>) report.get(s);
            System.out.printf("4. Research %-6s → sentiment=%s(%s) summary=%s%n",
                    s, e.get("sentiment_label"), e.get("sentiment_score"), e.get("summary"));
        }

        // 5) Trading agent brain: indicators + Claude decision (no orders placed)
        String sym = watch.get(0);
        Map<String, Double> w = weights.load();
        IndicatorValues iv = engine.compute(sym,
                alpaca.getIntradayBars(sym, props.barsLookback()),
                alpaca.getDailyBars(sym, 8), null, w);
        assertThat(iv).as("indicators for " + sym).isNotNull();
        Map<String, Map<String, Object>> decisions = trading.askClaudeBatch(
                List.of(new TradingAgent.BatchItem(sym, iv, null)), report, "", w);
        assertThat(decisions.get(sym)).containsKey("action");
        System.out.printf("5. Trading %-7s → composite=%.1f signal=%s | Claude=%s (%s)%n",
                sym, iv.compositeScore(), iv.signal(),
                decisions.get(sym).get("action"), decisions.get(sym).get("reasoning"));

        // 6) Learning agent — exercises its data path (recent clean trades) and runs safely.
        List<Map<String, Object>> closed = learning.recentClosedTrades(
                null, java.time.LocalDate.now(java.time.ZoneId.of("America/New_York")));
        assertThat(closed).isNotNull();
        assertThatNoException().isThrownBy(() -> learning.run());
        System.out.printf("6. Learning        → %d recent clean trades (updates when batch is large enough)%n",
                closed.size());

        // 7) Heartbeat — live portfolio progress snapshot (equity, day P&L, unrealized P&L)
        assertThatNoException().isThrownBy(scheduler::jobHeartbeat);
        System.out.println("7. Heartbeat       → live portfolio snapshot logged (see above)");

        System.out.println("═══════════════════════════════════════════\n");
    }
}
