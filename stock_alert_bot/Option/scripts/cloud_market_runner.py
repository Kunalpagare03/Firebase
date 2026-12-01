import time
import os
import sys
import logging
import threading
import json
import argparse
import math
import pickle
import numpy as np
import pandas as pd
from datetime import datetime, timedelta, timezone
from collections import deque, defaultdict
import firebase_admin
from firebase_admin import credentials, firestore, messaging

# Setup Path
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from step1_fetch import get_option_chain
from step1_fetch_angel import get_option_chain_angel
from step2_parse import parse_option_chain
from step7_dashboard import build_dashboard, json_safe
from step6_buildup import classify_buildup
from step9_deep_dive_analysis import perform_deep_dive
from utils.firebase_sync import sync_to_firestore
from brokers.angel_one import start_live_feed, get_latest_spot, get_live_status
from stock_alert.market_hours import market_status
from stock_alert.price_action import analyze_price_action_or_unavailable
from stock_alert.greeks import analyze_chain_greeks
from stock_alert.live_signal_engine import (
    analyze_time_window_reversal,
    compute_quant_option_chain,
    detect_big_momentum_fractal_alert,
    detect_hft_burst,
    select_optimal_strike,
    synthesize_proof_of_evidence,
)
from src.trend_detector import analyze_price_structure
from oi_trend import fetch as fetch_oi_trend, today as get_oi_trend_today

IST = timezone(timedelta(hours=5, minutes=30))

logging.basicConfig(level=logging.INFO, format='%(asctime)s - %(name)s - %(levelname)s - %(message)s')
log = logging.getLogger("CloudTerminal")

# Multi-Instrument Memory (Deduplicated)
_chart_history = defaultdict(lambda: deque(maxlen=10000))
_last_chain_refresh = defaultdict(int)
_cached_chain = {}
_cached_spot = {}
_cached_df_prev = {}
_cached_expiry = {}
_oi_trend_reading_cache = {}
_oi_trend_cache_updated_at = {}
_oi_history_refresh_started = False
OPTION_SYMBOLS = ("NIFTY", "BANKNIFTY", "SENSEX", "RELIANCE", "HDFCBANK", "ICICIBANK", "INFY", "TCS", "SBIN")

# Option-chain positioning changes more slowly than a quote feed.  Keep the
# analysis cadence in one place so the scheduler and the mobile client agree.
CONFIG_PATH = os.path.join(ROOT, "config", "settings.json")
try:
    with open(CONFIG_PATH, "r", encoding="utf-8") as config_file:
        CONFIG = json.load(config_file)
except (OSError, json.JSONDecodeError):
    CONFIG = {}
REFRESH_SECONDS = max(60, int(CONFIG.get("refresh_minutes", 5)) * 60)
OI_TREND_DATA_DIR = os.path.join(ROOT, "oi_data")


def _refresh_oi_trend_history():
    latest_completed_session = datetime.now(IST).date() - timedelta(days=1)
    try:
        fetch_oi_trend(
            OI_TREND_DATA_DIR,
            latest_completed_session - timedelta(days=14),
            latest_completed_session,
        )
    except (OSError, ValueError, RuntimeError) as error:
        log.warning("Could not refresh NSE OI trend history: %s", error)


def _start_oi_trend_history_refresh():
    global _oi_history_refresh_started
    if _oi_history_refresh_started:
        return
    _oi_history_refresh_started = True
    threading.Thread(
        target=_refresh_oi_trend_history,
        name="nse-oi-history-refresh",
        daemon=True,
    ).start()


def acquire_runner_lock(lock_path=None):
    path = lock_path or os.path.join(ROOT, "logs", "cloud_market_runner.lock")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    handle = open(path, "a+b")
    handle.seek(0, os.SEEK_END)
    if handle.tell() == 0:
        handle.write(b"\0")
        handle.flush()
    handle.seek(0)
    try:
        if os.name == "nt":
            import msvcrt
            msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except (OSError, BlockingIOError):
        handle.close()
        return None
    return handle


def _get_oi_trend_reading(symbol):
    if symbol not in {"NIFTY", "BANKNIFTY"}:
        return {
            "available": False,
            "symbol": symbol,
            "limitation": "The F1-F11 study in the attached specification covers NIFTY and BANKNIFTY only.",
        }

    now = time.monotonic()
    cached_at = _oi_trend_cache_updated_at.get(symbol, 0)
    if now - cached_at < 300:
        return dict(_oi_trend_reading_cache[symbol])

    try:
        reading = get_oi_trend_today(OI_TREND_DATA_DIR, symbol)
    except (OSError, EOFError, pickle.UnpicklingError, ValueError, KeyError) as error:
        log.warning("NSE OI trend data unavailable for %s: %s", symbol, error)
        reading = {
            "symbol": symbol,
            "reading": "UNAVAILABLE",
            "reason": str(error),
        }

    available = reading.get("F11_trend") in {"BULLISH", "BEARISH", "NEUTRAL"}
    reading.update({
        "available": available,
        "symbol": symbol,
        "exchange_date": reading.get("date", ""),
        "tested_hit_rate": "",
        "limitation": (
            "Historical daily NSE F&O close; context only, not a guaranteed next-day signal. "
            "Run the two-year backtest separately before interpreting an edge."
        ) if available else (
            "NSE F&O history is unavailable or incomplete. Download daily bhavcopies; "
            "F11 remains unavailable until both futures and option-chain inputs exist."
        ),
    })
    _oi_trend_reading_cache[symbol] = dict(reading)
    _oi_trend_cache_updated_at[symbol] = now
    return reading


