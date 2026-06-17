package com.stock.tradingbot.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.stock.tradingbot.core.model.Account;
import com.stock.tradingbot.core.model.Bar;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Live connectivity check against Alpaca paper (uses .env keys).
 * Run with: {@code mvn test -Plive}
 */
@Tag("live")
@SpringBootTest
class AlpacaClientLiveTest {

    @Autowired
    private AlpacaClient alpaca;

    @Test
    void accountIsReachableAndPaper() {
        Account acct = alpaca.getAccount();
        assertThat(acct).isNotNull();
        assertThat(acct.portfolioValue()).isGreaterThan(0);
        System.out.printf("%n  Portfolio: $%,.2f | Buying power: $%,.2f%n",
                acct.portfolioValue(), acct.buyingPower());
    }

    @Test
    void latestPriceAndBars() {
        double price = alpaca.getLatestPrice("AAPL");
        assertThat(price).isGreaterThan(0);

        List<Bar> daily = alpaca.getDailyBars("AAPL", 30);
        assertThat(daily).isNotEmpty();
        Bar last = daily.get(daily.size() - 1);
        assertThat(last.high()).isGreaterThanOrEqualTo(last.low());

        List<Bar> intraday = alpaca.getIntradayBars("AAPL", 100);
        System.out.printf("  AAPL: price=$%.2f | daily bars=%d | intraday bars=%d%n",
                price, daily.size(), intraday.size());
    }
}
