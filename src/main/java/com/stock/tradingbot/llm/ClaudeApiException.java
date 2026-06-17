package com.stock.tradingbot.llm;

/** Thrown when the Anthropic API returns a non-2xx response. Carries the HTTP status so the
 *  trading agent can trip its circuit breaker on 400/402/429. */
public class ClaudeApiException extends RuntimeException {

    private final int statusCode;
    private final String body;

    public ClaudeApiException(int statusCode, String body) {
        super("Claude API HTTP " + statusCode + ": " + truncate(body));
        this.statusCode = statusCode;
        this.body = body;
    }

    public int statusCode() {
        return statusCode;
    }

    public String body() {
        return body;
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 200 ? s : s.substring(0, 200);
    }
}
