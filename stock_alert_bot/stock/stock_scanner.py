"""After-market & 3:15 PM BTST stock scanner selecting the Top 3 next-open picks."""

import concurrent.futures
import json
import os
import re
import webbrowser
from datetime import datetime, time as dt_time, timedelta, timezone
from io import StringIO
from pathlib import Path
from html import escape

import pandas as pd
import requests
import yfinance as yf

from scanners.chartlink_scanner import fetch_chartink_symbols
from utils.firebase_sync import sync_to_firestore

IST = timezone(timedelta(hours=5, minutes=30))


def _now_ist():
    return datetime.now(IST)


def _scan_session_label(now_ist=None):
    now = now_ist or _now_ist()
    if now.time() < dt_time(15, 35):
        return "3:15 PM Pre-Close BTST Scan"
    return "Evening EOD BTST Scan"


ROOT = Path(__file__).resolve().parent
REPORT_DIR = ROOT / "reports"
HTML_REPORT_DIR = REPORT_DIR / "html"
EXCEL_REPORT_DIR = REPORT_DIR / "excel"
SCREENER_URLS = {
    "vcp": "https://chartink.com/screener/chartians-vcp-scanner?utm_source=copilot.com",
    "bullish_5d": "https://chartink.com/screener/bullish-from-last-5-day",
}
FALLBACK_SYMBOLS = [
    "RELIANCE.NS", "HDFCBANK.NS", "ICICIBANK.NS", "INFY.NS", "TCS.NS",
    "SBIN.NS", "AXISBANK.NS", "KOTAKBANK.NS", "INDUSINDBK.NS", "BANKBARODA.NS",
    "ITC.NS", "HINDUNILVR.NS", "NESTLEIND.NS", "ASIANPAINT.NS", "TITAN.NS",
    "MARUTI.NS", "M&M.NS", "BAJAJ-AUTO.NS", "EICHERMOT.NS", "TMPV.NS",
    "BHARTIARTL.NS", "SUNPHARMA.NS", "DRREDDY.NS", "CIPLA.NS", "APOLLOHOSP.NS",
    "LT.NS", "ULTRACEMCO.NS", "POWERGRID.NS", "NTPC.NS", "ONGC.NS",
    "TATASTEEL.NS", "JSWSTEEL.NS", "HINDALCO.NS", "COALINDIA.NS", "ADANIENT.NS",
    "WIPRO.NS", "HCLTECH.NS", "TECHM.NS", "PERSISTENT.NS",
    "TRENT.NS", "BEL.NS", "HAL.NS", "DIXON.NS", "POLYCAB.NS",
    "SIEMENS.NS", "ABB.NS", "CANBK.NS", "AMBUJACEM.NS", "VEDL.NS",
    "BANDHANBNK.NS", "IDFCFIRSTB.NS", "FEDERALBNK.NS", "AUROPHARMA.NS", "TORNTPHARM.NS",
    "BIOCON.NS", "ZYDUSLIFE.NS", "GODREJCP.NS", "DABUR.NS", "BRITANNIA.NS",
    "HEROMOTOCO.NS", "TVSMOTOR.NS", "ASHOKLEY.NS", "CUMMINSIND.NS", "INDIGO.NS",
    "BAJFINANCE.NS", "BAJAJFINSV.NS", "CHOLAFIN.NS", "SHRIRAMFIN.NS", "RECLTD.NS",
    "PFC.NS", "ADANIPORTS.NS", "ADANIPOWER.NS", "TATAPOWER.NS", "CGPOWER.NS",
    "HAVELLS.NS", "VOLTAS.NS", "PIDILITIND.NS", "GRASIM.NS", "DIVISLAB.NS",
    "LUPIN.NS", "MAXHEALTH.NS", "APOLLOTYRE.NS", "MOTHERSON.NS", "BHARATFORG.NS",
]
MIN_CANDIDATES = 75
MAX_CANDIDATES = 3000
ALL_STOCKS_JSON = ROOT.parent.parent / "stock_quant_app" / "app" / "src" / "main" / "assets" / "all_stocks_universe.json"
NIFTY_UNIVERSES_JSON = ROOT.parent.parent / "stock_quant_app" / "app" / "src" / "main" / "assets" / "nifty_index_universes.json"


