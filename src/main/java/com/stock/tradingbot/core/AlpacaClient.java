package com.stock.tradingbot.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.core.model.Account;
import com.stock.tradingbot.core.model.Bar;
import com.stock.tradingbot.core.model.BracketOrderResult;
import com.stock.tradingbot.core.model.OrderInfo;
import com.stock.tradingbot.core.model.OrderLeg;
import com.stock.tradingbot.core.model.Position;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Thin wrapper over the Alpaca REST API (paper trading + market data), the Java equivalent
 * of the Python {@code alpaca_client.py}. Uses the JDK {@link HttpClient} directly so the
 * exact request/response behavior is under our control and matches the original bot.
 */
@Component
public class AlpacaClient {

    private static final Logger log = LoggerFactory.getLogger(AlpacaClient.class);

    private final AppProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http;
    private final String tradingBase;

    public AlpacaClient(AppProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.tradingBase = props.liveTrading() ? props.alpacaLiveUrl() : props.alpacaPaperUrl();
        if (props.liveTrading()) {
            log.warn("LIVE TRADING ENABLED — using real-money endpoint {}", tradingBase);
        }
    }

    /** Trading-day dates from Alpaca's market calendar over [start, end]. */
    public java.util.List<java.time.LocalDate> getCalendarDates(
            java.time.LocalDate start, java.time.LocalDate end) {
        JsonNode arr = send(get(tradingBase + "/v2/calendar?start=" + start + "&end=" + end));
        java.util.List<java.time.LocalDate> out = new ArrayList<>();
        if (arr.isArray()) {
            for (JsonNode d : arr) {
                out.add(java.time.LocalDate.parse(d.path("date").asText()));
            }
        }
        return out;
    }

    // ── Account ──────────────────────────────────────────────────────────────

    public Account getAccount() {
        JsonNode n = send(get(tradingBase + "/v2/account"));
        return mapper.convertValue(n, Account.class);
    }

    public Map<String, Position> getPositions() {
        JsonNode arr = send(get(tradingBase + "/v2/positions"));
        Map<String, Position> out = new LinkedHashMap<>();
        if (arr.isArray()) {
            for (JsonNode p : arr) {
                Position pos = mapper.convertValue(p, Position.class);
                out.put(pos.symbol(), pos);
            }
        }
        return out;
    }

    // ── Market data ──────────────────────────────────────────────────────────

    /** Mid price from the latest quote (bid/ask average), like the Python client. */
    public double getLatestPrice(String symbol) {
        String url = props.alpacaDataUrl() + "/v2/stocks/" + symbol + "/quotes/latest?feed=iex";
        JsonNode q = send(get(url)).path("quote");
        return (q.path("ap").asDouble() + q.path("bp").asDouble()) / 2.0;
    }

    /** Last {@code lookback} 5-minute bars (last 5 days window). */
    public List<Bar> getIntradayBars(String symbol, int lookback) {
        Instant end = Instant.now();
        Instant start = end.minus(Duration.ofDays(5));
        return tail(getBars(symbol, "5Min", start, end), lookback);
    }

    /** Last {@code days} daily bars (pulls a slightly wider window then trims). */
    public List<Bar> getDailyBars(String symbol, int days) {
        Instant end = Instant.now();
        Instant start = end.minus(Duration.ofDays(days + 10L));
        return tail(getBars(symbol, "1Day", start, end), days);
    }

    /** Public bar fetch over an explicit window (used by the backtest). */
    public List<Bar> getBarsBetween(String symbol, String timeframe, Instant start, Instant end) {
        return getBars(symbol, timeframe, start, end);
    }

    private List<Bar> getBars(String symbol, String timeframe, Instant start, Instant end) {
        List<Bar> all = new ArrayList<>();
        String pageToken = null;
        do {
            StringBuilder url = new StringBuilder(props.alpacaDataUrl())
                    .append("/v2/stocks/").append(enc(symbol)).append("/bars")
                    .append("?timeframe=").append(timeframe)
                    .append("&start=").append(enc(start.toString()))
                    .append("&end=").append(enc(end.toString()))
                    .append("&feed=iex&adjustment=raw&limit=10000");
            if (pageToken != null) {
                url.append("&page_token=").append(enc(pageToken));
            }
            JsonNode n = send(get(url.toString()));
            JsonNode bars = n.get("bars");
            if (bars != null && bars.isArray()) {
                for (JsonNode b : bars) {
                    all.add(mapper.convertValue(b, Bar.class));
                }
            }
            pageToken = n.hasNonNull("next_page_token") ? n.get("next_page_token").asText() : null;
        } while (pageToken != null);
        return all;
    }

    // ── Orders ───────────────────────────────────────────────────────────────

    /**
     * Places a BUY bracket order: Alpaca attaches server-side stop-loss and take-profit
     * legs that fire the instant price crosses either level.
     */
    public BracketOrderResult placeBracketOrder(
            String symbol, double qty, double entryPrice, double stopLossPct, double takeProfitPct) {
        double sl = round2(entryPrice * (1 - stopLossPct / 100));
        double tp = round2(entryPrice * (1 + takeProfitPct / 100));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", symbol);
        body.put("qty", fmtQty(qty));
        body.put("side", "buy");
        body.put("type", "market");
        body.put("time_in_force", "day");
        body.put("order_class", "bracket");
        body.put("take_profit", Map.of("limit_price", tp));
        body.put("stop_loss", Map.of("stop_price", sl));

        JsonNode n = send(post(tradingBase + "/v2/orders", body));
        String id = n.path("id").asText();
        log.info("Bracket order: BUY {}x {} | SL=${} TP=${} | id={}", fmtQty(qty), symbol, sl, tp, id);
        return new BracketOrderResult(id, symbol, qty, sl, tp);
    }

