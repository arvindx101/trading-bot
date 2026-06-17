package com.stock.tradingbot.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.llm.ClaudeClient.ClaudeResponse;
import com.stock.tradingbot.llm.ClaudeClient.SystemBlock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ClaudeClientUnitTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void buildsRequestBodyWithCachedSystemBlocks() {
        Map<String, Object> body = ClaudeClient.buildBody(
                "claude-sonnet-4-6", 750,
                List.of(SystemBlock.cached("rules"), new SystemBlock("memory", false)),
                "decide");

        assertThat(body.get("model")).isEqualTo("claude-sonnet-4-6");
        assertThat(body.get("max_tokens")).isEqualTo(750);

        List<Map<String, Object>> system = (List<Map<String, Object>>) body.get("system");
        assertThat(system).hasSize(2);
        assertThat(system.get(0).get("text")).isEqualTo("rules");
        assertThat(system.get(0)).containsKey("cache_control");      // cached block
        assertThat(system.get(1)).doesNotContainKey("cache_control"); // uncached block

        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
        assertThat(messages.get(0)).containsEntry("role", "user").containsEntry("content", "decide");
    }

    @Test
    void parsesTextAndStopReason() throws Exception {
        String json = """
            {"content":[{"type":"text","text":"  {\\"action\\":\\"BUY\\"}  "}],
             "stop_reason":"end_turn"}""";
        ClaudeResponse r = ClaudeClient.parse(mapper.readTree(json));
        assertThat(r.text()).isEqualTo("{\"action\":\"BUY\"}");   // trimmed
        assertThat(r.stopReason()).isEqualTo("end_turn");
    }

    @Test
    void parseHandlesMissingStopReason() throws Exception {
        ClaudeResponse r = ClaudeClient.parse(
                mapper.readTree("{\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]}"));
        assertThat(r.text()).isEqualTo("hi");
        assertThat(r.stopReason()).isNull();
    }
}
