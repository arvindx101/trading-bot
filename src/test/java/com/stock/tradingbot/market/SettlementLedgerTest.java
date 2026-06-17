package com.stock.tradingbot.market;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.core.AlpacaClient;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettlementLedgerTest {

    private SettlementLedger ledger;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        BotPaths paths = new BotPaths(dir.toString());
        StateStore store = new StateStore(new ObjectMapper());
        AlpacaClient alpaca = mock(AlpacaClient.class);
        when(alpaca.getCalendarDates(any(), any())).thenReturn(List.of());   // → weekend fallback
        ledger = new SettlementLedger(paths, store, new MarketCalendar(alpaca));
    }

    @Test
    void settledFundedBuyIsDayTradeable() {
        ledger.initIfAbsent(1000);
        LocalDate after = ledger.recordBuy(400);
        assertThat(after).isNull();                 // fully settled → day-tradeable
        assertThat(ledger.settled()).isEqualTo(600);
    }

    @Test
    void buyTappingUnsettledProceedsIsSwingLocked() {
        ledger.initIfAbsent(1000);
        ledger.recordBuy(1000);                      // settled → 0
        ledger.recordSell(1000, LocalDate.of(2026, 6, 16));   // Tue → settle Wed 6/17
        assertThat(ledger.settled()).isEqualTo(0);
        assertThat(ledger.unsettled()).isEqualTo(1000);

        LocalDate after = ledger.recordBuy(500);     // taps unsettled → swing-locked
        assertThat(after).isEqualTo(LocalDate.of(2026, 6, 17));
        assertThat(ledger.unsettled()).isEqualTo(500);
    }

    @Test
    void rollMaturedMovesPendingToSettled() {
        ledger.initIfAbsent(0);
        ledger.recordSell(300, LocalDate.of(2026, 6, 16));    // settle 6/17
        ledger.rollMatured(LocalDate.of(2026, 6, 16));
        assertThat(ledger.settled()).isEqualTo(0);            // not yet settled
        ledger.rollMatured(LocalDate.of(2026, 6, 17));
        assertThat(ledger.settled()).isEqualTo(300);
        assertThat(ledger.unsettled()).isEqualTo(0);
    }
}
