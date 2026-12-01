import os
import sys

# Ensure project root on path so step modules import correctly
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from step1_fetch import _option_chain_endpoints, get_option_chain
from step1_fetch_dhan import _token_is_expired
from step2_parse import load_mock_nse_response, parse_option_chain
from step3_pcr import calculate_pcr
from step6_buildup import analyze_buildup
from step7_dashboard import build_dashboard
from stock_alert.price_action import analyze_price_action, analyze_price_action_or_unavailable
from stock_alert.greeks import analyze_chain_greeks, black_scholes_greeks
from stock_alert.storage import save_option_chain_snapshot, save_daily_trend_change
from stock_alert.strategy import backtest, build_signals
from scripts.web_dashboard import analyze_flow, _market_trend, _single_direction_summary
from scripts.generate_mobile_qr import dashboard_url
from stock_alert.market_hours import market_status
from src.trend_detector import analyze_price_structure
import oi_trend
from stock_alert.supervisor import (
    ClusterDossier,
    DataQuality,
    DecisionStatus,
    MasterSupervisor,
    PillarResult,
    SupervisorInput,
)


def quality(**changes):
    values = {
        "quote_fresh": True,
        "chain_fresh": True,
        "volume_available": True,
        "quote_age_ms": 1_000,
        "chain_age_ms": 2_000,
    }
    values.update(changes)
    return DataQuality(**values)


def supervisor_request(**changes):
    values = {
        "signal_id": "test-1",
        "symbol": "NIFTY",
        "candidate_direction": "BULLISH",
        "options": ClusterDossier("OPTIONS", "BULLISH", 80),
        "futures": ClusterDossier("FUTURES", "BULLISH", 75),
        "quality": quality(),
        "macro_trend": "BULLISH",
        "micro_trend": "BULLISH",
        "pillars": (
            PillarResult("volume", True, "20-period z-score 1.8"),
            PillarResult("support/resistance retest", True, "level rejected twice"),
            PillarResult("multi-timeframe alignment", True, "5m/15m/1h bullish"),
        ),
    }
    values.update(changes)
    return SupervisorInput(**values)


def test_master_supervisor_approves_only_when_all_guardrails_clear():
    decision = MasterSupervisor().evaluate(supervisor_request())

    assert decision.status == DecisionStatus.APPROVE
    assert decision.final_direction == "BULLISH"
    assert any(reason.startswith("APPROVE") for reason in decision.reasons)


def test_master_supervisor_rejects_stale_data():
    stale = quality(quote_fresh=False, quote_age_ms=300_000)
    decision = MasterSupervisor().evaluate(supervisor_request(quality=stale))

    assert decision.status == DecisionStatus.REJECT
    assert decision.final_direction == "NEUTRAL"
    assert any("stale" in reason.lower() for reason in decision.reasons)


def test_master_supervisor_trend_alignment_lock_blocks_bullish_in_bearish_trend():
    decision = MasterSupervisor().evaluate(
        supervisor_request(macro_trend="BEARISH")
    )

    assert decision.status == DecisionStatus.REJECT
    assert any("trend alignment lock" in reason.lower() for reason in decision.reasons)


def test_master_supervisor_flags_but_reject_does_not_approve_contradictory_clusters():
    decision = MasterSupervisor().evaluate(
        supervisor_request(
            futures=ClusterDossier("FUTURES", "BEARISH", 72)
        )
    )

    assert decision.status == DecisionStatus.FLAG
    assert decision.final_direction == "NEUTRAL"


def test_master_supervisor_rejects_failed_or_unavailable_pillars():
    missing = supervisor_request(
        pillars=(
            PillarResult("volume", False, "N/A", "volume feed unavailable"),
            PillarResult("support/resistance retest", True, "level rejected"),
            PillarResult("multi-timeframe alignment", True, "all aligned"),
        )
    )

    decision = MasterSupervisor().evaluate(missing)

    assert decision.status == DecisionStatus.REJECT
    assert any("unavailable" in reason for reason in decision.reasons)


