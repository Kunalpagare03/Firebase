"""Fetch a near-the-money SENSEX option chain from Angel One SmartAPI."""

import math
import threading
from datetime import date, datetime

import requests

SCRIP_MASTER_URL = (
    "https://margincalculator.angelbroking.com/"
    "OpenAPI_File/files/OpenAPIScripMaster.json"
)
SCRIP_MASTER_CACHE_SECONDS = 6 * 60 * 60
MAX_MARKET_DATA_TOKENS = 50
STRIKES_EACH_SIDE = 10

_scrip_master_lock = threading.Lock()
_scrip_master_rows = None
_scrip_master_fetched_at = 0.0


def _parse_expiry(value):
    normalized = str(value or "").strip().upper()
    for pattern in ("%d%b%Y", "%d-%b-%Y", "%Y-%m-%d"):
        try:
            return datetime.strptime(normalized, pattern).date()
        except ValueError:
            continue
    return None


def _load_scrip_master(force_refresh=False):
    global _scrip_master_rows, _scrip_master_fetched_at

    with _scrip_master_lock:
        if (
            not force_refresh
            and _scrip_master_rows is not None
            and datetime.now().timestamp() - _scrip_master_fetched_at
            < SCRIP_MASTER_CACHE_SECONDS
        ):
            return _scrip_master_rows

        response = requests.get(
            SCRIP_MASTER_URL,
            timeout=(8, 30),
            headers={"User-Agent": "OptionSentiment/1.0"},
        )
        response.raise_for_status()
        rows = response.json()
        if not isinstance(rows, list) or not rows:
            raise RuntimeError("Angel One returned an empty or invalid instrument master.")

        _scrip_master_rows = rows
        _scrip_master_fetched_at = datetime.now().timestamp()
        return _scrip_master_rows


def _exchange_for_symbol(symbol):
    sym = str(symbol or "").strip().upper()
    if sym == "SENSEX":
        return "BFO", "OPTIDX"
    if sym in {"NIFTY", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "NIFTYNXT50"}:
        return "NFO", "OPTIDX"
    return "NFO", "OPTSTK"


def _select_angel_contracts(master_rows, symbol, spot_price, today=None, expiry=None):
    norm_symbol = str(symbol or "").strip().upper()
    exchange_seg, instrument_type = _exchange_for_symbol(norm_symbol)
    try:
        spot = float(spot_price)
    except (TypeError, ValueError):
        raise ValueError(f"A valid live {norm_symbol} spot price is required for option selection.")
    if not math.isfinite(spot) or spot <= 0:
        raise ValueError(f"A valid live {norm_symbol} spot price is required for option selection.")

    today = today or date.today()
    requested_expiry = _parse_expiry(expiry) if expiry else None
    eligible = []
    for row in master_rows:
        if not isinstance(row, dict):
            continue
        if (
            str(row.get("exch_seg", "")).upper() != exchange_seg
            or str(row.get("name", "")).upper() != norm_symbol
            or str(row.get("instrumenttype", "")).upper() != instrument_type
        ):
            continue

        contract_expiry = _parse_expiry(row.get("expiry"))
        sym_str = str(row.get("symbol", "")).upper()
        option_type = sym_str[-2:]
        token = str(row.get("token", "")).strip()
        try:
            strike = float(row.get("strike")) / 100.0
        except (TypeError, ValueError):
            continue
        if (
            contract_expiry is None
            or contract_expiry < today
            or (requested_expiry is not None and contract_expiry != requested_expiry)
            or option_type not in {"CE", "PE"}
            or not token
            or not math.isfinite(strike)
            or strike <= 0
        ):
            continue
        eligible.append({
            "expiry_date": contract_expiry,
            "expiry": str(row["expiry"]).strip().upper(),
            "strike": strike,
            "option_type": option_type,
            "token": token,
        })

    if not eligible:
        raise RuntimeError(f"Angel One has no active {norm_symbol} {exchange_seg} option contracts for the requested expiry.")

    selected_expiry = min(item["expiry_date"] for item in eligible)
    expiry_contracts = [item for item in eligible if item["expiry_date"] == selected_expiry]
    strikes = sorted({item["strike"] for item in expiry_contracts})
    nearest_index = min(range(len(strikes)), key=lambda index: abs(strikes[index] - spot))
    first = max(0, nearest_index - STRIKES_EACH_SIDE)
    last = min(len(strikes), nearest_index + STRIKES_EACH_SIDE + 1)
    selected_strikes = set(strikes[first:last])

    return (
        next(item["expiry"] for item in expiry_contracts),
        [item for item in expiry_contracts if item["strike"] in selected_strikes],
    )


