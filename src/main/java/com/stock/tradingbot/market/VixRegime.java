package com.stock.tradingbot.market;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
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
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * VIX/SPY regime classifier — Java port of {@code vix_regime.py}. Fetches closes from
 * Yahoo Finance, classifies NORMAL / HIGH_VOL / CRISIS, and caches to vix_regime.json.
 */
@Component
public class VixRegime {

    private static final Logger log = LoggerFactory.getLogger(VixRegime.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");

    private final BotPaths paths;
    private final StateStore store;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    public VixRegime(BotPaths paths, StateStore store, ObjectMapper mapper) {
        this.paths = paths;
        this.store = store;
        this.mapper = mapper;
    }

    /** Fetch VIX + SPY, classify today's regime, write vix_regime.json, return it. */
    public VixRegimeData fetch() {
        VixRegimeData result;
        try {
            List<Double> vix = yahooCloses("^VIX", 120);
            List<Double> spy = yahooCloses("SPY", 10);

            double vixCurrent = vix.get(vix.size() - 1);
            int lookback = Math.min(90, vix.size() - 1);
            double sum = 0;
            for (int i = vix.size() - lookback - 1; i < vix.size() - 1; i++) {
                sum += vix.get(i);
            }
            double vixAvg90d = sum / lookback;
            double vixPrev = vix.size() >= 2 ? vix.get(vix.size() - 2) : vixCurrent;
            boolean vixRising = vixCurrent > vixPrev;

            double spyChangePct = 0.0;
            if (spy.size() >= 2) {
                spyChangePct = (spy.get(spy.size() - 1) - spy.get(spy.size() - 2))
                        / spy.get(spy.size() - 2) * 100;
            }

            String regime;
            if (vixCurrent > vixAvg90d && vixRising && spyChangePct < -1.0) {
                regime = "CRISIS";
            } else if (vixCurrent > vixAvg90d) {
                regime = "HIGH_VOL";
            } else {
                regime = "NORMAL";
            }

            result = new VixRegimeData(regime, round(vixCurrent, 2), round(vixAvg90d, 2),
                    vixRising, round(spyChangePct, 2), OffsetDateTime.now(ET).toString());
        } catch (RuntimeException e) {
            log.warn("VIX regime fetch failed: {} — defaulting to NORMAL", e.getMessage());
            result = new VixRegimeData("NORMAL", 0.0, 0.0, false, 0.0,
                    OffsetDateTime.now(ET).toString());
        }

        store.writeJson(paths.vixRegimeFile(), result);
        log.info("VIX regime: {} | VIX={} (90d avg={}) | SPY={}%",
                result.regime(), result.vixCurrent(), result.vixAvg90d(), result.spyChangePct());
        return result;
    }

    /** Return today's cached regime; NORMAL default if missing. */
    public VixRegimeData load() {
        return store.readJson(paths.vixRegimeFile(), VixRegimeData.class, VixRegimeData::normalDefault);
    }

    private List<Double> yahooCloses(String symbol, int days) {
        String url = "https://query1.finance.yahoo.com/v8/finance/chart/"
                + URLEncoder.encode(symbol, StandardCharsets.UTF_8)
                + "?interval=1d&range=" + days + "d";
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", "Mozilla/5.0")
                .GET().build();
        try {
            log.debug("Yahoo → GET {}", url);
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            log.debug("Yahoo ← [{}] {} ({} bytes)", resp.statusCode(), symbol, resp.body().length());
            if (resp.statusCode() / 100 != 2) {
                throw new RuntimeException("Yahoo HTTP " + resp.statusCode());
            }
            JsonNode closes = mapper.readTree(resp.body())
                    .path("chart").path("result").path(0)
                    .path("indicators").path("quote").path(0).path("close");
            List<Double> out = new ArrayList<>();
            for (JsonNode c : closes) {
                if (!c.isNull()) {
                    out.add(c.asDouble());
                }
            }
            if (out.isEmpty()) {
                throw new RuntimeException("No closes for " + symbol);
            }
            return out;
        } catch (java.io.IOException e) {
            throw new RuntimeException("Yahoo fetch failed for " + symbol, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Yahoo fetch interrupted", e);
        }
    }

    private static double round(double v, int dp) {
        return BigDecimal.valueOf(v).setScale(dp, RoundingMode.HALF_EVEN).doubleValue();
    }
}
