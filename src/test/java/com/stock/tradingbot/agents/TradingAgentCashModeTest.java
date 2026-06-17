package com.stock.tradingbot.agents;

import static org.assertj.core.api.Assertions.assertThat;

import com.stock.tradingbot.llm.ClaudeClient;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.TestPropertySource;

/** The GFV sell-guard in cash mode. */
@SpringBootTest
@TestPropertySource(properties = "bot.account-mode=cash")
class TradingAgentCashModeTest {

    @Autowired
    private TradingAgent agent;
    @MockBean
    private ClaudeClient claude;

    @Test
    void swingLockedPositionCannotBeSoldBeforeSettlement() {
        Map<String, Object> swing = new HashMap<>();
        swing.put("funding_type", "SWING_LOCKED");
        swing.put("sell_after_date", "2026-06-17");

        assertThat(agent.canSell(swing, LocalDate.of(2026, 6, 16))).isFalse();   // before settle
        assertThat(agent.canSell(swing, LocalDate.of(2026, 6, 17))).isTrue();    // on settle day
        assertThat(agent.canSell(swing, LocalDate.of(2026, 6, 18))).isTrue();    // after
    }

    @Test
    void dayTradeablePositionIsAlwaysSellable() {
        Map<String, Object> day = new HashMap<>();
        day.put("funding_type", "DAY_TRADEABLE");
        assertThat(agent.canSell(day, LocalDate.of(2026, 6, 16))).isTrue();
    }
}
