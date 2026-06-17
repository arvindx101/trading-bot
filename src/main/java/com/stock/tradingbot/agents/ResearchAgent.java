package com.stock.tradingbot.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rometools.rome.io.SyndFeedInput;
import com.rometools.rome.io.XmlReader;
import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.llm.ClaudeClient;
import com.stock.tradingbot.llm.ClaudeClient.SystemBlock;
import com.stock.tradingbot.llm.JsonExtract;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Sentiment research — Java port of {@code research_agent.py}. Pulls news (RSS), Reddit and
 * StockTwits, then asks Claude to score each ticker. Every source degrades gracefully.
 */
@Component
public class ResearchAgent {

    private static final Logger log = LoggerFactory.getLogger(ResearchAgent.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final String UA = "Mozilla/5.0 (compatible; TradingBot/1.0; +research)";

    private static final List<String> MARKET_RSS = List.of(
            "https://feeds.marketwatch.com/marketwatch/topstories/",
            "https://www.cnbc.com/id/100003114/device/rss/rss.html",
            "https://feeds.benzinga.com/benzinga",
            "https://finance.yahoo.com/news/rssindex",
            "https://feeds.bloomberg.com/markets/news.rss");

    private static final List<String> SUBREDDITS = List.of(
            "wallstreetbets", "stocks", "investing", "options", "StockMarket", "SecurityAnalysis");

    private final AppProperties props;
    private final BotPaths paths;
    private final StateStore store;
    private final ClaudeClient claude;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public ResearchAgent(AppProperties props, BotPaths paths, StateStore store,
                         ClaudeClient claude, ObjectMapper mapper) {
        this.props = props;
        this.paths = paths;
        this.store = store;
        this.claude = claude;
        this.mapper = mapper;
    }

    public Map<String, Object> run(List<String> watchList) {
        if (watchList == null || watchList.isEmpty()) {
            log.warn("Watch list empty — skipping research.");
            return Map.of();
        }
        boolean xEnabled = props.xBearerToken() != null && !props.xBearerToken().isBlank();
        log.info("Research agent: {} stocks | Reddit=public JSON | X={} | StockTwits=ok",
                watchList.size(), xEnabled ? "on" : "off (no token)");

        List<Map<String, Object>> marketNews = fetchMarketNews();
        String marketContext = marketNews.stream().limit(6)
                .map(n -> "- " + n.get("title") + ": " + n.get("summary"))
                .collect(Collectors.joining("\n"));
        List<SystemBlock> cachedSystem = List.of(SystemBlock.cached(
                "Financial analyst scoring intraday sentiment. Source priority: News > StockTwits > "
                + "Reddit > X.\nFlag divergence (news bearish + social very bullish) as squeeze setup.\n"
                + "Output JSON only. No text outside the JSON object.\n\n"
                + "=== TODAY'S MARKET CONTEXT ===\n" + marketContext));

        Map<String, Object> report = new LinkedHashMap<>();
        for (String symbol : watchList) {
            log.info("  Researching {}…", symbol);
            Map<String, Object> stocktwits;
            Map<String, Object> reddit;
            Map<String, Object> x;
            Map<String, Object> analysis;
            try {
                List<Map<String, Object>> stockNews = fetchStockNews(symbol);
                stocktwits = fetchStockTwits(symbol);
                reddit = fetchReddit(symbol);
                x = fetchX(symbol);
                analysis = analyzeStock(symbol, stockNews, stocktwits, reddit, x, cachedSystem);
            } catch (RuntimeException e) {
                log.warn("  {}: research failed, neutral defaults — {}", symbol, e.getMessage());
                analysis = neutral("Research error", "Research unavailable.");
                stocktwits = Map.of();
                reddit = Map.of();
                x = Map.of();
            }

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("timestamp", OffsetDateTime.now(ET).toString());
            entry.put("sentiment_score", analysis.getOrDefault("combined_sentiment_score", 0));
            entry.put("sentiment_label", analysis.getOrDefault("combined_sentiment_label", "NEUTRAL"));
            entry.put("news_sentiment_score", analysis.getOrDefault("news_sentiment_score", 0));
            entry.put("news_sentiment_label", analysis.getOrDefault("news_sentiment_label", "NEUTRAL"));
            entry.put("social_sentiment_score", analysis.getOrDefault("social_sentiment_score", 0));
            entry.put("social_sentiment_label", analysis.getOrDefault("social_sentiment_label", "NEUTRAL"));
            entry.put("key_catalyst", analysis.get("key_catalyst"));
            entry.put("risk_flag", analysis.get("risk_flag"));
            entry.put("divergence_alert", analysis.get("divergence_alert"));
            entry.put("summary", analysis.getOrDefault("summary", ""));
            entry.put("stocktwits_message_count", stocktwits.getOrDefault("message_count", 0));
            entry.put("stocktwits_bullish_pct", stocktwits.get("bullish_pct"));
            entry.put("reddit_post_count", reddit.getOrDefault("post_count", 0));
            entry.put("x_tweet_count", x.getOrDefault("tweet_count", 0));
            report.put(symbol, entry);

            // Flush partial results after each symbol so a crash never loses all work.
            store.writeJson(paths.researchReportFile(), report);
            sleep(300);
        }
        log.info("Research report saved.");
        return report;
    }

    // ── Claude analysis ────────────────────────────────────────────────────────

    private Map<String, Object> analyzeStock(String symbol, List<Map<String, Object>> stockNews,
                                             Map<String, Object> st, Map<String, Object> reddit,
                                             Map<String, Object> x, List<SystemBlock> cachedSystem) {
        String newsBlock = stockNews.isEmpty() ? "No specific news."
                : stockNews.stream().map(nw -> "- " + nw.get("title") + ": " + nw.get("summary"))
                .collect(Collectors.joining("\n"));

        String stBlock = Boolean.TRUE.equals(st.get("available"))
                ? "StockTwits: " + st.get("message_count") + " messages | Bull: " + st.get("bullish_count")
                  + " Bear: " + st.get("bearish_count")
                : "StockTwits: not available.";

        String redditBlock;
        if (Boolean.TRUE.equals(reddit.get("available")) && asInt(reddit.get("post_count")) > 0) {
            redditBlock = "Reddit: " + reddit.get("post_count") + " posts";
        } else if (Boolean.TRUE.equals(reddit.get("available"))) {
            redditBlock = "Reddit: no posts today.";
        } else {
            redditBlock = "Reddit: not available.";
        }

        String xBlock = Boolean.TRUE.equals(x.get("available")) && asInt(x.get("tweet_count")) > 0
                ? "X: " + x.get("tweet_count") + " posts"
                : "X: not available.";

        String user = "Symbol: " + symbol + "\n\n=== NEWS ===\n" + newsBlock
                + "\n\n=== STOCKTWITS ===\n" + stBlock
                + "\n\n=== REDDIT ===\n" + redditBlock
                + "\n\n=== X ===\n" + xBlock + "\n\n"
                + "Return JSON:\n"
                + "{\"news_sentiment_score\":<int>,\"news_sentiment_label\":\"<BULLISH|BEARISH|NEUTRAL>\","
                + "\"social_sentiment_score\":<int>,\"social_sentiment_label\":\"<BULLISH|BEARISH|NEUTRAL>\","
                + "\"combined_sentiment_score\":<int>,\"combined_sentiment_label\":\"<BULLISH|BEARISH|NEUTRAL>\","
                + "\"key_catalyst\":\"<=8 words or null>\",\"risk_flag\":\"<=8 words or null>\","
                + "\"divergence_alert\":\"<=12 words or null>\",\"summary\":\"<=15 words>\"}";

        String text = claude.create(350, cachedSystem, user).text();
        String obj = JsonExtract.object(text);
        if (obj != null) {
            try {
                return mapper.readValue(obj, new TypeReference<>() {});
            } catch (Exception ignored) {
                // fall through to neutral
            }
        }
        return neutral(null, "Parse error.");
    }

    private static Map<String, Object> neutral(String riskFlag, String summary) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("news_sentiment_score", 0);
        m.put("news_sentiment_label", "NEUTRAL");
        m.put("social_sentiment_score", 0);
        m.put("social_sentiment_label", "NEUTRAL");
        m.put("combined_sentiment_score", 0);
        m.put("combined_sentiment_label", "NEUTRAL");
        m.put("key_catalyst", null);
        m.put("risk_flag", riskFlag);
        m.put("divergence_alert", null);
        m.put("summary", summary);
        return m;
    }

