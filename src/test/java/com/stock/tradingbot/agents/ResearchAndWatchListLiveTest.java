package com.stock.tradingbot.agents;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** Live smoke tests for the watch-list scorer and the research pipeline. {@code mvn test -Plive} */
@Tag("live")
@SpringBootTest
class ResearchAndWatchListLiveTest {

    @Autowired
    private WatchListAgent watchList;
    @Autowired
    private ResearchAgent research;

    @Test
    void scoresASingleStock() {
        Map<String, Object> s = watchList.scoreStock("AAPL");
        assertThat(s).isNotNull().containsKeys("symbol", "price", "vol_spike", "atr_pct", "gap_pct");
        System.out.printf("%n  AAPL score: %s%n", s);
    }

    @Test
    void researchPipelineForOneSymbol() {
        Map<String, Object> report = research.run(List.of("AAPL"));
        assertThat(report).containsKey("AAPL");
        @SuppressWarnings("unchecked")
        Map<String, Object> e = (Map<String, Object>) report.get("AAPL");
        assertThat(e).containsKeys("sentiment_score", "sentiment_label", "summary");
        System.out.printf("  AAPL research: sentiment=%s(%s) summary=%s%n",
                e.get("sentiment_label"), e.get("sentiment_score"), e.get("summary"));
    }
}
