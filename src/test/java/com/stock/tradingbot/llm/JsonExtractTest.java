package com.stock.tradingbot.llm;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class JsonExtractTest {

    @Test
    void extractsObjectFromProse() {
        assertThat(JsonExtract.object("Here: {\"a\":1, \"b\":{\"c\":2}} done"))
                .isEqualTo("{\"a\":1, \"b\":{\"c\":2}}");   // greedy: first { to last }
    }

    @Test
    void objectStripsMarkdownFences() {
        assertThat(JsonExtract.object("```json\n{\"x\":1}\n```")).isEqualTo("{\"x\":1}");
    }

    @Test
    void extractsArrayNonGreedy() {
        // Non-greedy: first '[' to the next ']'.
        assertThat(JsonExtract.array("pick: [\"AAPL\",\"TSLA\"] and more [\"X\"]"))
                .isEqualTo("[\"AAPL\",\"TSLA\"]");
    }

    @Test
    void returnsNullWhenAbsent() {
        assertThat(JsonExtract.object("no json here")).isNull();
        assertThat(JsonExtract.array("no array")).isNull();
    }
}
