import json
import logging
import re
from datetime import date
from zoneinfo import ZoneInfo

import anthropic

from trading_bot import config
from trading_bot.market.vix_regime import load_trading_params, load_vix_regime

logger = logging.getLogger(__name__)
ET = ZoneInfo("America/New_York")


_TRADE_SUMMARY_KEYS = {
    "symbol", "timestamp", "pnl_pct", "pnl_dollar", "close_reason",
    "entry_composite_score", "exit_composite_score",
    "indicator_signals_at_entry", "claude_reasoning", "entry_sentiment_score",
}


def _load_todays_closed_trades() -> list[dict]:
    if not config.TRADE_JOURNAL_FILE.exists():
        return []
    with open(config.TRADE_JOURNAL_FILE) as f:
        journal = json.load(f)
    today = date.today().isoformat()
    # Strip full indicator snapshots — learning agent only needs summary fields
    return [
        {k: v for k, v in t.items() if k in _TRADE_SUMMARY_KEYS}
        for t in journal
        if t.get("type") == "CLOSE" and t.get("timestamp", "").startswith(today)
    ]


def _load_weights() -> dict:
    with open(config.INDICATOR_WEIGHTS_FILE) as f:
        return json.load(f)


def _save_weights(weights: dict):
    with open(config.INDICATOR_WEIGHTS_FILE, "w") as f:
        json.dump(weights, f, indent=2)


def _save_trading_params(params: dict):
    params["last_updated"] = date.today().isoformat()
    with open(config.TRADING_PARAMS_FILE, "w") as f:
        json.dump(params, f, indent=2)