def _fetch_option_chain(symbol, spot_price=None):
    if symbol == "SENSEX":
        return get_option_chain_angel(symbol, spot_price)
    try:
        return get_option_chain(symbol)
    except Exception as exc:
        log.warning("NSE option chain failed for %s (%s); falling back to Angel One NFO", symbol, exc)
        return get_option_chain_angel(symbol, spot_price)


def _trade_notification_payload(symbol, deep_analysis, live_signal):
    if not live_signal or live_signal.get("action") not in ("BUY CALL", "BUY PUT"):
        return None

    try:
        strike = float(live_signal.get("strike") or 0)
        entry = float(live_signal.get("estimated_premium") or 0)
        target = float(live_signal.get("target_premium") or 0)
        stop_loss = float(live_signal.get("stop_loss_premium") or 0)
        target_spot = float(live_signal.get("target_spot") or 0)
        stop_loss_spot = float(live_signal.get("stop_loss_spot") or 0)
        if any(
            not math.isfinite(value) or value <= 0
            for value in (strike, entry, target, stop_loss, target_spot, stop_loss_spot)
        ):
            return None
        if target <= entry or stop_loss >= entry:
            return None
    except (TypeError, ValueError):
        return None

    contract = str(live_signal.get("recommended_contract") or "").strip()
    reason = str(deep_analysis.get("summary") or deep_analysis.get("entry_condition") or "").strip()
    if not contract or not reason:
        return None

    action = str(live_signal["action"])
    body = (
        f"{action}: {contract}\n"
        f"Entry ₹{entry:.2f} · Target ₹{target:.2f} · SL ₹{stop_loss:.2f}\n"
        f"Spot target ₹{target_spot:.2f} · spot SL ₹{stop_loss_spot:.2f}\n"
        f"Why active: {reason}"
    )
    return {
        "title": f"TRADE ACTIVE · {symbol}",
        "body": body,
        "symbol": str(symbol),
        "action": action,
        "contract": contract,
        "strike": f"{strike:g}",
        "entry_premium": f"{entry:.2f}",
        "target_premium": f"{target:.2f}",
        "stop_loss_premium": f"{stop_loss:.2f}",
        "target_spot": f"{target_spot:.2f}",
        "stop_loss_spot": f"{stop_loss_spot:.2f}",
        "reason": reason,
    }


def _notify_trade_active(db, symbol, payload):
    state_ref = db.collection("option_trade_alert_state").document(symbol)
    try:
        state = state_ref.get()
        previous = (state.to_dict() or {}) if state.exists else {}
        if payload is None:
            if previous.get("is_active"):
                state_ref.set({"is_active": False}, merge=True)
            return

        signature = f"{payload['action']}|{payload['contract']}"
        if previous.get("is_active") and previous.get("signature") == signature:
            return

        sent = 0
        token_documents = db.collection_group("notification_tokens").stream()
        for token_document in token_documents:
            token = token_document.id
            try:
                messaging.send(messaging.Message(fid=token, data=payload))
                sent += 1
            except Exception as error:
                log.error("Failed to send trade alert to a registered device: %s", error)

        if sent:
            state_ref.set({
                "is_active": True,
                "signature": signature,
                "notified_at": datetime.now(IST).isoformat(),
            }, merge=True)
            log.info("Sent %s trade-active alert to %d device(s).", symbol, sent)
        else:
            log.warning("No registered device received the %s trade-active alert.", symbol)
    except Exception:
        log.exception("Could not process the %s trade-active alert.", symbol)


def load_initial_history(db, symbols):
    for sym in symbols:
        try:
            doc_snap = db.collection("option_sentiment").document(sym).get()
            if doc_snap.exists:
                hist = doc_snap.to_dict().get("spot_history", [])
                for h in hist: _chart_history[sym].append(h)
                log.info(f"Loaded {len(hist)} history points for {sym}")
        except: pass