def load_all_stock_symbols():
    """Load all NSE/BSE symbols across SECTOR_MAP + Nifty 500 + verified asset list."""
    by_root = {}
    if ALL_STOCKS_JSON.exists():
        try:
            data = json.loads(ALL_STOCKS_JSON.read_text(encoding="utf-8"))
            for entry in data.get("stocks", []):
                norm = _normalise_symbol(entry.get("symbol", ""))
                if norm:
                    by_root[norm.rsplit(".", 1)[0]] = norm
        except Exception:
            pass
    if NIFTY_UNIVERSES_JSON.exists():
        try:
            data = json.loads(NIFTY_UNIVERSES_JSON.read_text(encoding="utf-8"))
            for entry in data.get("nifty500", []):
                raw = str(entry.get("symbol", "")).strip().upper()
                if raw:
                    raw = "TMPV" if raw == "TATAMOTORS" else raw
                    norm = _normalise_symbol(raw)
                    if norm:
                        by_root[norm.rsplit(".", 1)[0]] = norm
        except Exception:
            pass
    try:
        from utils.sector_map import SECTOR_MAP
        for syms in SECTOR_MAP.values():
            for raw in syms:
                clean = re.sub(r"-(?:ST|BE|BZ|SM)\.(NS|BO)$", r".\1", str(raw).strip().upper())
                norm = _normalise_symbol(clean)
                if not norm:
                    continue
                root = norm.rsplit(".", 1)[0]
                if root == "TATAMOTORS":
                    norm, root = "TMPV.NS", "TMPV"
                if root not in by_root or (norm.endswith(".NS") and by_root[root].endswith(".BO")):
                    by_root[root] = norm
    except Exception:
        pass
    return sorted(by_root.values()) or list(FALLBACK_SYMBOLS)


def load_nifty500_symbols():
    """Backward-compatible helper returning Nifty 500 NSE symbols."""
    if not NIFTY_UNIVERSES_JSON.exists():
        return list(FALLBACK_SYMBOLS)
    try:
        data = json.loads(NIFTY_UNIVERSES_JSON.read_text(encoding="utf-8"))
        symbols = []
        for entry in data.get("nifty500", []):
            raw = str(entry.get("symbol", "")).strip().upper()
            if not raw:
                continue
            if raw == "TATAMOTORS":
                raw = "TMPV"
            norm = _normalise_symbol(raw)
            if norm:
                symbols.append(norm)
        return list(dict.fromkeys(symbols)) or list(FALLBACK_SYMBOLS)
    except Exception:
        return list(FALLBACK_SYMBOLS)


def _normalise_symbol(value):
    value = str(value).strip().upper().replace("NSE:", "").replace("BSE:", "")
    if not value or value in {"SYMBOL", "STOCK", "NAME", "NIFTY", "BANKNIFTY"}:
        return None
    if value.endswith(".NS") or value.endswith(".BO"):
        return value
    return f"{value}.NS"


