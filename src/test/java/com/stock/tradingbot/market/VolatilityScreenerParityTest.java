package com.stock.tradingbot.market;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.stock.tradingbot.core.model.Bar;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Verifies the Java screener score matches the Python {@code _score_ticker} reference. */
class VolatilityScreenerParityTest {

    private final ObjectMapper mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();

    @Test
    void scoreMatchesPython() throws Exception {
        List<Bar> bars = mapper.readValue(
                getClass().getResourceAsStream("/indicator/screen_bars.json"), new TypeReference<>() {});
        JsonNode expected = mapper.readTree(getClass().getResourceAsStream("/indicator/screen_expected.json"));

        double[] sp = VolatilityScreener.scoreTicker(bars);

        assertThat(sp[0]).isCloseTo(expected.get("score").asDouble(), org.assertj.core.data.Offset.offset(1e-9));
        assertThat(sp[1]).isCloseTo(expected.get("price").asDouble(), org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void tooFewBarsReturnsZero() {
        assertThat(VolatilityScreener.scoreTicker(List.of())).containsExactly(0.0, 0.0);
    }
}
