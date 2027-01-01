from datetime import datetime, timezone, timedelta
from io import StringIO

import pandas as pd

from scanners.chartlink_scanner import run_chartlink_scanner
from stock_scanner import _scan_session_label, analyse_symbol, fetch_screener_symbols, load_all_stock_symbols, load_nifty500_symbols
from live_stock_scanner import analyze_candle_and_chart, analyze_stock, build_sectioned_report


HTML = """
<html><body>
<table>
  <tr><th>Symbol</th></tr>
  <tr><td>RELIANCE</td></tr>
  <tr><td>INFY</td></tr>
</table>
<div data-symbol="TCS"></div>
</body></html>
"""


def test_fetch_screener_symbols_parses_html(monkeypatch):
    class FakeResponse:
        text = HTML

        def raise_for_status(self):
            pass

    monkeypatch.setattr("requests.get", lambda *args, **kwargs: FakeResponse())

    symbols = fetch_screener_symbols("https://example.com")

    assert "RELIANCE.NS" in symbols
    assert "INFY.NS" in symbols
    assert "TCS.NS" in symbols


def test_run_chartlink_scanner_falls_back_to_html(monkeypatch):
    class FakePostResponse:
        def raise_for_status(self):
            raise RuntimeError("blocked")

    class FakeGetResponse:
        text = HTML

        def raise_for_status(self):
            pass

    monkeypatch.setattr("requests.post", lambda *args, **kwargs: FakePostResponse())
    monkeypatch.setattr("requests.get", lambda *args, **kwargs: FakeGetResponse())

    symbols = run_chartlink_scanner("https://chartink.com/screener/test", "fake clause")

    assert "RELIANCE.NS" in symbols
    assert "TCS.NS" in symbols


def test_analyze_candle_and_chart_handles_trending_prices():
    closes = list(range(100, 131))
    df = pd.DataFrame({
        "Open": [value - 0.5 for value in closes],
        "High": [value + 1 for value in closes],
        "Low": [value - 1 for value in closes],
        "Close": closes,
        "Volume": [1000] * len(closes),
    })

    reading, structure, candles = analyze_candle_and_chart(df)

    assert reading
    assert structure
    assert candles


def test_build_sectioned_report_groups_by_section_and_sector():
    report = build_sectioned_report({
        "intraday": [
            {"symbol": "TCS.NS", "sector": "IT", "recommendation": "TRADE TODAY"},
            {"symbol": "INFY.NS", "sector": "IT", "recommendation": "TRADE TODAY"},
        ],
        "swing": [
            {"symbol": "TATAMOTORS.NS", "sector": "AUTO", "recommendation": "SWING ENTRY"},
        ],
        "positional": [
            {"symbol": "SUNPHARMA.NS", "sector": "PHARMA", "recommendation": "POS HOLD"},
        ],
        "market_news": [{"headline": "Test news", "impact": "Positive"}],
    })

    assert "intraday" not in report["sections"]
    assert report["sections"]["swing"][0]["symbol"] == "TATAMOTORS.NS"
    assert report["stocks_by_sector"]["AUTO"][0]["symbol"] == "TATAMOTORS.NS"
    assert report["market_news"][0]["headline"] == "Test news"


def test_analyze_stock_retries_transient_empty_history(monkeypatch):
    dates = pd.date_range(end=pd.Timestamp.today().normalize(), periods=210, freq="D")
    close = pd.Series(range(100, 310), dtype=float)
    history = pd.DataFrame({
        "Open": close - 0.5,
        "High": close + 1,
        "Low": close - 1,
        "Close": close,
        "Volume": [10000] * len(close),
    }, index=dates)

    class FakeTicker:
        calls = 0

        def history(self, **kwargs):
            self.calls += 1
            return pd.DataFrame() if self.calls == 1 else history

    ticker = FakeTicker()
    monkeypatch.setattr("live_stock_scanner.yf.Ticker", lambda symbol: ticker)
    monkeypatch.setattr("live_stock_scanner.time.sleep", lambda seconds: None)

    result = analyze_stock("RELIANCE.NS")

    assert ticker.calls == 2
    assert result[4] is None


