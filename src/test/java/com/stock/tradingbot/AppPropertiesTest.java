package com.stock.tradingbot;

import static org.assertj.core.api.Assertions.assertThat;

import com.stock.tradingbot.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Phase 0 smoke test: the Spring context boots and config binds from application.yml.
 */
@SpringBootTest
class AppPropertiesTest {

    @Autowired
    private AppProperties props;

    @Test
    void contextLoadsAndConfigBinds() {
        assertThat(props).isNotNull();
        // Constants from config.py must carry over exactly.
        assertThat(props.claudeModel()).isEqualTo("claude-sonnet-4-6");
        assertThat(props.maxPositionPct()).isEqualTo(0.05);
        assertThat(props.stopLossPct()).isEqualTo(4.0);
        assertThat(props.takeProfitPct()).isEqualTo(5.0);
        assertThat(props.entryStartHour()).isEqualTo(10);
        assertThat(props.entryEndHour()).isEqualTo(15);
        assertThat(props.compositeScoreThreshold()).isEqualTo(15.0);
        assertThat(props.maxStockPrice()).isEqualTo(300.0);
        assertThat(props.barsLookback()).isEqualTo(100);
        assertThat(props.alpacaPaperUrl()).isEqualTo("https://paper-api.alpaca.markets");
    }
}
