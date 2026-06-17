package com.stock.tradingbot.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.stock.tradingbot.llm.ClaudeClient.ClaudeResponse;
import com.stock.tradingbot.llm.ClaudeClient.SystemBlock;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Live check against the Anthropic API (uses .env key). Run with {@code mvn test -Plive}.
 */
@Tag("live")
@SpringBootTest
class ClaudeClientLiveTest {

    @Autowired
    private ClaudeClient claude;

    @Test
    void respondsToASimplePrompt() {
        ClaudeResponse r = claude.create(
                20,
                List.of(SystemBlock.cached("Reply with exactly one word.")),
                "Reply with the single word: PONG");
        assertThat(r.text()).isNotBlank();
        assertThat(r.stopReason()).isNotNull();
        System.out.printf("%n  Claude replied: %s (stop_reason=%s)%n", r.text(), r.stopReason());
    }
}