def calculate_technicals(prices):
    if len(prices) < 14: return {"rsi": "-", "macd": "-", "trendline": "N/A", "candle": "N/A"}
    recent = prices[-60:]
    deltas = np.diff(recent)
    gain = np.where(deltas > 0, deltas, 0)
    loss = np.where(deltas < 0, -deltas, 0)
    avg_gain = np.mean(gain[-14:])
    avg_loss = np.mean(loss[-14:])
    rsi = 100 - (100 / (1 + (avg_gain/avg_loss))) if avg_loss != 0 else 100
    series = pd.Series(recent)
    ema9 = series.ewm(span=9, adjust=False).mean().iloc[-1]
    ema21 = series.ewm(span=21, adjust=False).mean().iloc[-1]
    ema12 = series.ewm(span=12, adjust=False).mean().iloc[-1]
    ema26 = series.ewm(span=26, adjust=False).mean().iloc[-1]
    macd = ema12 - ema26
    slope_window = recent[-20:] if len(recent) >= 20 else recent
    slope = (slope_window[-1] - slope_window[0]) / max(len(slope_window), 1)
    trendline = "Bullish" if (ema9 > ema21 and slope >= 0) or slope > 0 else "Bearish" if (ema9 < ema21 and slope <= 0) or slope < 0 else "Neutral"
    return {"rsi": round(rsi, 1), "macd": round(macd, 2), "trendline": trendline, "candle": "Bullish" if recent[-1] > recent[-2] else "Bearish"}

def _get_trade_decision(data, tech, structure):
    sig = data.get('final_signal', 'Neutral')
    is_breakout = structure.get('is_breakout', False)
    pattern = structure.get('chart_pattern', '')
    if is_breakout:
        if "Bull" in pattern or "W-Pattern" in pattern: return f"BREAKOUT: {pattern}. Buy at {data['spot_price']}"
        elif "Bear" in pattern or "M-Pattern" in pattern: return f"BREAKDOWN: {pattern}. Sell at {data['spot_price']}"
    if sig == 'Bullish' and tech['trendline'] == 'Bullish': return f"Bullish: Support hold with OI build."
    elif sig == 'Bearish' and tech['trendline'] == 'Bearish': return f"Bearish: Resistance building. Target lower."
    return f"Price and OI are mixed; wait for a clean break or support hold."


def _deep_analysis_summary(data, structure, greeks, price_action):
    """Combine live price, OI and volume into an explainable setup watch."""
    deep = data.get("deep_dive") or {}
    signal = data.get("final_signal", "Neutral")
    confirmations = []
    score = 0

    option_read = (data.get("oi_directional_read") or "").lower()
    buildup_overall = (data.get("oi_buildup_overall") or "").lower()
    pressure = (deep.get("market_pressure") or "").lower()
    price_read = (price_action.get("reading") or "").lower()
    chart_trend = (structure.get("trend") or "Neutral")
    pcr_oi = float(data.get("pcr_oi") or 1.0)

    if signal != "Neutral" and signal.lower() in option_read:
        confirmations.append("OI positioning agrees with the directional read")
        score += 1
    if signal != "Neutral" and signal.lower() in buildup_overall:
        confirmations.append("Option chain buildup agrees with the directional read")
        score += 1
    if signal == "Bullish" and pcr_oi >= 1.1:
        confirmations.append(f"Put-heavy PCR OI ({pcr_oi:.2f}) supports upside")
        score += 1
    elif signal == "Bearish" and 0 < pcr_oi <= 0.9:
        confirmations.append(f"Call-heavy PCR OI ({pcr_oi:.2f}) caps upside")
        score += 1
    if signal == "Bullish" and "buying" in pressure:
        confirmations.append("Put-side volume supports the bullish read")
        score += 1
    elif signal == "Bearish" and "selling" in pressure:
        confirmations.append("Call-side volume supports the bearish read")
        score += 1
    if signal.lower() in price_read:
        confirmations.append("Daily price action agrees")
        score += 1
    if signal == chart_trend:
        confirmations.append("Live chart structure agrees")
        score += 1
    if structure.get("is_breakout"):
        confirmations.append(f"Pattern event: {structure.get('chart_pattern', 'breakout')}")
        score += 1

    votes = []
    if "bullish" in option_read or "bullish" in buildup_overall:
        votes.append("Bullish")
    elif "bearish" in option_read or "bearish" in buildup_overall:
        votes.append("Bearish")
    if pcr_oi >= 1.1:
        votes.append("Bullish")
    elif 0 < pcr_oi <= 0.9:
        votes.append("Bearish")
    if "bullish" in (deep.get("vol_pcr_sentiment") or "").lower() or "buying" in pressure:
        votes.append("Bullish")
    elif "bearish" in (deep.get("vol_pcr_sentiment") or "").lower() or "selling" in pressure:
        votes.append("Bearish")
    if chart_trend in ("Bullish", "Bearish"):
        votes.append(chart_trend)
    if "bullish" in price_read:
        votes.append("Bullish")
    elif "bearish" in price_read:
        votes.append("Bearish")
    bullish_votes = votes.count("Bullish")
    bearish_votes = votes.count("Bearish")
    candidate = "CALL WATCH" if bullish_votes >= 2 and bullish_votes > bearish_votes else (
        "PUT WATCH" if bearish_votes >= 2 and bearish_votes > bullish_votes else "WAIT"
    )
    support = data.get("support_zones") or []
    resistance = data.get("resistance_zones") or []
    spot = float(data.get("spot_price") or 0)
    support_below = [float(level) for level in support if float(level) < spot]
    resistance_above = [float(level) for level in resistance if float(level) > spot]
    invalidation = max(support_below) if candidate == "CALL WATCH" and support_below else (
        min(resistance_above) if candidate == "PUT WATCH" and resistance_above else 0
    )
    target = min(resistance_above) if candidate == "CALL WATCH" and resistance_above else (
        max(support_below) if candidate == "PUT WATCH" and support_below else 0
    )

    confidence = "High" if score >= 4 else "Moderate" if score >= 2 else "Low"
    summary = "; ".join(confirmations) if confirmations else "Mixed inputs — wait for price and OI confirmation."
    if signal == "Bullish" and score >= 2:
        next_candle = "Bullish continuation watch. Confirm only if the next candle holds above support."
    elif signal == "Bearish" and score >= 2:
        next_candle = "Bearish continuation watch. Confirm only if the next candle stays below resistance."
    else:
        next_candle = "No directional candle call. Wait for the next candle to close with price and OI confirmation."
    return {
        "confidence": confidence,
        "confirmation_count": score,
        "direction": candidate,
        "bullish_votes": bullish_votes,
        "bearish_votes": bearish_votes,
        "entry_condition": (
            f"Wait for spot to hold above {spot:.2f} and confirm with the next candle"
            if candidate == "CALL WATCH" else
            f"Wait for spot to hold below {spot:.2f} and confirm with the next candle"
            if candidate == "PUT WATCH" else
            "No aligned setup; wait for price, OI and volume to agree"
        ),
        "invalidation_spot": invalidation,
        "target_spot": target,
        "data_note": "Bias is conditional evidence, not a guaranteed direction. Fast-tape activity is a proxy, not verified HFT attribution.",
        "summary": summary,
        "chart_pattern": structure.get("chart_pattern", "Building data"),
        "chart_trend": chart_trend,
        "chart_confidence": structure.get("confidence", 0),
        "market_pressure": deep.get("market_pressure", "Unavailable"),
        "volume_pcr": deep.get("volume_pcr", 0),
        "volume_read": deep.get("vol_pcr_sentiment", "Neutral"),
        "greeks_summary": greeks.get("summary", greeks.get("reason", "Greeks unavailable")),
        "next_candle_outlook": next_candle,
    }