def main():
    raw = load_mock_nse_response()
    df, spot = parse_option_chain(raw)

    assert df.shape[0] == 5, "Expected 5 strikes in mock data"
    assert isinstance(spot, (int, float)), "Spot must be numeric"

    res = calculate_pcr(df)
    assert "pcr_oi" in res, "PCR result must include pcr_oi"
    print("All pipeline smoke tests passed")


def test_generated_chain_reaches_dashboard(tmp_path):
    from step1_fetch_dhan import generate_mock_option_chain

    raw = generate_mock_option_chain("^NSEI", out_path=str(tmp_path / "mock_chain.json"))
    df, spot = parse_option_chain(raw, expiry=raw["expiry"])
    dashboard = build_dashboard(df, df, spot)

    assert len(df) == 21
    assert dashboard["spot_price"] == spot


def test_parser_filters_expiry_and_buildup_handles_no_overlap():
    raw = {
        "records": {
            "underlyingValue": 100,
            "data": [
                {"expiryDate": "2026-09-01", "strikePrice": 100, "CE": {}, "PE": {}},
                {"expiryDate": "2026-09-08", "strikePrice": 100, "CE": {}, "PE": {}},
            ],
        }
    }
    df, _ = parse_option_chain(raw, expiry="2026-09-01")
    assert len(df) == 1
    assert df.iloc[0]["expiry"] == "2026-09-01"

    empty_result, summary = analyze_buildup(df, df.assign(strike=200))
    assert empty_result.empty
    assert summary["overall_read"] == "Mixed / Neutral"


def test_option_chain_fetch_selects_equity_or_index_nse_endpoints():
    equity_v3, equity_fallback = _option_chain_endpoints("RELIANCE", "27-Nov-2026")
    index_v3, index_fallback = _option_chain_endpoints("NIFTY", "27-Nov-2026")

    assert equity_v3[0].endswith("option-chain-v3")
    assert equity_v3[1] == {
        "type": "Equity",
        "symbol": "RELIANCE",
        "expiry": "27-Nov-2026",
    }
    assert equity_fallback[0].endswith("option-chain-equities")
    assert index_v3[1]["type"] == "Indices"
    assert index_fallback[0].endswith("option-chain-indices")


def test_price_action_metrics(monkeypatch):
    import pandas as pd

    class FakeTicker:
        def history(self, **kwargs):
            return pd.DataFrame({"Close": [100, 102, 104, 103, 105]})

    monkeypatch.setattr("stock_alert.price_action.yf.Ticker", lambda symbol: FakeTicker())
    result = analyze_price_action("NIFTY", period="1mo")

    assert result["close"] == 105.0
    assert result["change_pct"] == round((105 / 103 - 1) * 100, 2)
    assert result["reading"] == "Bullish price action"


def test_equity_price_action_uses_nse_yahoo_ticker(monkeypatch):
    import pandas as pd

    requested_symbols = []

    class FakeTicker:
        def __init__(self, symbol):
            requested_symbols.append(symbol)

        def history(self, **kwargs):
            return pd.DataFrame({"Close": [100, 102]})

    monkeypatch.setattr("stock_alert.price_action.yf.Ticker", FakeTicker)
    result = analyze_price_action("RELIANCE")

    assert requested_symbols == ["RELIANCE.NS"]
    assert result["symbol"] == "RELIANCE"


def test_price_action_provider_failure_does_not_block_feed_document(monkeypatch):
    def fail(_symbol, _period):
        raise RuntimeError("Yahoo Finance unavailable")

    monkeypatch.setattr("stock_alert.price_action.analyze_price_action", fail)

    result = analyze_price_action_or_unavailable("RELIANCE")

    assert result["reading"] == "Unavailable"
    assert result["unavailable_reason"] == "Yahoo Finance unavailable"