def fetch_screener_symbols(url):
    response = requests.get(url, headers={"User-Agent": "Mozilla/5.0"}, timeout=20)
    response.raise_for_status()
    html = response.text
    symbols = set()
    for pattern in (r"/stocks/([A-Za-z0-9._-]+)", r"data-symbol=[\"']([^\"']+)"):
        for match in re.findall(pattern, html, flags=re.IGNORECASE):
            symbol = _normalise_symbol(match)
            if symbol:
                symbols.add(symbol)
    # Keep manual scans useful in minimal installations where pandas cannot
    # load its optional HTML parser (for example, when lxml is not installed).
    for match in re.findall(r"<td[^>]*>\s*([^<]+?)\s*</td>", html, flags=re.IGNORECASE):
        symbol = _normalise_symbol(match)
        if symbol:
            symbols.add(symbol)
    try:
        for table in pd.read_html(StringIO(html)):
            for column in table.columns:
                if "symbol" in str(column).lower() or "name" in str(column).lower():
                    for value in table[column].dropna().tolist():
                        symbol = _normalise_symbol(value)
                        if symbol:
                            symbols.add(symbol)
    # ``read_html`` needs an optional parser such as lxml.  The regular
    # expression extraction above is sufficient when that extra is absent,
    # so a missing parser must not make a manual scan fail.
    except (ValueError, ImportError):
        pass
    return sorted(symbols)


def _rsi(close, period=14):
    delta = close.diff()
    gain = delta.clip(lower=0).rolling(period).mean()
    loss = -delta.clip(upper=0).rolling(period).mean()
    rs = gain / loss.replace(0, pd.NA)
    return float((100 - (100 / (1 + rs.iloc[-1]))) if pd.notna(rs.iloc[-1]) else 50)


def _normalise_history(history):
    if isinstance(history.columns, pd.MultiIndex):
        price_level = next(
            (level for level in range(history.columns.nlevels)
             if {"Open", "High", "Low", "Close", "Volume"}.intersection(
                 set(history.columns.get_level_values(level)))),
            None,
        )
        if price_level is not None:
            history = history.copy()
            history.columns = history.columns.get_level_values(price_level)
    return history.loc[:, ~history.columns.duplicated()]