def build_full_analysis(symbol, db=None):
    try:
        now = time.time()
        live_spot = get_latest_spot(symbol)
        if live_spot:
            _chart_history[symbol].append({"time": int(now * 1000), "value": float(live_spot)})

        if now - _last_chain_refresh[symbol] >= REFRESH_SECONDS or symbol not in _cached_chain:
            raw = _fetch_option_chain(symbol, live_spot)
            df, spot_chain = parse_option_chain(raw, expiry=raw.get("_selected_expiry"))
            if spot_chain is not None and float(spot_chain) > 0.0:
                _cached_spot[symbol] = float(spot_chain)
                if not live_spot:
                    _chart_history[symbol].append({
                        "time": int(now * 1000),
                        "value": float(spot_chain),
                    })
            _cached_df_prev[symbol] = _cached_chain.get(symbol, df)
            _cached_chain[symbol] = df
            _cached_expiry[symbol] = raw.get("_selected_expiry", raw.get("expiry", ""))
            _last_chain_refresh[symbol] = now

        if symbol in _cached_chain:
            df = _cached_chain[symbol]
            df_prev = _cached_df_prev.get(symbol, df)
            prices = [s['value'] for s in _chart_history[symbol]]
            spot = live_spot if live_spot and float(live_spot) > 0.0 else _cached_spot.get(symbol)
            if not spot and prices:
                spot = prices[-1]
            if not spot or not float(spot) > 0.0:
                log.error("No valid live or option-chain spot price is available for %s", symbol)
                return False
            spot = float(spot)

            tech = calculate_technicals(prices)
            structure = analyze_price_structure(prices)
            data = build_dashboard(df_prev, df, spot)
            decision = _get_trade_decision(data, tech, structure)

            # --- FULL MIRROR FIELDS ---
            data["trade_alert"] = {
                "action": "BUY CALL" if "Bullish" in decision or "BREAKOUT" in decision else "BUY PUT" if "Bearish" in decision or "BREAKDOWN" in decision else "WAIT",
                "trigger": decision,
                "note": f"System Live ({len(prices)} ticks)",
                "technicals": tech
            }
            data["decision_note"] = decision
            data["oi_trend"] = "Strong" if abs(data.get("pcr_oi", 1) - 1) > 0.1 else "Moderate"

            deep = data.get("deep_dive", {})
            call_v = deep.get("top_call_vol_strikes", [{}])[0].get("call_volume", 0)
            put_v = deep.get("top_put_vol_strikes", [{}])[0].get("put_volume", 0)
            oi_building = data.get("oi_building_analysis", {})
            call_oi_change = int(oi_building.get("call_oi_change", 0) or 0)
            put_oi_change = int(oi_building.get("put_oi_change", 0) or 0)
            data["vol_flow"] = f"{'Bullish' if call_v > put_v else 'Bearish'} flow | Call vol {call_v} | Put vol {put_v}"
            data["vol_deltas"] = f"call {call_v}, put {put_v}"
            data["oi_deltas"] = f"Call OI {call_oi_change:+,} | Put OI {put_oi_change:+,}"
            data["countdown_sec"] = max(0, int(REFRESH_SECONDS - (now - _last_chain_refresh[symbol])))

            data["price_structure"] = structure
            full_chain = df.copy()
            full_chain["total_oi"] = full_chain["call_oi"] + full_chain["put_oi"]
            previous_by_strike = df_prev.drop_duplicates("strike").set_index("strike")
            for side in ("call", "put"):
                oi_column, ltp_column = f"{side}_oi", f"{side}_ltp"
                full_chain[f"window_{side}_oi_change"] = full_chain["strike"].map(previous_by_strike[oi_column]).rsub(full_chain[oi_column]).fillna(0)
                previous_ltp = full_chain["strike"].map(previous_by_strike[ltp_column])
                full_chain[f"{side}_buildup"] = [
                    classify_buildup(float(price - old_price), float(oi_delta))
                    if pd.notna(old_price) else "No prior snapshot"
                    for price, old_price, oi_delta in zip(
                        full_chain[ltp_column], previous_ltp, full_chain[f"window_{side}_oi_change"]
                    )
                ]
            full_chain["oi_side"] = full_chain.apply(
                lambda row: "Put-side support" if row["window_put_oi_change"] > row["window_call_oi_change"]
                else "Call-side resistance" if row["window_call_oi_change"] > row["window_put_oi_change"]
                else "Balanced", axis=1
            )
            chain_records = full_chain.to_dict("records")
            data["option_chain"] = chain_records
            data["chain_expiry"] = str(_cached_expiry.get(symbol, ""))
            data["chain_updated_at"] = datetime.fromtimestamp(
                _last_chain_refresh[symbol], tz=IST
            ).strftime("%Y-%m-%d %H:%M:%S")
            data["greeks"] = json_safe(
                analyze_chain_greeks(df, spot, expiry=data["chain_expiry"])
            )
            data["price_action"] = json_safe(analyze_price_action_or_unavailable(symbol))
            data["deep_analysis"] = _deep_analysis_summary(
                data, structure, data["greeks"], data["price_action"]
            )
            data["trade_alert"]["action"] = data["deep_analysis"]["direction"]
            data["trade_alert"]["trigger"] = data["deep_analysis"]["entry_condition"]
            data["trade_alert"]["note"] = "Conditional setup from price, OI and volume alignment"
            if data["deep_analysis"]["direction"] != "WAIT" and not full_chain.empty:
                atm = full_chain.iloc[(full_chain["strike"] - spot).abs().argsort()[:1]].iloc[0]
                is_call = data["deep_analysis"]["direction"] == "CALL WATCH"
                data["deep_analysis"]["option_contract"] = f"{int(atm['strike'])} {'CE' if is_call else 'PE'}"
                data["deep_analysis"]["option_premium"] = float(atm["call_ltp"] if is_call else atm["put_ltp"])
            else:
                data["deep_analysis"]["option_contract"] = "WAIT"
                data["deep_analysis"]["option_premium"] = 0
            direction = data["deep_analysis"]["direction"]
            trade_action = {
                "CALL WATCH": "BUY CALL",
                "PUT WATCH": "BUY PUT",
            }.get(direction)
            live_signal = (
                select_optimal_strike(symbol, spot, trade_action, option_chain=full_chain)
                if trade_action else None
            )
            if live_signal:
                ltp_column = "call_ltp" if live_signal["option_type"] == "CE" else "put_ltp"
                matching_rows = full_chain[
                    (full_chain["strike"] - float(live_signal["strike"])).abs() < 0.5
                ]
                chain_ltp = (
                    float(matching_rows.iloc[0][ltp_column])
                    if not matching_rows.empty else 0
                )
                if not math.isfinite(chain_ltp) or chain_ltp <= 0:
                    live_signal = None
            data["live_trade_signal"] = json_safe(live_signal or {})

            # Quantitative analytics modules fed directly to Firestore UI cards
            feed = get_live_status(symbol)
            tick_rate = float(feed.get("tick_rate_10s") or 0.0)
            move_pct = float(feed.get("move_10s_pct") or 0.0)
            data["quant_option_chain"] = json_safe(
                compute_quant_option_chain(
                    symbol,
                    spot,
                    chain_records,
                    pcr_oi=float(data.get("pcr_oi") or 1.0),
                    pcr_vol=float(data.get("pcr_volume") or 1.0),
                )
            )
            data["proof_of_evidence"] = json_safe(
                synthesize_proof_of_evidence(
                    trade_action or "WAIT",
                    spot,
                    data,
                    tech,
                    structure,
                )
            )
            data["big_momentum_alert"] = json_safe(
                detect_big_momentum_fractal_alert(symbol, spot, prices, data, structure)
            )
            data["time_window_reversal"] = json_safe(
                analyze_time_window_reversal(
                    spot,
                    prices,
                    data.get("support_zones") or [],
                    data.get("resistance_zones") or [],
                    datetime.now(IST).strftime("%H:%M"),
                )
            )
            data["hft_burst_alert"] = json_safe(
                detect_hft_burst(prices, live_tick_rate_10s=tick_rate, live_move_10s_pct=move_pct)
            )
            data["regime"] = (
                "Trending Expansion" if structure.get("is_breakout")
                else f"{structure.get('trend', 'Neutral')} Regime"
            )
            if live_signal and float(live_signal.get("estimated_premium") or 0) > 0:
                ep = float(live_signal["estimated_premium"])
                tp = float(live_signal.get("target_premium") or ep)
                sl = float(live_signal.get("stop_loss_premium") or ep)
                data["expected_value"] = round(0.55 * (tp - ep) - 0.45 * (ep - sl), 2)
            else:
                data["expected_value"] = 0.0

            # Fake breakout check on latest candles
            fake_status = {
                "status": "NORMAL_PRICE_ACTION",
                "is_fake_breakout": False,
                "is_fake_breakdown": False,
                "has_trap": False,
                "recommendation": "NEUTRAL",
                "reason": "Price movement is inside normal intraday boundaries.",
                "upper_wick_ratio": 0.0,
                "lower_wick_ratio": 0.0,
                "volume_ratio": 1.0,
            }
            if len(prices) >= 6:
                seg = prices[-6:]
                hi, lo = max(seg), min(seg)
                rng = max(hi - lo, 0.01)
                uw = round((hi - max(seg[0], seg[-1])) / rng, 3)
                lw = round((min(seg[0], seg[-1]) - lo) / rng, 3)
                fake_status["upper_wick_ratio"] = uw
                fake_status["lower_wick_ratio"] = lw
                if uw >= 0.60 and seg[-1] < seg[0]:
                    fake_status.update({
                        "status": "BULL_TRAP_WARNING",
                        "is_fake_breakout": True,
                        "has_trap": True,
                        "recommendation": "AVOID CALLS",
                        "reason": "Long upper wick rejection detected near high.",
                    })
                elif lw >= 0.60 and seg[-1] > seg[0]:
                    fake_status.update({
                        "status": "BEAR_TRAP_WARNING",
                        "is_fake_breakdown": True,
                        "has_trap": True,
                        "recommendation": "AVOID PUTS",
                        "reason": "Long lower wick defense detected near low.",
                    })
            data["fake_breakout_analysis"] = fake_status

            # Hero-Zero screening on expiry day 13:15-14:00 IST
            now_ist = datetime.now(IST)
            hhmm = now_ist.hour * 100 + now_ist.minute
            is_today_expiry = data["chain_expiry"] in {
                now_ist.strftime("%Y-%m-%d"),
                now_ist.strftime("%d-%b-%Y"),
                now_ist.strftime("%d%b%Y").upper(),
            }
            hz = {"is_hero_zero_candidate": False, "recommendation": "NO_HERO_ZERO_TRADE"}
            if is_today_expiry and 1315 <= hhmm <= 1400 and trade_action and not full_chain.empty:
                is_call_hz = trade_action == "BUY CALL"
                prem_col = "call_ltp" if is_call_hz else "put_ltp"
                hz_rows = full_chain[
                    (full_chain[prem_col] >= 3.0)
                    & (full_chain[prem_col] <= 50.0)
                    & (((full_chain["strike"] - spot).abs() / spot) <= 0.015)
                ].copy()
                if not hz_rows.empty:
                    hz_rows["dist"] = (hz_rows["strike"] - spot).abs()
                    pick = hz_rows.sort_values("dist").iloc[0]
                    ep = float(pick[prem_col])
                    hz = {
                        "is_hero_zero_candidate": True,
                        "recommendation": trade_action,
                        "reason": f"Expiry-day hero-zero candidate aligned with {direction}.",
                        "contract": f"{symbol} {int(pick['strike'])} {'CE' if is_call_hz else 'PE'}",
                        "entry_premium": round(ep, 2),
                        "target_1_premium": round(ep * 2.5, 2),
                        "target_2_premium": round(ep * 4.0, 2),
                        "stop_loss_premium": round(max(1.0, ep * 0.45), 2),
                        "target_multiplier": "3.0x",
                        "expected_holding_time": "13:15 - 15:15 IST",
                    }
            data["hero_zero_analysis"] = hz
            archive_summary = _update_signal_and_setup_archive(
                db, symbol, data, live_signal, full_chain, now_ist
            )
            if archive_summary:
                data["signal_archive_stats"] = archive_summary

            notification = _trade_notification_payload(
                symbol, data["deep_analysis"], live_signal
            )
            data["spot_history"] = list(_chart_history[symbol])
            data["fetched_at"] = now_ist.strftime("%Y-%m-%d %H:%M:%S")
            chain_source = "Angel One BSE option chain" if symbol == "SENSEX" else "NSE/Angel One option chain"
            source = (
                "Angel One live quote"
                if feed.get("connected") and (feed.get("tick_age") or 0) <= 30
                else chain_source
            )
            data["market_status_str"] = (
                f"OPEN | {CONFIG.get('refresh_minutes', 3)} MIN ANALYSIS | {source} | "
                f"{data['fetched_at']}"
            )
            data["oi_trend_reading"] = _get_oi_trend_reading(symbol)

            if not sync_to_firestore("option_sentiment", symbol, json_safe(data)):
                log.error("Sentiment data for %s was not published to Firestore.", symbol)
                return False
            if db is not None:
                _notify_trade_active(db, symbol, notification)
            log.info(f"V62.2 PUSH: {symbol} Pattern: {structure.get('chart_pattern')}")
            return True
        log.error("No option chain data was available for %s", symbol)
        return False

    except Exception as e:
        log.error(f"Sync error for {symbol}: {e}")
        return False