def test_finnifty_uses_finnifty_price_series(monkeypatch):
    import pandas as pd

    class FakeTicker:
        def history(self, **kwargs):
            return pd.DataFrame({"Close": [26000, 26100]})

    monkeypatch.setattr("stock_alert.price_action.yf.Ticker", lambda symbol: FakeTicker())
    result = analyze_price_action("FINNIFTY")

    assert result["yahoo_symbol"] == "^CNXFIN"
    assert result["close"] == 26100.0


def test_price_action_handles_one_available_close(monkeypatch):
    import pandas as pd

    class FakeTicker:
        def history(self, **kwargs):
            return pd.DataFrame({"Close": [28073.7]})

    monkeypatch.setattr("stock_alert.price_action.yf.Ticker", lambda symbol: FakeTicker())
    result = analyze_price_action("FINNIFTY")

    assert result["close"] == 28073.7
    assert result["previous_close"] is None
    assert result["reading"] == "Insufficient previous close"


def test_flow_analysis_detects_bullish_volume_and_oi():
    import pandas as pd

    previous = pd.DataFrame({"call_volume": [100], "put_volume": [100], "call_oi": [1000], "put_oi": [1000]})
    current = pd.DataFrame({"call_volume": [120], "put_volume": [180], "call_oi": [1010], "put_oi": [1060]})
    result = analyze_flow(previous, current)

    assert result["trend"] == "Bullish flow"
    assert result["call_volume_change"] == 20
    assert result["put_volume_change"] == 80


def test_market_trend_requires_option_and_price_confirmation():
    assert _market_trend("Leaning Bullish", "Bullish price action") == "Bullish trend"
    assert _market_trend("Leaning Bullish", "Mixed / range-bound price action") == "Mixed / neutral trend"
    assert _market_trend("Leaning Bearish", "Bearish price action") == "Bearish trend"


def test_market_trend_uses_price_signal_when_option_chain_is_conflicting():
    assert _market_trend("Leaning Bullish", "Bearish price action") == "Bearish trend"
    assert _market_trend("Leaning Bearish", "Bullish price action") == "Bullish trend"


def test_directional_market_read_is_not_hidden_by_trade_confirmation_gate():
    decision = _single_direction_summary("Bearish intraday price action", [23800], [24100], 23758)

    assert decision["signal"] == "Bearish"
    assert decision["headline"] == "Bearish bias"


def test_dashboard_url_uses_explicit_lan_host_and_port():
    assert dashboard_url("192.168.1.6", 5001) == "http://192.168.1.6:5001"


def test_market_status_blocks_weekends_and_after_close():
    from datetime import datetime
    from zoneinfo import ZoneInfo

    ist = ZoneInfo("Asia/Kolkata")
    assert market_status(datetime(2026, 9, 7, 15, 29, tzinfo=ist))["is_open"] is True
    assert market_status(datetime(2026, 9, 7, 15, 30, tzinfo=ist))["is_open"] is False
    assert market_status(datetime(2026, 9, 6, 12, 0, tzinfo=ist))["reason"] == "weekend"


def test_price_structure_detects_lower_highs_and_lower_lows():
    result = analyze_price_structure([100, 110, 105, 108, 102, 104, 98])

    assert result["trend"] == "Bearish"
    assert result["pattern"] == "Lower highs and lower lows"
    assert result["confidence"] == 1.0


def test_live_dashboard_first_snapshot_does_not_use_missing_baseline(monkeypatch):
    import scripts.web_dashboard as web_dashboard

    web_dashboard._trend_state.update({"baseline_df": None, "baseline_at": None, "last_trend": None})
    monkeypatch.setattr(web_dashboard, "get_option_chain_dhan", lambda *args, **kwargs: load_mock_nse_response())
    monkeypatch.setattr(web_dashboard, "get_latest_spot", lambda symbol: None)
    monkeypatch.setattr(web_dashboard, "start_live_feed", lambda symbol: False)
    monkeypatch.setattr(web_dashboard, "analyze_price_action", lambda symbol: {"reading": "Mixed / range-bound price action"})
    monkeypatch.setattr(web_dashboard, "market_status", lambda: {"is_open": True, "reason": "market open", "timezone": "Asia/Kolkata", "local_time": "2026-09-07 12:00:00"})

    result = web_dashboard._get_analysis("NIFTY")

    assert result["dashboard"]["trend_analysis"] == "Waiting for analysis window"


