package com.stock.tradingbot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.config.AppProperties;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Calls the Anthropic Messages API (REST), the Java equivalent of the {@code anthropic}
 * SDK usage across the Python agents. Supports cached system blocks (prompt caching) and
 * surfaces the HTTP status on failure so callers can run the circuit-breaker logic.
 */
@Component
public class ClaudeClient {

    private static final Logger log = LoggerFactory.getLogger(ClaudeClient.class);
    private static final String ANTHROPIC_VERSION = "2023-06-01";

    private final AppProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http;

    public ClaudeClient(AppProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    }

    /** One cacheable system block. */
    public record SystemBlock(String text, boolean cache) {
        public static SystemBlock cached(String text) {
            return new SystemBlock(text, true);
        }
    }

    /** Parsed Claude response: assistant text + the stop reason (e.g. "end_turn", "max_tokens"). */
    public record ClaudeResponse(String text, String stopReason) {
    }

    public ClaudeResponse create(int maxTokens, List<SystemBlock> system, String userContent) {
        Map<String, Object> body = buildBody(props.claudeModel(), maxTokens, system, userContent);
        String json;
        try {
            json = mapper.writeValueAsString(body);
        } catch (IOException e) {
            throw new RuntimeException("Failed to serialize Claude request", e);
        }
        log.debug("Claude → POST /v1/messages request: {}", json);
        HttpRequest req = HttpRequest.newBuilder(URI.create(props.anthropicBaseUrl() + "/v1/messages"))
                .timeout(Duration.ofSeconds(60))
                .header("x-api-key", props.anthropicApiKey())
                .header("anthropic-version", ANTHROPIC_VERSION)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            log.debug("Claude ← [{}] response: {}", resp.statusCode(), resp.body());
            if (resp.statusCode() / 100 != 2) {
                throw new ClaudeApiException(resp.statusCode(), resp.body());
            }
            return parse(mapper.readTree(resp.body()));
        } catch (IOException e) {
            throw new RuntimeException("Claude request failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Claude request interrupted", e);
        }
    }

    static Map<String, Object> buildBody(
            String model, int maxTokens, List<SystemBlock> system, String userContent) {
        List<Map<String, Object>> systemBlocks = new ArrayList<>();
        for (SystemBlock b : system) {
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", "text");
            block.put("text", b.text());
            if (b.cache()) {
                block.put("cache_control", Map.of("type", "ephemeral"));
            }
            systemBlocks.add(block);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("max_tokens", maxTokens);
        body.put("system", systemBlocks);
        body.put("messages", List.of(Map.of("role", "user", "content", userContent)));
        return body;
    }

    static ClaudeResponse parse(JsonNode n) {
        String text = n.path("content").path(0).path("text").asText("").strip();
        JsonNode stop = n.get("stop_reason");
        return new ClaudeResponse(text, (stop == null || stop.isNull()) ? null : stop.asText());
    }
}