def _update_signal_and_setup_archive(db, symbol, data, live_signal, full_chain, now_ist):
    """Persist triggered CE/PE trades and daily setup performance for real backtesting."""
    if db is None:
        return {}
    try:
        doc_ref = db.collection("option_backtest_archive").document("summary")
        snap = doc_ref.get(timeout=3)
        archive = (snap.to_dict() or {}) if snap.exists else {}
        trades = list(archive.get("trades") or [])
        today_str = now_ist.strftime("%Y-%m-%d")
        now_str = now_ist.strftime("%Y-%m-%d %H:%M:%S")
        expiry_str = str(data.get("chain_expiry") or "")

        # 1. Monitor existing OPEN trades for Target Hit / Stop Hit
        updated_trades = []
        for t in trades:
            if not isinstance(t, dict):
                continue
            if t.get("status") == "OPEN" and t.get("symbol") == symbol:
                strike = float(t.get("strike") or 0)
                side = t.get("option_type")
                tgt = float(t.get("target_premium") or 0)
                sl = float(t.get("stop_loss_premium") or 0)
                row = full_chain[(full_chain["strike"] - strike).abs() < 0.5] if not full_chain.empty else full_chain
                ltp = 0.0
                if not row.empty:
                    ltp = float(row.iloc[0]["call_ltp" if side == "CE" else "put_ltp"] or 0)
                if ltp > 0 and tgt > 0 and ltp >= tgt:
                    t["status"] = "TARGET_HIT"
                    t["exit_premium"] = round(ltp, 2)
                    t["resolved_at"] = now_str
                elif ltp > 0 and sl > 0 and ltp <= sl:
                    t["status"] = "STOP_HIT"
                    t["exit_premium"] = round(ltp, 2)
                    t["resolved_at"] = now_str
                elif t.get("date") and t.get("date") != today_str and expiry_str and t.get("expiry") != expiry_str:
                    t["status"] = "EXPIRED"
                    t["resolved_at"] = now_str
            updated_trades.append(t)

        # 2. Record new CE/PE trade if not duplicated within 15 minutes
        if live_signal and live_signal.get("action") in ("BUY CALL", "BUY PUT"):
            contract = str(live_signal.get("recommended_contract") or "")
            recent_dup = any(
                t.get("symbol") == symbol and t.get("contract") == contract and t.get("date") == today_str and t.get("status") == "OPEN"
                for t in updated_trades
            )
            if not recent_dup and contract:
                updated_trades.append({
                    "date": today_str,
                    "created_at": now_str,
                    "symbol": symbol,
                    "contract": contract,
                    "option_type": live_signal.get("option_type", ""),
                    "strike": float(live_signal.get("strike") or 0),
                    "entry_premium": float(live_signal.get("estimated_premium") or 0),
                    "target_premium": float(live_signal.get("target_premium") or 0),
                    "stop_loss_premium": float(live_signal.get("stop_loss_premium") or 0),
                    "expiry": expiry_str,
                    "status": "OPEN",
                    "exit_premium": 0.0,
                    "resolved_at": "",
                })
        updated_trades = updated_trades[-150:]

        # 3. Daily setup health monitoring
        daily_setups = dict(archive.get("daily_setups") or {})
        day_bucket = dict(daily_setups.get(today_str) or {})
        day_bucket[symbol] = {
            "spot": float(data.get("spot_price") or 0),
            "pcr_oi": float(data.get("pcr_oi") or 0),
            "signal": str(data.get("final_signal") or "Neutral"),
            "setup_status": str((data.get("deep_analysis") or {}).get("direction") or "WAIT"),
            "hero_zero": bool((data.get("hero_zero_analysis") or {}).get("is_hero_zero_candidate")),
            "updated_at": now_str,
        }
        daily_setups[today_str] = day_bucket
        # keep last 30 days
        for old_day in sorted(daily_setups.keys())[:-30]:
            daily_setups.pop(old_day, None)

        target_hits = sum(1 for t in updated_trades if t.get("status") == "TARGET_HIT")
        stop_hits = sum(1 for t in updated_trades if t.get("status") == "STOP_HIT")
        open_count = sum(1 for t in updated_trades if t.get("status") == "OPEN")
        summary = {
            "total_signals": len(updated_trades),
            "target_hits": target_hits,
            "stop_hits": stop_hits,
            "open_count": open_count,
            "win_rate_pct": round((target_hits * 100.0 / (target_hits + stop_hits)), 1) if (target_hits + stop_hits) > 0 else None,
        }
        doc_ref.set({
            "trades": updated_trades,
            "daily_setups": daily_setups,
            "summary": summary,
            "updated_at": now_str,
        }, merge=True)
        return summary
    except Exception as exc:
        log.debug("Signal archive update skipped for %s: %s", symbol, exc)
        return {}


