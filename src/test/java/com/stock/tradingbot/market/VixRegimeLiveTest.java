package com.stock.tradingbot.market;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** Live VIX/SPY fetch from Yahoo. Run with {@code mvn test -Plive}. */
@Tag("live")
@SpringBootTest
class VixRegimeLiveTest {

    @Autowired
    private VixRegime vixRegime;

    @Test
    void fetchesAndClassifies() {
        VixRegimeData d = vixRegime.fetch();
        assertThat(d).isNotNull();
        assertThat(d.regime()).isIn(List.of("NORMAL", "HIGH_VOL", "CRISIS").toArray());
        assertThat(d.vixCurrent()).isGreaterThan(0);
        System.out.printf("%n  Regime: %s | VIX=%.2f (90d=%.2f) | SPY=%+.2f%%%n",
                d.regime(), d.vixCurrent(), d.vixAvg90d(), d.spyChangePct());
    }
}
