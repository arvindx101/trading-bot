package com.stock.tradingbot.agents;

import static org.assertj.core.api.Assertions.assertThat;

import com.stock.tradingbot.core.model.Account;
import com.stock.tradingbot.llm.ClaudeClient;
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
}