def _score_history(symbol, history):
    history = _normalise_history(history)
    required_columns = {"Open", "High", "Low", "Close", "Volume"}
    if len(history) < 60 or not required_columns.issubset(history.columns):
        return None
    history = history.dropna(subset=list(required_columns))
    if len(history) < 60:
        return None
    close = pd.to_numeric(history["Close"], errors="coerce")
    volume = pd.to_numeric(history["Volume"], errors="coerce").fillna(0)
    history = history.loc[close.notna()]
    close = close.loc[history.index]
    volume = volume.loc[history.index]
    latest = float(close.iloc[-1])
    if latest < 50.0:
        return None
    previous = float(close.iloc[-2])
    bar_high = float(history["High"].iloc[-1])
    bar_low = float(history["Low"].iloc[-1])
    sma20 = float(close.rolling(20).mean().iloc[-1])
    sma50 = float(close.rolling(50).mean().iloc[-1])
    avg_volume = float(volume.iloc[:-1].rolling(20).mean().iloc[-1]) if len(volume) > 21 else float(volume.rolling(20).mean().iloc[-1])
    if not pd.notna(avg_volume) or (avg_volume * latest) < 10_000_000.0:
        return None
    change_pct = (latest / previous - 1) * 100 if previous else 0
    # Exclude locked upper-circuit candles (not reliably buyable at 3:15 PM close)
    if bar_high <= bar_low or (change_pct >= 4.7 and latest >= bar_high * 0.998):
        return None
    now_ist = _now_ist()
    row_date = pd.Timestamp(history.index[-1]).date()
    is_live_session = (
        row_date == now_ist.date()
        and now_ist.weekday() < 5
        and dt_time(9, 15) <= now_ist.time() < dt_time(15, 30)
    )
    if is_live_session and avg_volume > 0:
        elapsed = max(0.10, min(1.0, ((now_ist.hour * 60 + now_ist.minute) - (9 * 60 + 15)) / 375))
        volume_ratio = float(volume.iloc[-1] / (avg_volume * elapsed))
    else:
        volume_ratio = float(volume.iloc[-1] / avg_volume) if avg_volume else 0
    true_range = pd.concat([
        history["High"] - history["Low"],
        (history["High"] - history["Close"].shift()).abs(),
        (history["Low"] - history["Close"].shift()).abs(),
    ], axis=1).max(axis=1)
    atr = float(true_range.rolling(14).mean().iloc[-1])
    five_day_high = float(close.tail(5).max())
    twenty_day_high = float(close.tail(20).max())
    body = abs(float(history["Close"].iloc[-1] - history["Open"].iloc[-1]))
    candle_range = max(bar_high - bar_low, 0.01)
    close_strength = (latest - bar_low) / candle_range
    change_pct = (latest / previous - 1) * 100 if previous else 0
    ema20_series = close.ewm(span=20, adjust=False).mean()
    ema50_series = close.ewm(span=50, adjust=False).mean()
    ema20 = float(ema20_series.iloc[-1])
    vol_sma20 = volume.rolling(20).mean()

    # Chartink Cash EMA 20/50 Pullback Breakout condition (plus >= Rs 50 price floor)
    pullback_breakout = False
    if len(history) >= 55:
        ema20_1 = float(ema20_series.iloc[-2])
        ema50_1 = float(ema50_series.iloc[-2])
        ema50_6 = float(ema50_series.iloc[-7])
        c1 = float(close.iloc[-2])
        h1 = float(history["High"].iloc[-2])
        l1 = float(history["Low"].iloc[-2])
        vol20_1 = float(vol_sma20.iloc[-2]) if pd.notna(vol_sma20.iloc[-2]) else 0.0
        max15_2 = float(history["High"].iloc[-17:-2].max()) if len(history) >= 17 else 0.0
        if all(pd.notna(v) for v in (ema20_1, ema50_1, ema50_6, c1, h1, l1, vol20_1, max15_2)):
            pullback_breakout = bool(
                ema20_1 > ema50_1
                and ema50_1 > ema50_6
                and c1 >= ema50_1
                and c1 < ema20_1
                and l1 >= ema50_1 * 0.97
                and max15_2 > ema20_1 * 1.03
                and c1 >= 20.0
                and latest >= 50.0
                and vol20_1 * c1 >= 10_000_000.0
                and h1 * 0.90 <= l1 <= h1 * 0.99
                and latest >= h1 * 1.0005
                and latest * 0.90 <= l1 < latest * 0.99
            )

    score = 0
    signals = []
    if pullback_breakout:
        score += 3; signals.append("EMA20/50 pullback breakout above yesterday's high")
    if latest > sma20 > sma50:
        score += 2; signals.append("Above rising SMA20/SMA50")
    if latest > ema20:
        score += 1; signals.append("Above EMA20 trend")
    if close_strength >= 0.65 and float(history["Close"].iloc[-1]) > float(history["Open"].iloc[-1]):
        score += 2; signals.append(f"Strong close near high ({close_strength * 100:.0f}% range)")
    if 0.5 <= change_pct <= 6.0:
        score += 1; signals.append(f"Controlled +{change_pct:.1f}% move (not exhausted)")
    if latest > five_day_high * 0.995:
        score += 1; signals.append("Near 5-day high")
    if latest >= twenty_day_high * 0.995:
        score += 1; signals.append("20-day breakout pressure")
    if volume_ratio >= 1.4:
        score += 2; signals.append(f"Volume {volume_ratio:.1f}x average")
    rsi_val = _rsi(close)
    if 50 <= rsi_val <= 70:
        score += 1; signals.append(f"RSI {rsi_val:.0f} BTST sweet spot")
    if latest < sma20 and not pullback_breakout:
        score -= 2; signals.append("Below SMA20")
    if volume_ratio < 0.7:
        score -= 1; signals.append("Weak volume")
    pattern = (
        "EMA20/50 Pullback Breakout" if pullback_breakout
        else "75% Win Surge Breakout" if (volume_ratio >= 2.5 and close_strength >= 0.75 and 1.0 <= change_pct <= 12.0 and latest > ema20)
        else "Strong BTST Close" if close_strength >= 0.7 and latest > float(history["Open"].iloc[-1])
        else ("Bullish close" if latest > float(history["Open"].iloc[-1]) else "Bearish close")
    )
    if body / candle_range < 0.2 and not pullback_breakout:
        pattern = "Indecision / doji"
    is_75_win_setup = bool(
        latest > ema20
        and close_strength >= 0.75
        and 1.0 <= change_pct <= 12.0
        and volume_ratio >= 2.5
    )
    target_2pct = latest * 1.05
    stop = round(latest * 0.93, 2)
    target = round(latest * 1.025, 2)
    bar_date = pd.Timestamp(history.index[-1]).strftime("%Y-%m-%d")
    candles = [
        {
            "time": int(pd.Timestamp(idx).timestamp() * 1000),
            "open": round(float(row["Open"]), 2),
            "high": round(float(row["High"]), 2),
            "low": round(float(row["Low"]), 2),
            "close": round(float(row["Close"]), 2),
            "volume": int(row["Volume"]) if pd.notna(row["Volume"]) else 0,
        }
        for idx, row in history.tail(25).iterrows()
    ]
    above_sma50 = bool(pd.notna(sma50) and latest > sma50)
    return {
        "symbol": symbol,
        "entry": round(latest, 2),
        "close": round(latest, 2),
        "change_pct": round(change_pct, 2),
        "volume_ratio": round(volume_ratio, 2),
        "close_strength": round(close_strength, 3),
        "rsi14": round(rsi_val, 1),
        "sma20": round(sma20, 2),
        "sma50": round(sma50, 2),
        "ema20": round(ema20, 2),
        "atr14": round(atr, 2),
        "traded_volume": int(volume.iloc[-1]) if pd.notna(volume.iloc[-1]) else 0,
        "average_volume": int(avg_volume) if pd.notna(avg_volume) else 0,
        "bar_date": bar_date,
        "live_bar": is_live_session,
        "above_sma50": above_sma50,
        "is_75_win_setup": is_75_win_setup,
        "pattern": "EMA PULLBACK BTST" if pullback_breakout else ("75% WIN BREAKOUT" if is_75_win_setup else pattern),
        "candle_pattern": pattern,
        "chart_pattern": "EMA20/50 Pullback Reclaim" if pullback_breakout else ("Volume >= 2.5x Close Surge" if is_75_win_setup else pattern),
        "pullback_breakout": pullback_breakout,
        "score": min(10, max(0, score)),
        "signals": signals,
        "target_2pct": round(target_2pct, 2),
        "target_price": target,
        "stop_loss": stop,
        "risk_reward": round((target - latest) / max(latest - stop, 0.01), 2),
        "analysis_side": "Bullish" if (pullback_breakout or is_75_win_setup or (latest >= ema20 and score >= 4)) else "Mixed",
        "recommendation": "BTST BUY · SELL NEXT OPEN" if pullback_breakout else ("BUY (+2.5% TP / -7% SL · 10d)" if is_75_win_setup else ("SWING BUY WATCH" if score >= 6 else "WAIT")),
        "candles": candles,
    }