def main_loop(run_once=False):
    SYMBOLS = OPTION_SYMBOLS
    if not firebase_admin._apps:
        cred = credentials.Certificate(os.path.join(ROOT, "..", "service-account.json"))
        firebase_admin.initialize_app(cred)
    db = firestore.client()
    load_initial_history(db, SYMBOLS)

    if run_once:
        status = market_status()
        if not status.get("is_open"):
            log.warning("Manual option refresh skipped: market is %s.", status.get("reason"))
            db.collection("option_scans").document("status").set({
                "status": f"Option refresh unavailable: {status.get('reason')}",
                "is_scanning": False,
                "progress": 0,
                "results": "Option data was not refreshed because the market is closed.",
            }, merge=True)
            raise RuntimeError(f"Market is not open ({status.get('reason')}); no option data was refreshed")
        _start_oi_trend_history_refresh()
        for symbol in SYMBOLS:
            start_live_feed(symbol)
        db.collection("option_scans").document("status").set({
            "status": "Option analysis started...",
            "is_scanning": True,
            "progress": 7,
            "start_time": datetime.now().strftime("%H:%M:%S"),
        }, merge=True)
        for index, symbol in enumerate(SYMBOLS):
            db.collection("option_scans").document("status").set({
                "status": f"Updating option analysis: {symbol}...",
                "is_scanning": True,
                "progress": 7 if index == 0 else 50,
            }, merge=True)
            if not build_full_analysis(symbol, db):
                raise RuntimeError(f"Option analysis failed for {symbol}; check the manual_option.log output")
        db.collection("option_scans").document("status").set({
            "status": "Option analysis complete",
            "is_scanning": False,
            "progress": 100,
            "last_scan_time": datetime.now().strftime("%d-%m-%Y %H:%M:%S"),
            "results": "Option analysis refreshed for " + ", ".join(SYMBOLS) + ".",
        }, merge=True)
        return

    feed_started = False
    while True:
        cycle_started = time.monotonic()
        try:
            status = market_status()
            if not status.get("is_open"):
                if status.get("reason") == "after market close":
                    log.info("Market closed; option analysis service stopped.")
                    break
                log.info("Market is not open (%s); waiting.", status.get("reason"))
                time.sleep(min(60, REFRESH_SECONDS))
                continue
            if not feed_started:
                _start_oi_trend_history_refresh()
                for symbol in SYMBOLS:
                    start_live_feed(symbol)
                feed_started = True
            for sym in SYMBOLS:
                build_full_analysis(sym, db)
                time.sleep(1)
        except Exception as e:
            log.error(f"Crash: {e}")
            time.sleep(5)
        elapsed = time.monotonic() - cycle_started
        time.sleep(max(1, REFRESH_SECONDS - elapsed))

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Sync option analysis to Firebase.")
    parser.add_argument("--once", action="store_true", help="Run one market-hours refresh and exit.")
    _runner_lock_handle = acquire_runner_lock()
    if _runner_lock_handle is None:
        log.warning("Another Option market runner already holds the process lock; exiting duplicate instance.")
        raise SystemExit(0)
    main_loop(run_once=parser.parse_args().once)