def test_dashboard_api_accepts_supported_symbol(monkeypatch):
    import scripts.web_dashboard as web_dashboard

    monkeypatch.setenv("DASHBOARD_USERNAME", "test-user")
    monkeypatch.setenv("DASHBOARD_PASSWORD", "test-password")
    monkeypatch.setattr(web_dashboard, "get_analysis", lambda symbol: {"symbol": symbol})

    response = web_dashboard.APP.test_client().get(
        "/api/trend?symbol=BANKNIFTY",
        headers={"Authorization": "Basic dGVzdC11c2VyOnRlc3QtcGFzc3dvcmQ="},
    )

    assert response.status_code == 200
    assert response.get_json()["selected_symbol"] == "BANKNIFTY"


def test_dashboard_rejects_requests_without_configured_credentials(monkeypatch):
    import scripts.web_dashboard as web_dashboard

    monkeypatch.delenv("DASHBOARD_ALLOWED_USERS", raising=False)
    monkeypatch.delenv("DASHBOARD_USERNAME", raising=False)
    monkeypatch.delenv("DASHBOARD_PASSWORD", raising=False)

    response = web_dashboard.APP.test_client().get("/api/trend")

    assert response.status_code == 401


def test_sensex_option_chain_uses_angel_bse_provider(monkeypatch):
    from scripts import cloud_market_runner

    calls = []
    monkeypatch.setattr(
        cloud_market_runner,
        "get_option_chain_angel",
        lambda symbol, spot: calls.append(("angel", symbol, spot)) or {"source": "angel"},
    )
    monkeypatch.setattr(
        cloud_market_runner,
        "get_option_chain",
        lambda symbol: calls.append(("nse", symbol)) or {"source": "nse"},
    )

    assert cloud_market_runner._fetch_option_chain("SENSEX", 82000) == {"source": "angel"}


def oi_trend_fixture():
    expiry = "23-Nov-2026"
    current = {
        "_date": oi_trend.datetime(2026, 11, 20).date(),
        "NIFTY": {
            "spot": 25800.60,
            "lot": 65,
            "fut": [(expiry, 26000.0, 104080.0, 4080.0)],
            "opt": {
                expiry: {
                    "CE:26000": (260.0, 100000.0, 1000.0, 100.0),
                    "PE:25500": (220.0, 160000.0, 5000.0, 100.0),
                    "PE:26000": (220.0, 150000.0, 1000.0, 100.0),
                }
            },
        },
    }
    previous = {
        "_date": oi_trend.datetime(2026, 11, 19).date(),
        "NIFTY": {
            "spot": 25750.0,
            "lot": 65,
            "fut": [(expiry, 25755.0, 100000.0, 100.0)],
            "opt": {
                expiry: {
                    "CE:26000": (250.0, 99000.0, 100.0, 100.0),
                    "PE:25500": (230.0, 155000.0, 100.0, 100.0),
                }
            },
        },
    }
    return current, previous


def test_oi_trend_formula_system_calculates_pcr_walls_pain_and_move():
    current, previous = oi_trend_fixture()

    result = oi_trend.formulas(current, previous, "NIFTY")

    assert result is not None
    assert result["F4_pcr"] == 3.1
    assert result["F7_put_wall"] == 25500.0
    assert result["F7_call_wall"] == 26000.0
    assert result["F8_max_pain"] == 26000.0
    assert result["F10_expected_move"] == 480.0
    assert result["F11_trend_score"] >= 2
    assert result["F11_trend"] == "BULLISH"


def test_oi_trend_uses_matching_front_future_and_skips_oi_change_on_expiry():
    current, previous = oi_trend_fixture()
    current["_date"] = oi_trend.datetime(2026, 11, 23).date()
    current["NIFTY"]["opt"]["26-Nov-2026"] = current["NIFTY"]["opt"].pop("23-Nov-2026")

    result = oi_trend.formulas(current, previous, "NIFTY")

    assert result["F1_futures_change"] is not None
    assert result["F2_oi_change"] is None
    assert result["F11_trend"] == "UNAVAILABLE"


