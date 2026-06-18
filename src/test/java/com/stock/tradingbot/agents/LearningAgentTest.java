package com.stock.tradingbot.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.when;

import com.stock.tradingbot.llm.ClaudeClient;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

/**
 * Learning-loop quality guards: outlier/no-signal exclusion, code-side clamping, regularized
 * weight updates, and grounded (score↔P&L) credit. Config comes from application.yml
 * (min-trades 25, max-abs-pnl 25, max-weight-step 5, rate 0.5, decay 0.1).
 */
@SpringBootTest
class LearningAgentTest {

    @Autowired
    private LearningAgent agent;
    @MockBean
    private ClaudeClient claude;
    @MockBean
    private TradeJournal journal;

    private static Map<String, Object> close(String symbol, String reason, double pnlPct, String ts) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("type", "CLOSE");
        t.put("symbol", symbol);
        t.put("close_reason", reason);
        t.put("pnl_pct", pnlPct);
        t.put("pnl_dollar", pnlPct * 10);
        t.put("timestamp", ts + "T15:55:00-04:00");
        return t;
    }

    // ── fix 3: outlier / no-signal exclusion ──

    @Test
    void keepForLearningExcludesNoSignalAndOutliers() {
        assertThat(LearningAgent.keepForLearning(close("AUGO", "monitor_take_profit", 7.0, "2026-06-17"), 25.0)).isTrue();
        // no-signal phantom exit
        assertThat(LearningAgent.keepForLearning(close("SSRM", "bracket_filled_unknown_leg", -0.2, "2026-06-17"), 25.0)).isFalse();
        // bad-tick outlier (PARR -50%)
        assertThat(LearningAgent.keepForLearning(close("PARR", "monitor_stop_loss", -50.0, "2026-06-17"), 25.0)).isFalse();
        // not a CLOSE
        Map<String, Object> buy = new LinkedHashMap<>();
        buy.put("type", "BUY");
        assertThat(LearningAgent.keepForLearning(buy, 25.0)).isFalse();
    }

    // ── fix 1: accumulate; window + filters applied ──

    @Test
    void recentClosedTradesAppliesWindowAndFilters() {
        LocalDate today = LocalDate.of(2026, 6, 18);
        when(journal.load()).thenReturn(List.of(
                close("AUGO", "monitor_take_profit", 7.0, "2026-06-17"),     // in window, kept
                close("EZPW", "monitor_stop_loss", -7.5, "2026-06-16"),      // in window, kept
                close("SSRM", "bracket_filled_unknown_leg", -0.2, "2026-06-17"), // no-signal, dropped
                close("PARR", "monitor_stop_loss", -50.0, "2026-06-17"),     // outlier, dropped
                close("OLD", "monitor_take_profit", 3.0, "2026-04-01")));    // older than 30d, dropped

        var batch = agent.recentClosedTrades(null, today);

        assertThat(batch).extracting(t -> t.get("symbol")).containsExactlyInAnyOrder("AUGO", "EZPW");
    }

    // ── fix 2: code-side param clamping ──

    @Test
    void clampParamEnforcesStepAndBounds() {
        // step-limited to ±5 from current 72 → 77, within bounds [30,80], integer
        assertThat(LearningAgent.clampParam("rsi_buy_max", 100, 72)).isEqualTo(77);
        assertThat(LearningAgent.clampParam("rsi_buy_max", 5, 72)).isEqualTo(67);
        // vwap_slope_min step ±0.2 from -0.2 → -0.4 (bound floor -1.0)
        assertThat((double) LearningAgent.clampParam("vwap_slope_min", -5.0, -0.2)).isEqualTo(-0.4);
        // junk → rejected
        assertThat(LearningAgent.clampParam("stop_loss_pct", "abc", 3.0)).isNull();
    }

    // ── fix 6: clamp + regularize + renormalize ──

    @Test
    void weightUpdateClampsRegularizesAndRenormalizes() {
        Map<String, Double> current = new LinkedHashMap<>(Map.of("A", 50.0, "B", 50.0));
        // proposed +10 on A is clamped to +5; lr 0.5 → +2.5; decay term 0 (A==mean)
        Map<String, Double> out = agent.applyWeightUpdate(current, Map.of("A", 10.0));

        assertThat(out.values().stream().mapToDouble(Double::doubleValue).sum()).isCloseTo(100.0, within(0.05));
        assertThat(out.get("A")).isGreaterThan(out.get("B"));   // A nudged up, then renormalized
    }

    // ── fix 4: grounded credit from indicator reading vs realized P&L ──

    @Test
    void groundedDeltasRewardCorrectIndicatorReadings() {
        // RSI=75 → bullish sub-score (+); pair with a winning trade → RSI should get a positive delta.
        Map<String, Object> winner = close("WIN", "monitor_take_profit", 4.0, "2026-06-17");
        winner.put("entry_indicators", Map.of("rsi", 75.0));   // other fields default to neutral (0)

        Map<String, Double> deltas = agent.groundedDeltas(List.of(winner));

        assertThat(deltas.get("RSI")).isGreaterThan(0.0);
        // bullish RSI before a loss → negative credit
        Map<String, Object> loser = close("LOSS", "monitor_stop_loss", -4.0, "2026-06-17");
        loser.put("entry_indicators", Map.of("rsi", 75.0));
        assertThat(agent.groundedDeltas(List.of(loser)).get("RSI")).isLessThan(0.0);
    }

    // ── fix 5: a change that regressed forward gets reverted (margin 0.1) ──

    @Test
    void regressedTriggersOnlyOnWorseForwardPerformance() {
        assertThat(agent.regressed(0.0, 0.5)).isTrue();    // 0.0 < 0.5 − 0.1 → revert
        assertThat(agent.regressed(0.45, 0.5)).isFalse();  // within margin → keep
        assertThat(agent.regressed(0.6, 0.5)).isFalse();   // improved → keep
    }
}
