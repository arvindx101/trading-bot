package com.stock.tradingbot.market;

import com.fasterxml.jackson.core.type.TypeReference;
import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Loads/saves the learning-agent-tuned trading params, falling back to config defaults —
 * Java port of {@code load_trading_params}/{@code _save_trading_params}.
 */
@Component
public class TradingParamsStore {

    private static final ZoneId ET = ZoneId.of("America/New_York");

    private final AppProperties props;
    private final BotPaths paths;
    private final StateStore store;

    public TradingParamsStore(AppProperties props, BotPaths paths, StateStore store) {
        this.props = props;
        this.paths = paths;
        this.store = store;
    }

    /** Defaults from config, overlaid with any saved (learned) values. */
    public Map<String, Object> load() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("entry_start_hour", props.entryStartHour());
        params.put("entry_end_hour", props.entryEndHour());
        params.put("rsi_buy_max", props.rsiBuyMax());
        params.put("rsi_buy_max_high_vol", props.rsiBuyMaxHighVol());
        params.put("vwap_slope_min", props.vwapSlopeMin());
        params.put("high_vol_position_mult", props.highVolPositionMult());
        params.put("stop_loss_pct", props.stopLossPct());
        params.put("take_profit_pct", props.takeProfitPct());

        if (store.exists(paths.tradingParamsFile())) {
            Map<String, Object> saved =
                    store.readJson(paths.tradingParamsFile(), new TypeReference<>() {}, Map::of);
            params.putAll(saved);
        }
        return params;
    }

    public void save(Map<String, Object> params) {
        params.put("last_updated", LocalDate.now(ET).toString());
        store.writeJson(paths.tradingParamsFile(), params);
    }
}