def test_oi_trend_today_does_not_claim_a_live_direction_without_cache(tmp_path):
    data_dir = tmp_path / "oi_data"
    data_dir.mkdir()

    result = oi_trend.today(str(data_dir), "NIFTY")

    assert result["reading"] == "UNAVAILABLE"
    assert "No NSE F&O files" in result["reason"]


def test_oi_trend_reader_handles_current_nse_bhavcopy_column_names(tmp_path):
    import zipfile

    path = tmp_path / "nse_sample.zip"
    csv_text = (
        "FinInstrmNm,TckrSymb,XpryDt,StrkPric,OptnTp,ClsPric,OpnIntrst,"
        "ChngInOpnIntrst,TtlTradgVol,UndrlygPric,NewBrdLotQty\n"
        "OPTIDX,NIFTY,2026-11-26T00:00:00.000Z,26000,CE,250,1000,100,20,25800,65\n"
        "FUTIDX,NIFTY,2026-11-26T00:00:00.000Z,0,,25820,2000,200,30,25800,65\n"
    )
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr("sample.csv", csv_text)

    result = oi_trend.read_day(path, {"NIFTY"})

    assert result["NIFTY"]["spot"] == 25800
    assert result["NIFTY"]["lot"] == 65
    assert "2026-11-26" in result["NIFTY"]["opt"]
    assert result["NIFTY"]["fut"][0][1:3] == (25820.0, 2000.0)


def test_cloud_market_runner_exposes_oi_reading_from_production_analysis(monkeypatch):
    from scripts import cloud_market_runner

    monkeypatch.setattr(
        cloud_market_runner,
        "get_oi_trend_today",
        lambda data_dir, symbol: {
            "date": "2026-11-20",
            "F11_trend": "BULLISH",
            "F11_trend_score": 2,
            "F1_futures_change": 0.0095,
            "F2_oi_change": 0.0408,
        },
    )
    cloud_market_runner._oi_trend_cache_updated_at.clear()
    cloud_market_runner._oi_trend_reading_cache.clear()

    reading = cloud_market_runner._get_oi_trend_reading("NIFTY")

    assert reading["available"] is True
    assert reading["F11_trend"] == "BULLISH"
    assert reading["exchange_date"] == "2026-11-20"
    assert reading["F1_futures_change"] == 0.0095


def test_cloud_market_runner_marks_unsupported_oi_symbol_unavailable():
    from scripts import cloud_market_runner

    reading = cloud_market_runner._get_oi_trend_reading("RELIANCE")

    assert reading["available"] is False
    assert "NIFTY and BANKNIFTY only" in reading["limitation"]


def test_angel_bse_option_quotes_normalize_for_sentiment_parser():
    from datetime import date
    from step1_fetch_angel import _normalize_sensex_chain, _select_sensex_contracts

    master_rows = []
    for expiry in ("26NOV2026", "03DEC2026"):
        for strike in (81900, 82000, 82100):
            for option_type in ("CE", "PE"):
                token = f"{expiry}-{strike}-{option_type}"
                master_rows.append({
                    "exch_seg": "BFO",
                    "name": "SENSEX",
                    "instrumenttype": "OPTIDX",
                    "expiry": expiry,
                    "symbol": f"SENSEX{expiry}{strike}{option_type}",
                    "strike": str(strike * 100),
                    "token": token,
                })
    master_rows.append({
        "exch_seg": "NFO",
        "name": "SENSEX",
        "instrumenttype": "OPTIDX",
        "expiry": "26NOV2026",
        "symbol": "SENSEX26NOV82000CE",
        "strike": "8200000",
        "token": "wrong-exchange",
    })

    expiry, contracts = _select_sensex_contracts(
        master_rows, 82000, today=date(2026, 11, 13)
    )
    quotes = {
        contract["token"]: {
            "ltp": 250 if contract["option_type"] == "CE" else 240,
            "opnInterest": 1000,
            "tradeVolume": 250,
        }
        for contract in contracts
    }

    raw = _normalize_sensex_chain(82000, expiry, contracts, quotes)
    df, spot = parse_option_chain(raw, expiry=raw["_selected_expiry"])

    assert spot == 82000
    assert expiry == "26NOV2026"
    assert len(df) == 3
    assert df.loc[df["strike"] == 82000, "call_ltp"].iloc[0] == 250
    assert df.loc[df["strike"] == 82000, "put_oi"].iloc[0] == 1000


