from datetime import datetime, timezone, timedelta
from io import StringIO

import pandas as pd

from scanners.chartlink_scanner import run_chartlink_scanner
from stock_scanner import _scan_session_label, analyse_symbol, fetch_screener_symbols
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
    closes = [100.0 + i * 0.6 for i in range(70)]
    history = pd.DataFrame({
        "Open": [v - 0.5 for v in closes],
        "High": [v + 1.5 for v in closes],
        "Low": [v - 1.2 for v in closes],
        "Close": closes,
        "Volume": [15000] * 69 + [45000],
    }, index=dates)

    class FakeTicker:
        def history(self, **kwargs):
            return history

    monkeypatch.setattr("stock_scanner.yf.Ticker", lambda symbol: FakeTicker())

    row = analyse_symbol("RELIANCE.NS")

    assert row is not None
    assert row["bar_date"] == "2026-12-31"
    assert row["target_price"] > row["close"]
    assert row["stop_loss"] < row["close"]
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