    // ── Sources ────────────────────────────────────────────────────────────────

    List<Map<String, Object>> fetchRss(String url, int maxItems) {
        try {
            byte[] body = getBytes(url, UA);
            var feed = new SyndFeedInput().build(new XmlReader(new ByteArrayInputStream(body)));
            List<Map<String, Object>> out = new ArrayList<>();
            for (var e : feed.getEntries()) {
                if (out.size() >= maxItems) {
                    break;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("title", e.getTitle() == null ? "" : e.getTitle());
                String summary = e.getDescription() == null ? "" : e.getDescription().getValue();
                item.put("summary", summary == null ? "" : summary.substring(0, Math.min(400, summary.length())));
                item.put("published", e.getPublishedDate() == null ? "" : e.getPublishedDate().toString());
                out.add(item);
            }
            return out;
        } catch (Exception e) {
            log.debug("RSS fetch failed {}: {}", url, e.getMessage());
            return List.of();
        }
    }

    List<Map<String, Object>> fetchStockNews(String symbol) {
        List<Map<String, Object>> items = new ArrayList<>();
        items.addAll(fetchRss("https://feeds.finance.yahoo.com/rss/2.0/headline?s=" + symbol
                + "&region=US&lang=en-US", 6));
        items.addAll(fetchRss("https://www.benzinga.com/stock/" + symbol.toLowerCase() + "/feed", 6));
        return items.size() > 10 ? items.subList(0, 10) : items;
    }

    List<Map<String, Object>> fetchMarketNews() {
        List<Map<String, Object>> all = new ArrayList<>();
        for (String url : MARKET_RSS) {
            all.addAll(fetchRss(url, 6));
        }
        return all.size() > 25 ? all.subList(0, 25) : all;
    }

    Map<String, Object> fetchStockTwits(String symbol) {
        try {
            JsonNode data = getJson("https://api.stocktwits.com/api/2/streams/symbol/" + symbol + ".json");
            JsonNode messages = data.path("messages");
            int bullish = 0, bearish = 0;
            for (JsonNode m : messages) {
                String s = m.path("entities").path("sentiment").path("basic").asText("");
                if ("Bullish".equals(s)) {
                    bullish++;
                } else if ("Bearish".equals(s)) {
                    bearish++;
                }
            }
            int tagged = bullish + bearish;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("available", true);
            out.put("message_count", messages.size());
            out.put("bullish_count", bullish);
            out.put("bearish_count", bearish);
            out.put("bullish_pct", tagged > 0 ? Math.round((double) bullish / tagged * 100) : null);
            return out;
        } catch (RuntimeException e) {
            log.debug("StockTwits fetch failed for {}: {}", symbol, e.getMessage());
            return Map.of("available", false);
        }
    }

    Map<String, Object> fetchReddit(String symbol) {
        List<Map<String, Object>> posts = new ArrayList<>();
        for (String sub : SUBREDDITS) {
            try {
                String url = "https://www.reddit.com/r/" + sub + "/search.json?q=" + symbol + "+OR+%24"
                        + symbol + "&sort=new&t=day&restrict_sr=true&limit=5";
                JsonNode children = getJson(url, "TradingBot/1.0 (sentiment research; read-only)")
                        .path("data").path("children");
                for (JsonNode child : children) {
                    JsonNode p = child.path("data");
                    Map<String, Object> post = new LinkedHashMap<>();
                    post.put("subreddit", sub);
                    post.put("title", p.path("title").asText(""));
                    post.put("score", p.path("score").asInt(0));
                    posts.add(post);
                }
            } catch (RuntimeException e) {
                log.debug("Reddit r/{} fetch failed for {}: {}", sub, symbol, e.getMessage());
            }
        }
        posts.sort((a, b) -> Integer.compare(asInt(b.get("score")), asInt(a.get("score"))));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", true);
        out.put("post_count", posts.size());
        out.put("posts", posts.size() > 5 ? posts.subList(0, 5) : posts);
        return out;
    }

    Map<String, Object> fetchX(String symbol) {
        if (props.xBearerToken() == null || props.xBearerToken().isBlank()) {
            return Map.of("available", false, "reason", "X_BEARER_TOKEN not configured");
        }
        try {
            String url = "https://api.twitter.com/2/tweets/search/recent?max_results=20&query="
                    + URLEncoder.encode("$" + symbol + " lang:en -is:retweet -is:reply", StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + props.xBearerToken())
                    .timeout(Duration.ofSeconds(10)).GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode data = mapper.readTree(resp.body()).path("data");
            return Map.of("available", true, "tweet_count", data.isArray() ? data.size() : 0);
        } catch (Exception e) {
            log.warn("X fetch failed for {}: {}", symbol, e.getMessage());
            return Map.of("available", false, "reason", e.getMessage() == null ? "error" : e.getMessage());
        }
    }

    // ── HTTP helpers ───────────────────────────────────────────────────────────

    private byte[] getBytes(String url, String ua) {
        try {
            log.debug("Research → GET {}", url);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", ua).timeout(Duration.ofSeconds(8)).GET().build();
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            log.debug("Research ← [{}] {} ({} bytes)", resp.statusCode(), url, resp.body().length);
            if (resp.statusCode() / 100 != 2) {
                throw new RuntimeException("HTTP " + resp.statusCode());
            }
            return resp.body();
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    private JsonNode getJson(String url) {
        return getJson(url, UA);
    }

    private JsonNode getJson(String url, String ua) {
        try {
            return mapper.readTree(getBytes(url, ua));
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static int asInt(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
