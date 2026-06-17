package com.stock.tradingbot.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.stock.tradingbot.core.IndicatorValues;
import com.stock.tradingbot.llm.ClaudeClient;
import com.stock.tradingbot.llm.ClaudeClient.ClaudeResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

/**
 * Trading-agent logic with a mocked Claude bean (no network). Mirrors the Python unit tests
 * for batch decisions + the truncation fix, plus position sizing.
 */
@SpringBootTest
class TradingAgentTest {

    @Autowired
    private TradingAgent agent;
    @Autowired
    private TradeJournal journal;
    @MockBean
    private ClaudeClient claude;

    private static IndicatorValues iv(String sym, double price, double composite, double rsi,
                                      double vwapSlope, double atr) {
        return new IndicatorValues(sym, "2024-01-01 00:00:00+00:00", price,
                price, price, price, price, price, rsi, 0, 0, 0, price, price, price,
                price, price, atr, 1.0, 50, 50, 0, vwapSlope, 0, 1.0, 0, 0, composite, "HOLD", 0);
    }

    @Test
    void positionSizeUsesRiskOrPctCapWhicheverIsSmaller() {
        // portfolio 1M, price $10 → %cap = 1M*5%/10 = 5000 shares
        // atr 0.50 → risk shares = 1M*0.5%/0.50 = 10000 → capped at 5000
        assertThat(agent.positionSize(1_000_000, 10, 0.50)).isEqualTo(5000.0);
        // atr 50 → risk shares = 1M*0.5%/50 = 100 → risk binds
        assertThat(agent.positionSize(1_000_000, 10, 50.0)).isEqualTo(100.0);
    }

    @Test
    void batchValidJsonIsParsed() {
        when(claude.create(anyInt(), any(), any())).thenReturn(new ClaudeResponse(
                "{\"AAPL\":{\"action\":\"BUY\",\"confidence\":75,\"reasoning\":\"x\","
                + "\"stop_loss_pct\":3,\"take_profit_pct\":5,\"indicator_signals\":{}}}", "end_turn"));

        var out = agent.askClaudeBatch(List.of(new TradingAgent.BatchItem("AAPL", iv("AAPL", 100, 50, 60, 0, 1), null)),
                Map.of(), "", Map.of("VWAP", 1.0));
        assertThat(out.get("AAPL")).containsEntry("action", "BUY").containsEntry("confidence", 75);
    }

    @Test
    void batchTruncatedJsonDefaultsToHold() {
        when(claude.create(anyInt(), any(), any())).thenReturn(new ClaudeResponse(
                "{\"AAPL\":{\"action\":\"BUY\",\"confidence\":80,\"reasoning\":\"strong breakout sig", "max_tokens"));

        var out = agent.askClaudeBatch(List.of(new TradingAgent.BatchItem("AAPL", iv("AAPL", 100, 50, 60, 0, 1), null)),
                Map.of(), "", Map.of("VWAP", 1.0));
        assertThat(out.get("AAPL")).containsEntry("action", "HOLD").containsEntry("confidence", 0);
    }

    @Test
    void batchTokenBudgetScalesWithBatchSize() {
        when(claude.create(anyInt(), any(), any())).thenReturn(new ClaudeResponse("{}", "end_turn"));
        var batch = List.of(
                new TradingAgent.BatchItem("AAPL", iv("AAPL", 100, 50, 60, 0, 1), null),
                new TradingAgent.BatchItem("MSFT", iv("MSFT", 100, 50, 60, 0, 1), null));
        agent.askClaudeBatch(batch, Map.of(), "", Map.of("VWAP", 1.0));

        ArgumentCaptor<Integer> maxTokens = ArgumentCaptor.forClass(Integer.class);
        verify(claude).create(maxTokens.capture(), any(), any());
        assertThat(maxTokens.getValue()).isEqualTo(100 + 220 * 2);
    }

    @Test
    void buildCloseRecordComputesPnl() {
        Map<String, Object> pos = Map.of("entry_price", 100.0, "qty", 10.0);
        Map<String, Object> r = journal.buildCloseRecord("AAPL", pos, 105.0, "tp", "2024-01-01T00:00:00Z", null);
        assertThat(r).containsEntry("type", "CLOSE").containsEntry("pnl_pct", 5.0).containsEntry("pnl_dollar", 50.0);
    }
}