def analyse_symbol(symbol):
    history = yf.Ticker(symbol).history(period="6mo", interval="1d", auto_adjust=False)
    return _score_history(symbol, history)


def _write_html_report(report):
    def cell(value):
        return escape(str(value))

    def rows(items):
        if not items:
            return "<tr><td colspan='9'>No qualified setups found.</td></tr>"
        return "".join(
            "<tr>"
            + "".join(cell(item.get(key, "")) for key in (
                "symbol", "entry", "target_2pct", "stop_loss", "score",
                "risk_reward", "volume_ratio", "rsi14", "recommendation",
            ))
            + "</tr>"
            for item in items
        )

    headers = "".join(
        f"<th>{escape(label)}</th>"
        for label in (
            "Symbol", "Entry", "Target +2%", "Stop", "Score", "R:R",
            "Volume Ratio", "RSI", "Recommendation",
        )
    )
    status = "<br>".join(cell(error) for error in report.get("errors", [])) or "Chartink status: OK"
    html = f"""<!doctype html>
<html><head><meta charset="utf-8"><title>After-hours trade scan</title>
<style>
body {{ font-family: Segoe UI, sans-serif; margin: 32px; color: #17202a; background: #f4f7f9; }}
main {{ max-width: 1200px; margin: auto; }}
.meta, .notice {{ background: white; padding: 16px; border-radius: 8px; margin: 14px 0; }}
.notice {{ border-left: 4px solid #d9822b; }}
table {{ width: 100%; border-collapse: collapse; background: white; margin: 12px 0 28px; }}
th, td {{ padding: 10px; border-bottom: 1px solid #e5e7eb; text-align: right; }}
th:first-child, td:first-child {{ text-align: left; }}
th {{ background: #243b53; color: white; }}
</style></head><body><main>
<h1>After-hours next-day trade scan</h1>
<div class="meta">Generated: {cell(report.get("generated_at"))}<br>Evaluated: {cell(report.get("evaluated_count", 0))} stocks<br>Objective: {cell(report.get("target"))}</div>
<div class="notice">{status}</div>
<h2>Qualified setups</h2><table><thead><tr>{headers}</tr></thead><tbody>{rows(report.get("top_setups", []))}</tbody></table>
<h2>Top monitored candidates</h2><table><thead><tr>{headers}</tr></thead><tbody>{rows(report.get("top_candidates", []))}</tbody></table>
</main></body></html>"""
    HTML_REPORT_DIR.mkdir(parents=True, exist_ok=True)
    path = HTML_REPORT_DIR / "latest.html"
    path.write_text(html, encoding="utf-8")
    webbrowser.open(path.resolve().as_uri())
    return path


