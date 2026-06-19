package com.stock.tradingbot.agents;

import static org.assertj.core.api.Assertions.assertThat;

import com.stock.tradingbot.core.AlpacaClient;
import com.stock.tradingbot.llm.ClaudeClient;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

/** Watch-list selection: parsing Claude's picks+reasons and building the persisted candidate rows. */
@SpringBootTest
class WatchListAgentTest {

    @Autowired
    private WatchListAgent agent;
    @MockBean
    private ClaudeClient claude;
    @MockBean
    private AlpacaClient alpaca;

    @Test
    void parsesPicksWithPerCandidateReasons() {
        Map<String, String> reasons = new HashMap<>();
        var picks = agent.parsePicks(
                "{\"picks\":[\"aapl\",\"tsla\"],\"reasons\":{\"AAPL\":\"big gap + vol spike\","
                + "\"TSLA\":\"high ATR momentum\",\"KO\":\"low ATR, no catalyst — skipped\"}}", reasons);
        assertThat(picks).containsExactly("AAPL", "TSLA");
        assertThat(reasons).containsEntry("AAPL", "big gap + vol spike")
                .containsEntry("KO", "low ATR, no catalyst — skipped");
    }

    @Test
    void fallsBackToLegacyTickerArray() {
        Map<String, String> reasons = new HashMap<>();
        assertThat(agent.parsePicks("[\"MSFT\",\"nvda\"]", reasons)).containsExactly("MSFT", "NVDA");
        assertThat(reasons).isEmpty();
    }

    @Test
    void returnsNullOnUnparseable() {
        assertThat(agent.parsePicks("sorry, I can't", new HashMap<>())).isNull();
    }

    @Test
    void buildsCandidateRowsWithPickedFlagAndReason() {
        List<Map<String, Object>> scored = List.of(
                row("AAPL", 1.8, 2.1), row("KO", 0.9, 0.7));
        var out = WatchListAgent.buildReasoningCandidates(
                scored, List.of("AAPL"), Map.of("AAPL", "gap up", "KO", "too quiet"));
        assertThat(out).hasSize(2);
        assertThat(out.get(0)).containsEntry("symbol", "AAPL").containsEntry("picked", true)
                .containsEntry("reason", "gap up").containsEntry("vol_spike", 1.8);
        assertThat(out.get(1)).containsEntry("picked", false).containsEntry("reason", "too quiet");
    }

    private static Map<String, Object> row(String sym, double volSpike, double atrPct) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("symbol", sym);
        m.put("vol_spike", volSpike);
        m.put("atr_pct", atrPct);
        return m;
    }
}