    /** Places a plain market order; returns the order id. */
    public String placeMarketOrder(String symbol, double qty, String side) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", symbol);
        body.put("qty", fmtQty(qty));
        body.put("side", side.toLowerCase());
        body.put("type", "market");
        body.put("time_in_force", "day");
        JsonNode n = send(post(tradingBase + "/v2/orders", body));
        String id = n.path("id").asText();
        log.info("Order placed: {} {}x {} | id={}", side, fmtQty(qty), symbol, id);
        return id;
    }

    /**
     * Attaches a server-side OCO (one-cancels-other) exit — a take-profit limit and a stop-loss
     * stop — to an existing long position. Whichever fills cancels the other. Used to protect a
     * swing position once it's sellable (the next session), since it was opened without a
     * same-day-fillable stop. GTC so it persists across sessions.
     */
    public String placeProtectiveOco(String symbol, double qty, double stopPrice, double takeProfitPrice) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", symbol);
        body.put("qty", fmtQty(qty));
        body.put("side", "sell");
        body.put("type", "limit");
        body.put("time_in_force", "gtc");
        body.put("order_class", "oco");
        body.put("take_profit", Map.of("limit_price", round2(takeProfitPrice)));
        body.put("stop_loss", Map.of("stop_price", round2(stopPrice)));
        JsonNode n = send(post(tradingBase + "/v2/orders", body));
        String id = n.path("id").asText();
        log.info("Protective OCO: SELL {}x {} | SL=${} TP=${} | id={}",
                fmtQty(qty), symbol, round2(stopPrice), round2(takeProfitPrice), id);
        return id;
    }

    /** Liquidates a position at market. Returns true only if the broker accepted the close. */
    public boolean closePosition(String symbol) {
        try {
            send(delete(tradingBase + "/v2/positions/" + enc(symbol)));
            log.info("Position closed: {}", symbol);
            return true;
        } catch (RuntimeException e) {
            log.warn("Could not close {}: {}", symbol, e.getMessage());
            return false;
        }
    }

    public void closeAllPositions() {
        try {
            send(delete(tradingBase + "/v2/positions?cancel_orders=true"));
            log.info("All positions closed.");
        } catch (RuntimeException e) {
            log.error("Error closing all positions: {}", e.getMessage());
        }
    }

    public void cancelAllOrders() {
        send(delete(tradingBase + "/v2/orders"));
    }

    /**
     * Fetches a single order with its nested bracket legs ({@code nested=true}). Lets the
     * position monitor confirm a bracket fill against the broker's truth — entry-leg status
     * and the actual stop/take-profit fill price — instead of inferring an exit from a quote.
     */
    public OrderInfo getOrder(String orderId) {
        JsonNode n = send(get(tradingBase + "/v2/orders/" + enc(orderId) + "?nested=true"));
        List<OrderLeg> legs = new ArrayList<>();
        JsonNode legsNode = n.path("legs");
        if (legsNode.isArray()) {
            for (JsonNode l : legsNode) {
                legs.add(new OrderLeg(text(l, "id"), text(l, "side"), text(l, "type"),
                        text(l, "status"), price(l, "filled_avg_price")));
            }
        }
        return new OrderInfo(text(n, "id"), text(n, "symbol"), text(n, "status"),
                price(n, "filled_avg_price"), legs);
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }

    /** Parses a price field that Alpaca may send as null, "" (unfilled), or a numeric string. */
    private static Double price(JsonNode node, String field) {
        String t = text(node, field);
        if (t == null || t.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ── HTTP plumbing ─────────────────────────────────────────────────────────

    private HttpRequest get(String url) {
        return auth(url).GET().build();
    }

    private HttpRequest delete(String url) {
        return auth(url).DELETE().build();
    }

    private HttpRequest post(String url, Object body) {
        try {
            String json = mapper.writeValueAsString(body);
            log.debug("Alpaca → POST {} body: {}", url, json);
            return auth(url)
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
        } catch (IOException e) {
            throw new RuntimeException("Failed to serialize request body", e);
        }
    }

    private HttpRequest.Builder auth(String url) {
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("APCA-API-KEY-ID", props.alpacaApiKey())
                .header("APCA-API-SECRET-KEY", props.alpacaSecretKey())
                .header("accept", "application/json");
    }

    private JsonNode send(HttpRequest req) {
        try {
            log.debug("Alpaca → {} {}", req.method(), req.uri());
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            String body = resp.body();
            log.debug("Alpaca ← [{}] {} : {}", resp.statusCode(), req.uri(), truncate(body, 4000));
            if (resp.statusCode() / 100 != 2) {
                throw new AlpacaException(resp.statusCode(), body);
            }
            return (body == null || body.isBlank()) ? mapper.createObjectNode() : mapper.readTree(body);
        } catch (IOException e) {
            throw new RuntimeException("Alpaca request failed: " + req.uri(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Alpaca request interrupted: " + req.uri(), e);
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…(" + s.length() + " chars total)";
    }

    static double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /** Whole share counts as an integer string; otherwise a plain decimal. */
    static String fmtQty(double qty) {
        if (qty == Math.floor(qty) && !Double.isInfinite(qty)) {
            return Long.toString((long) qty);
        }
        return BigDecimal.valueOf(qty).stripTrailingZeros().toPlainString();
    }

    private static List<Bar> tail(List<Bar> list, int n) {
        return list.size() <= n ? list : new ArrayList<>(list.subList(list.size() - n, list.size()));
    }
}
