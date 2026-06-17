package com.stock.tradingbot.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StateStoreTest {

    private final StateStore store = new StateStore(new ObjectMapper());

    @Test
    void jsonRoundTrip(@TempDir Path dir) {
        Path f = dir.resolve("open_positions.json");
        Map<String, Object> data = Map.of("AAPL", Map.of("entry_price", 150.0, "qty", 10));

        store.writeJson(f, data);
        Map<String, Object> loaded = store.readJson(f, new TypeReference<>() {}, Map::of);

        assertThat(loaded).isEqualTo(data);
    }

    @Test
    void missingJsonReturnsDefault(@TempDir Path dir) {
        Map<String, Object> loaded =
                store.readJson(dir.resolve("missing.json"), new TypeReference<>() {}, Map::of);
        assertThat(loaded).isEmpty();
    }

    @Test
    void writesPrettyPrintedJson(@TempDir Path dir) {
        Path f = dir.resolve("x.json");
        store.writeJson(f, Map.of("a", 1));
        // indent=2 like the Python json.dump output → contains a newline + 2-space indent.
        assertThat(store.readText(f, "")).contains("\n  \"a\"");
    }

    @Test
    void linesSkipBlankAndTrim(@TempDir Path dir) {
        Path f = dir.resolve("tickers.txt");
        store.writeText(f, " AAPL \n\n  MSFT\n\nNVDA \n");
        assertThat(store.readLines(f)).containsExactly("AAPL", "MSFT", "NVDA");
    }

    @Test
    void writeLinesThenRead(@TempDir Path dir) {
        Path f = dir.resolve("watch_list.txt");
        store.writeLines(f, List.of("AAPL", "TSLA", "AMD"));
        assertThat(store.readLines(f)).containsExactly("AAPL", "TSLA", "AMD");
    }

    @Test
    void missingTextReturnsDefault(@TempDir Path dir) {
        assertThat(store.readText(dir.resolve("nope.md"), "fallback")).isEqualTo("fallback");
    }
}