def run_learning_agent():
    today = date.today().isoformat()
    closed_trades = _load_todays_closed_trades()

    if not closed_trades:
        logger.info("No closed trades today — nothing to learn from.")
        return

    current_weights = _load_weights()
    current_params  = load_trading_params()
    regime_info     = load_vix_regime()
    ai = anthropic.Anthropic(api_key=config.ANTHROPIC_API_KEY)

    # ── Step 1: Performance + regime analysis ────────────────────────────────
    analysis_response = ai.messages.create(
        model=config.CLAUDE_MODEL,
        max_tokens=1200,
        system=[
            {
                "type": "text",
                "text": (
                    "Quant analyst reviewing closed trades. Output JSON only — no text outside JSON.\n"
                    "Weight rules: max ±5/indicator/day, total must sum to 100.\n"
                    "Param rules: entry_start_hour 9-11, entry_end_hour 13-15, "
                    "rsi_buy_max 30-80, rsi_buy_max_high_vol 25-65, "
                    "vwap_slope_min -1.0 to 0.0, high_vol_position_mult 0.25-0.75.\n"
                    "Only change params with strong evidence; else keep current value."
                ),
                "cache_control": {"type": "ephemeral"},
            }
        ],
        messages=[
            {
                "role": "user",
                "content": (
                    f"Date:{today} Regime:{json.dumps(regime_info)}\n"
                    f"Trades:{json.dumps(closed_trades)}\n"
                    f"Weights:{json.dumps(current_weights)}\n"
                    f"Params:{json.dumps(current_params)}\n\n"
                    "Return JSON:\n"
                    '{"total_trades":<int>,"winning_trades":<int>,"losing_trades":<int>,'
                    '"total_pnl_dollar":<float>,"win_rate_pct":<float>,'
                    '"market_conditions":"<trending|ranging|high_vol|low_vol|mixed>",'
                    '"regime_impact":"<≤8 words>",'
                    '"indicator_performance":{"<name>":{"accuracy_pct":<0-100>,"weight_adjustment":<-5to5>,"notes":"<≤8 words>"}},'
                    '"suggested_params":{"entry_start_hour":<int>,"entry_end_hour":<int>,"rsi_buy_max":<int>,'
                    '"rsi_buy_max_high_vol":<int>,"vwap_slope_min":<float>,"high_vol_position_mult":<float>,'
                    '"stop_loss_pct":<float>,"take_profit_pct":<float>},'
                    '"strategy_learnings":["<≤10 words each, max 5 items>"],'
                    '"per_stock_notes":{"<SYM>":"<≤8 words>"}}'
                ),
            }
        ],
    )

    text = analysis_response.content[0].text.strip()
    match = re.search(r"\{.*\}", text, re.DOTALL)
    if not match:
        logger.error("Could not parse learning agent analysis.")
        return

    analysis = json.loads(match.group())

    # ── Step 2: Update indicator weights ────────────────────────────────────
    new_weights = dict(current_weights)
    for indicator, data in analysis.get("indicator_performance", {}).items():
        if indicator in new_weights:
            adj = float(data.get("weight_adjustment", 0))
            new_weights[indicator] = max(1.0, new_weights[indicator] + adj)

    total = sum(new_weights.values())
    if total > 0:
        new_weights = {k: round(v / total * 100, 2) for k, v in new_weights.items()}

    _save_weights(new_weights)
    logger.info(f"Weights updated: {new_weights}")

    # ── Step 3: Update trading params ───────────────────────────────────────
    suggested = analysis.get("suggested_params", {})
    new_params = dict(current_params)
    param_keys = [
        "entry_start_hour", "entry_end_hour", "rsi_buy_max", "rsi_buy_max_high_vol",
        "vwap_slope_min", "high_vol_position_mult", "stop_loss_pct", "take_profit_pct",
    ]
    changed_params = []
    for key in param_keys:
        if key in suggested and suggested[key] != current_params.get(key):
            old_val = current_params.get(key)
            new_val = suggested[key]
            new_params[key] = new_val
            changed_params.append(f"{key}: {old_val} → {new_val}")

    _save_trading_params(new_params)
    if changed_params:
        logger.info(f"Trading params updated: {', '.join(changed_params)}")
    else:
        logger.info("Trading params unchanged today.")

    # ── Step 4: Append to performance log ───────────────────────────────────
    log_lines = [
        f"\n## {today}\n",
        f"**Regime:** {regime_info.get('regime', 'NORMAL')} | "
        f"VIX={regime_info.get('vix_current', 0):.1f} (90d avg={regime_info.get('vix_avg_90d', 0):.1f}) | "
        f"SPY={regime_info.get('spy_change_pct', 0):+.2f}%",
        f"**Trades:** {analysis.get('total_trades', 0)} total | "
        f"W:{analysis.get('winning_trades', 0)} L:{analysis.get('losing_trades', 0)} | "
        f"Win rate: {analysis.get('win_rate_pct', 0):.1f}% | "
        f"P&L: ${analysis.get('total_pnl_dollar', 0):.2f}",
        f"**Market conditions:** {analysis.get('market_conditions', 'unknown')} | "
        f"Regime impact: {analysis.get('regime_impact', 'n/a')}\n",
        "### Indicator Performance\n",
    ]
    for indicator, data in analysis.get("indicator_performance", {}).items():
        old_w = current_weights.get(indicator, 0)
        new_w = new_weights.get(indicator, 0)
        adj   = data.get("weight_adjustment", 0)
        adj_str = f"+{adj}" if adj > 0 else str(adj)
        log_lines.append(
            f"- **{indicator}**: accuracy={data.get('accuracy_pct', 0):.0f}% | "
            f"weight {old_w}% → {new_w}% ({adj_str}%) | {data.get('notes', '')}"
        )

    if changed_params:
        log_lines.append("\n### Param Changes\n")
        for c in changed_params:
            log_lines.append(f"- {c}")

    log_lines.append("\n### Strategy Learnings\n")
    for lesson in analysis.get("strategy_learnings", []):
        log_lines.append(f"- {lesson}")

    log_lines.append("\n### Per-Stock Notes\n")
    for sym, note in analysis.get("per_stock_notes", {}).items():
        log_lines.append(f"- **{sym}**: {note}")

    log_lines.append("\n---")
    entry = "\n".join(log_lines) + "\n"
    existing = (
        config.INDICATOR_PERFORMANCE_LOG.read_text()
        if config.INDICATOR_PERFORMANCE_LOG.exists()
        else "# Indicator Performance Log\n"
    )
    config.INDICATOR_PERFORMANCE_LOG.write_text(existing + entry)

    # ── Step 5: Update strategy memory ──────────────────────────────────────
    current_memory = config.STRATEGY_MEMORY_FILE.read_text() if config.STRATEGY_MEMORY_FILE.exists() else ""
    # Cap memory sent to Claude — it grows daily and old entries are stale
    if len(current_memory) > config.STRATEGY_MEMORY_MAX_CHARS:
        current_memory = current_memory[-config.STRATEGY_MEMORY_MAX_CHARS:]

    memory_response = ai.messages.create(
        model=config.CLAUDE_MODEL,
        max_tokens=1000,
        system=[
            {
                "type": "text",
                "text": (
                    "Rewrite the trading strategy memory document incorporating today's learnings.\n"
                    "Rules: bullet points only — no prose paragraphs. Numbers and conditions, not opinions.\n"
                    "Under 800 words. Remove stale/contradicted entries. Preserve hard rules.\n\n"
                    "Sections (keep all):\n"
                    "## General Rules\n"
                    "## Market Regime Playbook\n"
                    "## Entry Filter Rules\n"
                    "## Momentum Playbook\n"
                    "## Indicator Weights\n"
                    "## Per-Stock Notes"
                ),
                "cache_control": {"type": "ephemeral"},
            }
        ],
        messages=[
            {
                "role": "user",
                "content": (
                    f"Analysis:{json.dumps(analysis)}\n"
                    f"Weights:{json.dumps(new_weights)}\n"
                    f"Params:{json.dumps(new_params)}\n"
                    f"Regime:{json.dumps(regime_info)}\n"
                    f"Current memory:\n{current_memory or 'None.'}"
                ),
            }
        ],
    )

    config.STRATEGY_MEMORY_FILE.write_text(memory_response.content[0].text.strip())
    logger.info(
        f"Learning agent complete. "
        f"W:{analysis.get('winning_trades')}/L:{analysis.get('losing_trades')}, "
        f"P&L=${analysis.get('total_pnl_dollar', 0):.2f} | "
        f"Regime={regime_info.get('regime')} | "
        f"Params changed: {len(changed_params)}"
    )


if __name__ == "__main__":
    from trading_bot.logging_setup import enable_console_logging
    enable_console_logging()
    run_learning_agent()