def test_angel_sensex_quotes_use_bfo_market_data():
    from step1_fetch_angel import _fetch_market_quotes

    class FakeSmartApi:
        def getMarketData(self, mode, exchange_tokens):
            assert mode == "FULL"
            assert exchange_tokens == {"BFO": ["call-token", "put-token"]}
            return {
                "status": True,
                "data": {
                    "fetched": [
                        {"symbolToken": "call-token", "ltp": 250},
                        {"symbolToken": "put-token", "ltp": 240},
                    ]
                },
            }

    contracts = [
        {"token": "call-token"},
        {"token": "put-token"},
    ]

    quotes = _fetch_market_quotes(FakeSmartApi(), contracts)

    assert quotes["call-token"]["ltp"] == 250
    assert quotes["put-token"]["ltp"] == 240


def test_trade_notification_includes_contract_targets_and_activation_reason():
    from scripts.cloud_market_runner import _trade_notification_payload

    payload = _trade_notification_payload(
        "SENSEX",
        {"summary": "Put-side support and bullish price structure agree."},
        {
            "action": "BUY CALL",
            "recommended_contract": "SENSEX 82,000 CE",
            "strike": 82000,
            "estimated_premium": 250,
            "target_premium": 337.5,
            "stop_loss_premium": 205,
            "target_spot": 82100,
            "stop_loss_spot": 81900,
        },
    )

    assert payload is not None
    assert payload["title"] == "TRADE ACTIVE · SENSEX"
    assert payload["contract"] == "SENSEX 82,000 CE"
    assert "Entry ₹250.00 · Target ₹337.50 · SL ₹205.00" in payload["body"]
    assert "Why active: Put-side support and bullish price structure agree." in payload["body"]
    assert _trade_notification_payload("SENSEX", {}, {"action": "WAIT"}) is None
    assert _trade_notification_payload(
        "SENSEX",
        {"summary": "Confirmed"},
        {
            "action": "BUY CALL",
            "recommended_contract": "SENSEX 82,000 CE",
            "strike": float("nan"),
            "estimated_premium": 250,
            "target_premium": 337.5,
            "stop_loss_premium": 205,
            "target_spot": 82100,
            "stop_loss_spot": 81900,
        },
    ) is None


def test_trade_active_push_is_sent_once_per_activation(monkeypatch):
    from scripts import cloud_market_runner

    sent = []
    monkeypatch.setattr(
        cloud_market_runner.messaging,
        "send",
        lambda message: sent.append(message) or "message-id",
    )

    class Snapshot:
        def __init__(self, data):
            self.exists = bool(data)
            self._data = data

        def to_dict(self):
            return self._data

    class Document:
        def __init__(self):
            self.data = {}

        def get(self):
            return Snapshot(self.data.copy())

        def set(self, values, merge=False):
            self.data.update(values)

    state_document = Document()
    token_documents = [type("TokenDocument", (), {"id": "test-token"})()]

    class Database:
        def collection(self, name):
            assert name == "option_trade_alert_state"
            return self

        def document(self, symbol):
            assert symbol == "SENSEX"
            return state_document

        def collection_group(self, name):
            assert name == "notification_tokens"
            return self

        def stream(self):
            return token_documents

    payload = {
        "action": "BUY CALL",
        "contract": "SENSEX 82,000 CE",
        "title": "TRADE ACTIVE · SENSEX",
        "body": "Target and stop details",
    }
    db = Database()

    cloud_market_runner._notify_trade_active(db, "SENSEX", payload)
    cloud_market_runner._notify_trade_active(db, "SENSEX", payload)
    assert len(sent) == 1

    cloud_market_runner._notify_trade_active(db, "SENSEX", None)
    cloud_market_runner._notify_trade_active(db, "SENSEX", payload)
    assert len(sent) == 2