def test_stock_scanner_analyse_symbol_emits_bar_date_and_candles(monkeypatch):
    dates = pd.date_range(end="2026-12-31", periods=70, freq="D")
    closes = [100.0 + i * 0.6 for i in range(69)] + [144.0]
    opens = [v - 0.5 for v in closes[:-1]] + [141.5]
    highs = [v + 1.5 for v in closes[:-1]] + [144.5]
    lows = [v - 1.2 for v in closes[:-1]] + [141.0]
    history = pd.DataFrame({
        "Open": opens,
        "High": highs,
        "Low": lows,
        "Close": closes,
        "Volume": [150000] * 69 + [450000],
    }, index=dates)

    class FakeTicker:
        def history(self, **kwargs):
            return history

    monkeypatch.setattr("stock_scanner.yf.Ticker", lambda symbol: FakeTicker())

    row = analyse_symbol("RELIANCE.NS")

    assert row is not None
    assert row["bar_date"] == "2026-12-31"
    assert row["target_price"] == round(row["close"] * 1.025, 2)
    assert row["stop_loss"] == round(row["close"] * 0.93, 2)
    assert row["is_75_win_setup"] is True
    assert row["above_sma50"] is True
    assert row["ema20"] > 0
    assert len(row["candles"]) == 25

    ist = timezone(timedelta(hours=5, minutes=30))
    assert "3:15 PM" in _scan_session_label(datetime(2026, 12, 31, 15, 15, tzinfo=ist))
    assert "Evening" in _scan_session_label(datetime(2026, 12, 31, 16, 5, tzinfo=ist))


def test_stock_scanner_excludes_stocks_below_50_rupees(monkeypatch):
    dates = pd.date_range(end="2026-12-31", periods=70, freq="D")
    closes = [30.0 + i * 0.1 for i in range(70)]
    history = pd.DataFrame({
        "Open": [v - 0.2 for v in closes],
        "High": [v + 0.5 for v in closes],
        "Low": [v - 0.4 for v in closes],
        "Close": closes,
        "Volume": [50000] * 70,
    }, index=dates)

    class FakeTicker:
        def history(self, **kwargs):
            return history

    monkeypatch.setattr("stock_scanner.yf.Ticker", lambda symbol: FakeTicker())

    assert analyse_symbol("PENNY.NS") is None


def test_stock_scanner_detects_chartink_ema_pullback_breakout(monkeypatch):
    dates = pd.date_range(end="2026-12-31", periods=70, freq="D")
    # Uptrend above rising EMA50, peak > 3% above EMA20 around bar -5, shallow pullback between EMA50 and EMA20 at bar -2, then close above prior high today
    closes = [100.0 + i * 0.45 for i in range(60)]
    closes += [128.0, 130.0, 133.5, 136.0, 135.0, 132.0, 129.0, 127.0, 126.2, 131.5]
    highs = [c + 1.4 for c in closes]
    lows = [c - 1.2 for c in closes]
    highs[-5] = 142.0  # 2 days ago max(15, high) well above 1.03 * ema20
    highs[-2] = 128.5
    lows[-2] = 125.0   # 0.90*h1 <= l1 <= 0.99*h1, and l1 >= 0.97*ema50
    closes[-2] = 126.2  # >= ema50 and < ema20
    closes[-1] = 131.5  # >= h1 * 1.0005, l1 < 0.99*c0 and >= 0.90*c0
    history = pd.DataFrame({
        "Open": [c - 0.5 for c in closes],
        "High": highs,
        "Low": lows,
        "Close": closes,
        "Volume": [100000] * 70,
    }, index=dates)

    class FakeTicker:
        def history(self, **kwargs):
            return history

    monkeypatch.setattr("stock_scanner.yf.Ticker", lambda symbol: FakeTicker())

    row = analyse_symbol("RELIANCE.NS")

    assert row is not None
    assert row["pullback_breakout"] is True
    assert row["pattern"] == "EMA PULLBACK BTST"
    assert row["recommendation"] == "BTST BUY · SELL NEXT OPEN"


def test_load_nifty500_symbols_reads_asset_universe():
    symbols = load_nifty500_symbols()

    assert len(symbols) >= 400
    assert "RELIANCE.NS" in symbols
    assert "TATAMOTORS.NS" not in symbols


def test_load_all_stock_symbols_exceeds_2500():
    symbols = load_all_stock_symbols()

    assert len(symbols) >= 2500
    assert "RELIANCE.NS" in symbols


def test_stock_scanner_excludes_upper_circuit_locked_candles(monkeypatch):
    dates = pd.date_range(end="2026-12-31", periods=70, freq="D")
    closes = [100.0 + i * 0.4 for i in range(69)] + [142.0]
    highs = [c + 1.0 for c in closes[:-1]] + [142.0]
    lows = [c - 1.0 for c in closes[:-1]] + [140.0]
    history = pd.DataFrame({
        "Open": [c - 0.3 for c in closes[:-1]] + [141.0],
        "High": highs,
        "Low": lows,
        "Close": closes,
        "Volume": [100000] * 70,
    }, index=dates)

    class FakeTicker:
        def history(self, **kwargs):
            return history

    monkeypatch.setattr("stock_scanner.yf.Ticker", lambda symbol: FakeTicker())

    assert analyse_symbol("UCROCK.NS") is None