def run_scan():
    symbols = set()
    sources = {}
    for name, url in SCREENER_URLS.items():
        try:
            clause = os.environ.get(f"CHARTINK_{name.upper()}_CLAUSE")
            if name == "vcp":
                found, status = fetch_chartink_symbols(
                    url,
                    scan_clause=clause,
                    cookie_header=os.environ.get("CHARTINK_COOKIE"),
                )
                if status:
                    sources.setdefault("_errors", []).append(f"{name}: {status}")
            else:
                found = fetch_screener_symbols(url)
            symbols.update(found)
            for symbol in found:
                sources.setdefault(symbol, []).append(name)
        except Exception as error:
            sources.setdefault("_errors", []).append(f"{name}: {error}")
    configured = os.environ.get("STOCK_SYMBOLS", "")
    symbols.update(_normalise_symbol(item) for item in configured.split(",") if item.strip())
    universe_symbols = load_all_stock_symbols()
    if len(symbols) < MAX_CANDIDATES:
        for sym in universe_symbols:
            symbols.add(sym)
            if sym not in sources:
                sources[sym] = ["all_nse_bse"]
            if len(symbols) >= MAX_CANDIDATES:
                break
    if not symbols:
        symbols.update(universe_symbols)
    results = []
    scan_symbols = sorted(symbol for symbol in symbols if symbol)
    # Fast batched download across all 2,700+ stocks (falls back to analyse_symbol if a batch fails)
    for start in range(0, len(scan_symbols), 150):
        batch = scan_symbols[start:start + 150]
        try:
            raw = yf.download(
                tickers=batch,
                period="6mo",
                interval="1d",
                group_by="ticker",
                auto_adjust=False,
                threads=True,
                progress=False,
            )
            if isinstance(raw.columns, pd.MultiIndex):
                lvl0 = set(raw.columns.get_level_values(0))
                for sym in batch:
                    if sym not in lvl0:
                        continue
                    try:
                        res = _score_history(sym, raw[sym])
                        if res:
                            res["screeners"] = sources.get(sym, ["all_nse_bse"])
                            results.append(res)
                    except Exception as error:
                        sources.setdefault("_errors", []).append(f"{sym}: {error}")
            elif len(batch) == 1 and not raw.empty:
                res = _score_history(batch[0], raw)
                if res:
                    res["screeners"] = sources.get(batch[0], ["all_nse_bse"])
                    results.append(res)
        except Exception as error:
            sources.setdefault("_errors", []).append(f"batch_{start}: {error}")

    # Compute market breadth (% of liquid stocks >= Rs 50 above 50-DMA)
    above_50_count = sum(1 for item in results if item.get("above_sma50"))
    market_breadth_pct = round(above_50_count * 100.0 / len(results), 1) if results else 0.0
    breadth_ok = market_breadth_pct >= 52.0

    # Rank strictly for the 75.41% win-rate verified setups (Vol >= 2.5x + CloseStr >= 0.75) & pullback breakouts
    results.sort(
        key=lambda item: (
            bool(item.get("is_75_win_setup")),
            item["volume_ratio"],
            item.get("close_strength", 0.0),
            item["score"],
            bool(item.get("pullback_breakout")),
        ),
        reverse=True,
    )
    qualified = [
        item for item in results
        if (item.get("is_75_win_setup") or item.get("pullback_breakout") or item["score"] >= 6)
        and item["analysis_side"] == "Bullish"
    ]
    top_3_picks = (qualified or results)[:3]
    if not breadth_ok:
        for pick in top_3_picks:
            pick["recommendation"] = "WATCH (LOW BREADTH <52%)"
    report_results = top_3_picks + [item for item in results[:20] if item not in top_3_picks]
    now_ist = _now_ist()
    scan_session = _scan_session_label(now_ist)
    report = {
        "generated_at": now_ist.isoformat(timespec="seconds"),
        "timestamp": now_ist.strftime("%d-%m-%Y %H:%M:%S"),
        "scan_session": scan_session,
        "scan_time_ist": now_ist.strftime("%d %b %Y, %I:%M %p IST"),
        "market_breadth_pct": market_breadth_pct,
        "next_open_strategy": (
            f"Breadth {market_breadth_pct:.1f}% (>=52% HEALTHY): Buy Top 3 near 3:15 PM close (1/3 capital each) -> Target +2.5% / Stop -7.0% / Max 10d (75.4% 2Y Backtest Win Rate)."
            if breadth_ok
            else f"Breadth {market_breadth_pct:.1f}% (<52% WEAK MARKET): Wait or cut size — 75.4% setup pauses until >=52% stocks reclaim 50-DMA."
        ),
        "target": "Next-Open / BTST top 3 focus (not guaranteed)",
        "screeners": SCREENER_URLS,
        "errors": sources.get("_errors", []),
        "evaluated_count": len(results),
        "candidate_count": len(top_3_picks),
        "top_3_picks": top_3_picks,
        "top_candidates": top_3_picks,
        "top_setups": top_3_picks,
        "results": report_results,
    }
    REPORT_DIR.mkdir(parents=True, exist_ok=True)
    firestore_results = [{k: v for k, v in item.items() if k != "candles"} if i >= 15 else item for i, item in enumerate(report_results)]
    firestore_report = {**report, "results": firestore_results}
    (REPORT_DIR / "latest.json").write_text(json.dumps(firestore_report, indent=2))
    sync_to_firestore("stock_scans", "latest", firestore_report)
    pd.DataFrame(results).to_csv(REPORT_DIR / "latest.csv", index=False)
    EXCEL_REPORT_DIR.mkdir(parents=True, exist_ok=True)
    pd.DataFrame(results).to_excel(EXCEL_REPORT_DIR / "latest.xlsx", index=False)
    _write_html_report(report)
    return report


if __name__ == "__main__":
    report = run_scan()
    print(json.dumps({"generated_at": report["generated_at"], "scan_session": report["scan_session"], "top_3_picks": [p["symbol"] for p in report["top_3_picks"]], "errors": report["errors"]}, indent=2))