def test_sensex_chain_is_not_sent_to_nse():
    try:
        get_option_chain("SENSEX")
    except ValueError as error:
        assert "BSE" in str(error)
    else:
        raise AssertionError("SENSEX option requests must not be sent to NSE.")


def test_expired_dhan_token_is_detected_without_network_access():
    import base64
    import json

    payload = base64.urlsafe_b64encode(json.dumps({"exp": 100}).encode()).decode().rstrip("=")

    assert _token_is_expired(f"header.{payload}.signature", now=101)
    assert not _token_is_expired(f"header.{payload}.signature", now=99)


def test_parser_handles_nested_dhan_live_payload_and_uses_live_spot():
    raw = {
        "status": "success",
        "data": {
            "last_price": 24185.7,
            "oc": {
                "24100": {
                    "ce": {"oi": 1200, "volume": 1000, "iv": 12.5, "last_price": 120.1},
                    "pe": {"oi": 1000, "volume": 900, "iv": 14.2, "last_price": 90.2},
                },
                "24200": {
                    "ce": {"oi": 1700, "volume": 1100, "iv": 11.8, "last_price": 85.5},
                    "pe": {"oi": 2200, "volume": 1300, "iv": 15.0, "last_price": 130.5},
                },
            },
        },
    }

    df, spot = parse_option_chain(raw)

    assert spot == 24185.7
    assert len(df) == 2
    assert df.iloc[0]["strike"] == 24100
    assert df.iloc[0]["call_oi"] == 1200


def test_dashboard_reports_oi_directional_read():
    raw = load_mock_nse_response()
    df, spot = parse_option_chain(raw)
    dashboard = build_dashboard(df, df, spot)

    assert "oi_directional_read" in dashboard
    assert "oi_trend" in dashboard
    assert "final_signal" in dashboard
    assert dashboard["top_strikes"]
    assert "oi_side" in dashboard["top_strikes"][0]
    assert "call_buildup" in dashboard["top_strikes"][0]
    assert "window_call_oi_change" in dashboard["top_strikes"][0]
    assert "oi_building_analysis" in dashboard

    greek = analyze_chain_greeks(df, spot, expiry="2099-01-01")
    assert "trend" in greek
    assert "summary" in greek


def test_dashboard_flags_manipulation_risk_when_oi_is_balanced_near_atm():
    raw = load_mock_nse_response()
    df, spot = parse_option_chain(raw)
    dashboard = build_dashboard(df, df, spot)

    assert "manipulation_risk" in dashboard
    assert "manipulation_note" in dashboard
    assert dashboard["manipulation_risk"] in {"Low", "Medium", "High"}


def test_snapshot_storage_writes_raw_and_flattened_files(tmp_path, monkeypatch):
    import stock_alert.storage as storage
    from datetime import datetime

    monkeypatch.setattr(storage, "HISTORY_DIR", tmp_path)
    raw_path, csv_path = save_option_chain_snapshot(
        load_mock_nse_response(), "NIFTY", "test", datetime(2026, 8, 28, 10, 0, 0)
    )

    assert raw_path.exists()
    assert csv_path.exists()
    csv_text = csv_path.read_text()
    assert "strike" in csv_text and "call_oi" in csv_text and "put_oi" in csv_text


def test_live_snapshot_is_separate(tmp_path, monkeypatch):
    import stock_alert.storage as storage

    monkeypatch.setattr(storage, "LIVE_DIR", tmp_path)
    path = storage.save_live_snapshot(load_mock_nse_response(), "NIFTY", "test")
    assert path.parent == tmp_path
    assert path.name == "NIFTY_latest.json"


