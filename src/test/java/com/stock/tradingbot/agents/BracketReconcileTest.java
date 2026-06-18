package com.stock.tradingbot.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.stock.tradingbot.core.AlpacaClient;
import com.stock.tradingbot.core.model.OrderInfo;
import com.stock.tradingbot.core.model.OrderLeg;
import com.stock.tradingbot.llm.ClaudeClient;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

/**
 * Bracket-fill reconciliation: a position missing from {@code /v2/positions} must not be
 * treated as closed when the market entry simply hasn't filled yet. Reproduces the 2026-06-17
 * race that fabricated phantom "bracket_filled_unknown_leg" exits seconds after entry.
 */
@SpringBootTest
class BracketReconcileTest {

    private static final ZoneId ET = ZoneId.of("America/New_York");

    @Autowired
    private TradingAgent agent;
    @MockBean
    private ClaudeClient claude;
    @MockBean
    private AlpacaClient alpaca;

    private static Map<String, Object> pos(String entryTime, String orderId) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("entry_price", 100.0);
        p.put("qty", 10.0);
        p.put("stop_loss_pct", 3.0);
        p.put("take_profit_pct", 5.0);
        p.put("entry_time", entryTime);
        p.put("order_id", orderId);
        return p;
    }

    /** Fix B: an entry placed seconds ago lags /v2/positions — keep it, never call the broker. */
    @Test
    void freshEntryIsKeptWithoutQueryingOrder() {
        OffsetDateTime now = OffsetDateTime.now(ET);
        var rec = agent.reconcileBracket("AAPL", pos(now.minusSeconds(10).toString(), "oid-1"), now);

        assertThat(rec.close()).isFalse();
        verify(alpaca, never()).getOrder(any());
    }

    /** Fix A: aged entry, but the order is still unfilled → it's the race, not a fill → keep. */
    @Test
    void agedEntryWithUnfilledOrderIsKept() {
        OffsetDateTime now = OffsetDateTime.now(ET);
        when(alpaca.getOrder("oid-2"))
                .thenReturn(new OrderInfo("oid-2", "AAPL", "new", null, List.of()));

        var rec = agent.reconcileBracket("AAPL", pos(now.minusMinutes(10).toString(), "oid-2"), now);

        assertThat(rec.close()).isFalse();
    }

    /** Fix A: stop-loss leg filled → close at the leg's real fill price, correctly labelled. */
    @Test
    void filledStopLegClosesAtRealPrice() {
        OffsetDateTime now = OffsetDateTime.now(ET);
        OrderLeg stop = new OrderLeg("leg-sl", "sell", "stop", "filled", 96.80);
        OrderLeg tp = new OrderLeg("leg-tp", "sell", "limit", "new", null);
        when(alpaca.getOrder("oid-3"))
                .thenReturn(new OrderInfo("oid-3", "AAPL", "filled", 100.0, List.of(stop, tp)));

        var rec = agent.reconcileBracket("AAPL", pos(now.minusMinutes(10).toString(), "oid-3"), now);

        assertThat(rec.close()).isTrue();
        assertThat(rec.reason()).isEqualTo("bracket_stop_loss_filled");
        assertThat(rec.exitPrice()).isEqualTo(96.80);   // real fill, not the inferred SL band
    }

    /** Fix A: take-profit leg filled → close at the leg's real fill price, correctly labelled. */
    @Test
    void filledTakeProfitLegClosesAtRealPrice() {
        OffsetDateTime now = OffsetDateTime.now(ET);
        OrderLeg stop = new OrderLeg("leg-sl", "sell", "stop", "new", null);
        OrderLeg tp = new OrderLeg("leg-tp", "sell", "limit", "filled", 105.10);
        when(alpaca.getOrder("oid-4"))
                .thenReturn(new OrderInfo("oid-4", "AAPL", "filled", 100.0, List.of(stop, tp)));

        var rec = agent.reconcileBracket("AAPL", pos(now.minusMinutes(10).toString(), "oid-4"), now);

        assertThat(rec.close()).isTrue();
        assertThat(rec.reason()).isEqualTo("bracket_take_profit_filled");
        assertThat(rec.exitPrice()).isEqualTo(105.10);
    }

    /** A transient broker error must not fabricate an exit — keep and retry next tick. */
    @Test
    void orderFetchFailureKeepsPosition() {
        OffsetDateTime now = OffsetDateTime.now(ET);
        when(alpaca.getOrder("oid-5")).thenThrow(new RuntimeException("503 from Alpaca"));

        var rec = agent.reconcileBracket("AAPL", pos(now.minusMinutes(10).toString(), "oid-5"), now);

        assertThat(rec.close()).isFalse();
    }

    /** Fallback: entry filled but no leg filled (e.g. EOD liquidation) → infer from the quote. */
    @Test
    void filledOrderWithNoFilledLegFallsBackToPrice() {
        OffsetDateTime now = OffsetDateTime.now(ET);
        OrderLeg stop = new OrderLeg("leg-sl", "sell", "stop", "canceled", null);
        OrderLeg tp = new OrderLeg("leg-tp", "sell", "limit", "canceled", null);
        when(alpaca.getOrder("oid-6"))
                .thenReturn(new OrderInfo("oid-6", "AAPL", "filled", 100.0, List.of(stop, tp)));
        when(alpaca.getLatestPrice("AAPL")).thenReturn(101.0);   // between SL and TP

        var rec = agent.reconcileBracket("AAPL", pos(now.minusMinutes(10).toString(), "oid-6"), now);

        assertThat(rec.close()).isTrue();
        assertThat(rec.reason()).isEqualTo("bracket_filled_unknown_leg");
        assertThat(rec.exitPrice()).isEqualTo(101.0);
    }
}
