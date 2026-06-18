package com.stock.tradingbot.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.stock.tradingbot.llm.ClaudeClient;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

/**
 * The learner must not train on no-signal phantom exits. Guards against the 2026-06-17
 * incident where premature {@code bracket_filled_unknown_leg} reconciliations poisoned the
 * indicator weights and strategy memory.
 */
@SpringBootTest
class LearningAgentTest {

    private static final ZoneId ET = ZoneId.of("America/New_York");

    @Autowired
    private LearningAgent agent;
    @MockBean
    private ClaudeClient claude;
    @MockBean
    private TradeJournal journal;

    private static Map<String, Object> close(String symbol, String reason, double pnl, String ts) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("type", "CLOSE");
        t.put("symbol", symbol);
        t.put("close_reason", reason);
        t.put("pnl_dollar", pnl);
        t.put("timestamp", ts);
        return t;
    }

    @Test
    void unknownLegPhantomExitsAreExcludedFromLearning() {
        String today = LocalDate.now(ET).toString() + "T11:00:00-04:00";
        when(journal.load()).thenReturn(List.of(
                close("AUGO", "monitor_take_profit", 34.30, today),
                close("EZPW", "monitor_stop_loss", -37.68, today),
                close("SSRM", "bracket_filled_unknown_leg", -0.90, today),   // phantom — must be dropped
                close("TIGO", "bracket_filled_unknown_leg", 2.04, today),    // phantom — must be dropped
                close("SNEX", "bracket_stop_loss_filled", -15.67, today)));

        List<Map<String, Object>> learned = agent.loadTodaysClosedTrades();

        assertThat(learned).extracting(t -> t.get("symbol"))
                .containsExactly("AUGO", "EZPW", "SNEX")
                .doesNotContain("SSRM", "TIGO");
    }
}