def test_daily_trend_log_writes_excel_file(tmp_path, monkeypatch):
    import pandas as pd
    import stock_alert.storage as storage
    from datetime import datetime

    monkeypatch.setattr(storage, "ANALYSIS_DIR", tmp_path)
    path = storage.save_daily_trend_change(
        "NIFTY",
        "Bearish trend",
        "test",
        captured_at=datetime(2026, 9, 2, 10, 15, 0),
        reason="Trend changed from Mixed / neutral trend to Bearish trend",
        spot_price=23850,
        pcr_oi=0.8,
        pcr_volume=1.0,
        max_pain=23900,
    )

    assert path.exists()
    df = pd.read_excel(path)
    assert df.iloc[0]["symbol"] == "NIFTY"
    assert df.iloc[0]["trend"] == "Bearish trend"
    assert df.iloc[0]["timestamp"] == "2026-09-02 10:15:00"


def test_strategy_requires_confirmation_and_avoids_lookahead():
    import pandas as pd

    dates = pd.date_range("2026-01-01", periods=22, freq="D")
    prices = pd.DataFrame({
        "Open": [100] * 22, "High": [103] * 22, "Low": [99] * 22,
        "Close": list(range(100, 122)),
    }, index=dates)
    options = pd.DataFrame({
        "captured_at": [dates[-2].isoformat(), dates[-1].isoformat()],
        "call_oi": [100, 100], "put_oi": [200, 300],
        "call_volume": [100, 100], "put_volume": [200, 300],
    })
    signals = build_signals(prices, options)

    assert signals.iloc[-1]["next_return_pct"] != signals.iloc[-1]["strategy_return_pct"]
    assert backtest(signals)["status"] in ("ok", "insufficient_history")


def test_greeks_analysis_uses_nearest_strike():
    import pandas as pd

    df = pd.DataFrame([{
        "strike": 100, "expiry": "2099-01-01", "call_iv": 20, "put_iv": 20,
        "call_volume": 1, "put_volume": 1, "call_oi": 1, "put_oi": 1,
    }])
    result = analyze_chain_greeks(df, 100, expiry="2099-01-01")
    expected = black_scholes_greeks(100, 100, "2099-01-01", 20)

    assert result["available"] is True
    assert result["strike"] == 100
    assert result["call_delta"] == round(expected["call_delta"], 4)


def test_greeks_infers_iv_from_ltp_and_supports_compact_expiry():
    import pandas as pd

    df = pd.DataFrame([{
        "strike": 25000, "expiry": "29DEC2026", "call_iv": 0, "put_iv": 0,
        "call_ltp": 350.0, "put_ltp": 280.0,
        "call_volume": 100, "put_volume": 100, "call_oi": 1000, "put_oi": 1000,
    }])
    result = analyze_chain_greeks(df, 25000, expiry="29DEC2026")

    assert result["available"] is True
    assert 0.35 < result["call_delta"] < 0.70
    assert -0.65 < result["put_delta"] < -0.30
    assert result["gamma"] > 0


def test_angel_nfo_contract_selection_for_nifty():
    from datetime import date
    from step1_fetch_angel import _select_angel_contracts

    master_rows = [
        {
            "exch_seg": "NFO",
            "name": "NIFTY",
            "instrumenttype": "OPTIDX",
            "expiry": "03DEC2026",
            "symbol": f"NIFTY03DEC26{strike}{side}",
            "strike": str(strike * 100),
            "token": f"NFO-{strike}-{side}",
        }
        for strike in (25400, 25500, 25600)
        for side in ("CE", "PE")
    ]

    expiry, contracts = _select_angel_contracts(
        master_rows, "NIFTY", 25510.0, today=date(2026, 12, 1)
    )
    assert expiry == "03DEC2026"
    assert len(contracts) == 6
    assert any(c["token"] == "NFO-25500-CE" for c in contracts)


if __name__ == '__main__':
    main()
