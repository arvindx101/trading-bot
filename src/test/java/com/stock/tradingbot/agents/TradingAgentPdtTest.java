package com.stock.tradingbot.agents;

import static org.assertj.core.api.Assertions.assertThat;

import com.stock.tradingbot.core.model.Account;
import com.stock.tradingbot.llm.ClaudeClient;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

/**
 * PDT guard: Alpaca is margin-only, so a sub-$25k account must trade as overnight swings
 * (not day trades) to stay under the 3-day-trades/5-business-days cap. The bot picks the mode
 * from account equity each cycle.
 */
@SpringBootTest
class TradingAgentPdtTest {

    @Autowired
    private TradingAgent agent;
    @MockBean
    private ClaudeClient claude;

    /** equity, multiplier → Account (other fields irrelevant to the PDT decision). */
    private static Account acct(double equity, String multiplier) {
        return new Account(equity, equity, equity, equity, multiplier);
    }

    @Test
    void subThresholdMarginAccountTradesAsSwing() {
        assertThat(agent.pdtSwingMode(acct(9_870.81, "2"))).isTrue();   // margin, < $25k → swing
        assertThat(agent.pdtSwingMode(acct(9_870.81, "4"))).isTrue();   // 4x margin, still < $25k
    }

    @Test
    void atOrAboveThresholdDayTrades() {
        assertThat(agent.pdtSwingMode(acct(25_000.0, "2"))).isFalse();  // exactly $25k → day-trade
        assertThat(agent.pdtSwingMode(acct(40_000.0, "4"))).isFalse();  // well above → day-trade
    }

    @Test
    void cashAccountIsExempt() {
        // A true cash account (multiplier 1) isn't subject to PDT — no swing forcing.
        assertThat(agent.pdtSwingMode(acct(9_870.81, "1"))).isFalse();
    }

    private static Map<String, Object> swing(String sellAfter, String protectiveOrderId) {
        Map<String, Object> p = new HashMap<>();
        p.put("funding_type", "SWING_LOCKED");
        p.put("sell_after_date", sellAfter);
        if (protectiveOrderId != null) {
            p.put("protective_order_id", protectiveOrderId);
        }
        return p;
    }

    @Test
    void maturedUnprotectedSwingNeedsProtectiveOco() {
        LocalDate today = LocalDate.of(2026, 6, 18);
        // Locked until tomorrow → not yet sellable → no OCO yet.
        assertThat(agent.protectiveOcoNeeded(swing("2026-06-19", null), today)).isFalse();
        // Sellable today, no protection yet → attach OCO.
        assertThat(agent.protectiveOcoNeeded(swing("2026-06-18", null), today)).isTrue();
        // Sellable but already protected → don't re-arm.
        assertThat(agent.protectiveOcoNeeded(swing("2026-06-17", "oco-1"), today)).isFalse();
    }

    @Test
    void dayTradeablePositionNeverNeedsProtectiveOco() {
        Map<String, Object> day = new HashMap<>();
        day.put("funding_type", "DAY_TRADEABLE");
        assertThat(agent.protectiveOcoNeeded(day, LocalDate.of(2026, 6, 18))).isFalse();
    }
}