def _select_sensex_contracts(master_rows, spot_price, today=None, expiry=None):
    return _select_angel_contracts(master_rows, "SENSEX", spot_price, today=today, expiry=expiry)


def _fetch_market_quotes(smart_api, contracts, exchange_seg="BFO"):
    quotes_by_token = {}
    tokens = [contract["token"] for contract in contracts]
    for offset in range(0, len(tokens), MAX_MARKET_DATA_TOKENS):
        batch = tokens[offset:offset + MAX_MARKET_DATA_TOKENS]
        response = smart_api.getMarketData("FULL", {exchange_seg: batch})
        if not isinstance(response, dict) or response.get("status") is not True:
            raise RuntimeError(f"Angel One rejected the {exchange_seg} option quote request.")
        fetched = (response.get("data") or {}).get("fetched") or []
        for item in fetched:
            if isinstance(item, dict):
                token = str(item.get("symbolToken", "")).strip()
                if token:
                    quotes_by_token[token] = item
    if not quotes_by_token:
        raise RuntimeError(f"Angel One returned no {exchange_seg} option quotes.")
    return quotes_by_token


def _quote_number(quote, *keys):
    for key in keys:
        try:
            value = float(quote.get(key))
        except (TypeError, ValueError):
            continue
        if math.isfinite(value) and value >= 0:
            return value
    return 0.0


def _normalize_angel_chain(spot_price, expiry, contracts, quotes_by_token, source="Angel One SmartAPI"):
    rows_by_strike = {}
    for contract in contracts:
        quote = quotes_by_token.get(contract["token"], {})
        strike = contract["strike"]
        row = rows_by_strike.setdefault(strike, {
            "strike_price": strike,
            "CALL": {"ltp": 0.0, "oi": 0, "volume": 0, "iv": 0.0},
            "PUT": {"ltp": 0.0, "oi": 0, "volume": 0, "iv": 0.0},
        })
        leg = row["CALL" if contract["option_type"] == "CE" else "PUT"]
        leg["ltp"] = _quote_number(quote, "ltp", "lastPrice")
        leg["oi"] = int(_quote_number(quote, "opnInterest", "openInterest"))
        leg["volume"] = int(_quote_number(quote, "tradeVolume", "totalTradedVolume", "volume"))
        leg["iv"] = _quote_number(quote, "impliedVolatility", "iv")

    chain_rows = [rows_by_strike[strike] for strike in sorted(rows_by_strike)]
    if not any(
        leg["ltp"] > 0
        for row in chain_rows
        for leg in (row["CALL"], row["PUT"])
    ):
        raise RuntimeError("Angel One returned no valid option last-traded prices.")

    return {
        "spot_price": float(spot_price),
        "expiry": expiry,
        "_selected_expiry": expiry,
        "source": source,
        "data": chain_rows,
    }


def _normalize_sensex_chain(spot_price, expiry, contracts, quotes_by_token):
    return _normalize_angel_chain(
        spot_price, expiry, contracts, quotes_by_token, source="Angel One SmartAPI BFO"
    )


def get_option_chain_angel(symbol="SENSEX", spot_price=None, expiry=None):
    """Fetch current option quotes via Angel One SmartAPI for SENSEX (BFO) and NSE symbols (NFO)."""
    normalized_symbol = str(symbol).strip().upper()
    exchange_seg, _ = _exchange_for_symbol(normalized_symbol)

    if spot_price is None:
        from brokers.angel_one import get_latest_spot

        spot_price = get_latest_spot(normalized_symbol)
    if spot_price is None:
        raise RuntimeError(f"Waiting for a live Angel One {normalized_symbol} spot tick before fetching its option chain.")

    selected_expiry, contracts = _select_angel_contracts(
        _load_scrip_master(),
        normalized_symbol,
        spot_price,
        expiry=expiry,
    )
    from brokers.angel_one import get_smart_api_session

    smart_api, _ = get_smart_api_session()
    quotes = _fetch_market_quotes(smart_api, contracts, exchange_seg=exchange_seg)
    return _normalize_angel_chain(
        spot_price,
        selected_expiry,
        contracts,
        quotes,
        source=f"Angel One SmartAPI {exchange_seg}",
    )
