package com.stock.tradingbot.llm;

/**
 * Extracts a JSON object/array embedded in an LLM text response — the Java equivalent of the
 * Python agents' {@code re.search(r"\{.*\}")} / {@code re.search(r"\[.*?\]")} helpers.
 */
public final class JsonExtract {

    private JsonExtract() {
    }

    /** First '{' to last '}' (greedy), or null. Matches the Python object regex. */
    public static String object(String text) {
        if (text == null) {
            return null;
        }
        int a = text.indexOf('{');
        int b = text.lastIndexOf('}');
        return (a >= 0 && b > a) ? text.substring(a, b + 1) : null;
    }

    /** First '[' to the next ']' (non-greedy), or null. Matches the watch-list array regex. */
    public static String array(String text) {
        if (text == null) {
            return null;
        }
        int a = text.indexOf('[');
        int b = (a >= 0) ? text.indexOf(']', a + 1) : -1;
        return (a >= 0 && b > a) ? text.substring(a, b + 1) : null;
    }
}
