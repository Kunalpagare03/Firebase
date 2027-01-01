package com.Kunal.stock.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

data class StockUniverseItem(
    val name: String,
    val symbol: String,
    val sector: String
)

internal enum class NiftyIndexUniverse(val assetKey: String, val expectedSize: Int) {
    NIFTY_50("nifty50", 50),
    NIFTY_100("nifty100", 100),
    NIFTY_500("nifty500", 500)
}

internal fun niftyUniverseForLimit(limit: Int): NiftyIndexUniverse = when (limit) {
    50 -> NiftyIndexUniverse.NIFTY_50
    100 -> NiftyIndexUniverse.NIFTY_100
    0 -> NiftyIndexUniverse.NIFTY_500
    else -> throw IllegalArgumentException("Unsupported Nifty universe limit: $limit")
}

object StockUniverseProvider {
    @Volatile
    private var cachedStocks: List<StockUniverseItem>? = null
    @Volatile
    private var cachedSectors: List<String>? = null
    @Volatile
    private var cachedAllStocks: List<StockUniverseItem>? = null
    private const val NIFTY_UNIVERSES_ASSET = "nifty_index_universes.json"
    private const val ALL_STOCKS_ASSET = "all_stocks_universe.json"

    // Fallback benchmark stocks
    val benchmarkSymbols = listOf(
        StockUniverseItem("Reliance Industries", "RELIANCE", "Energy"),
        StockUniverseItem("Tata Consultancy Services", "TCS", "Software Services"),
        StockUniverseItem("Infosys", "INFOSYS", "Software Services"),
        StockUniverseItem("HDFC Bank", "HDFCBANK", "Financial services"),
        StockUniverseItem("ICICI Bank", "ICICIBANK", "Financial services"),
        StockUniverseItem("Tata Motors", "TATAMOTORS", "Automobile"),
        StockUniverseItem("Bharti Airtel", "BHARTIARTL", "Telecom"),
        StockUniverseItem("State Bank of India", "SBIN", "Financial services"),
        StockUniverseItem("Larsen & Toubro", "LT", "Engineering & Capital Goods"),
        StockUniverseItem("ITC", "ITC", "FMCG")
    )

    suspend fun loadStocksAsync(context: Context): List<StockUniverseItem> = withContext(Dispatchers.IO) {
        cachedStocks?.let { return@withContext it }
        val list = loadScannerUniverse(context, NiftyIndexUniverse.NIFTY_500)
        cachedStocks = list
        cachedSectors = listOf("ALL") + list.map { it.sector }.distinct().sorted()
        list
    }

    suspend fun loadAllStocksAsync(context: Context): List<StockUniverseItem> = withContext(Dispatchers.IO) {
        cachedAllStocks?.let { return@withContext it }
        val jsonString = context.assets.open(ALL_STOCKS_ASSET).use { inputStream ->
            BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { it.readText() }
        }
        val arr = JSONObject(jsonString).optJSONArray("stocks")
            ?: throw IllegalStateException("Missing stocks in $ALL_STOCKS_ASSET.")
        val list = (0 until arr.length()).mapNotNull { idx ->
            val obj = arr.getJSONObject(idx)
            val sym = obj.optString("symbol").trim().uppercase()
            if (sym.isBlank()) null else StockUniverseItem(
                name = sym.removeSuffix(".NS").removeSuffix(".BO"),
                symbol = sym,
                sector = obj.optString("sector").trim().ifBlank { "NSE Equity" }
            )
        }
        cachedAllStocks = list
        list
    }

    suspend fun loadScannerUniverseAsync(
        context: Context,
        limit: Int
    ): List<StockUniverseItem> = withContext(Dispatchers.IO) {
        if (limit < 0) loadAllStocksAsync(context)
        else loadScannerUniverse(context, niftyUniverseForLimit(limit))
    }

    private fun loadScannerUniverse(
        context: Context,
        universe: NiftyIndexUniverse
    ): List<StockUniverseItem> {
        val jsonString = context.assets.open(NIFTY_UNIVERSES_ASSET).use { inputStream ->
            BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { it.readText() }
        }
        val constituents = JSONObject(jsonString).optJSONArray(universe.assetKey)
            ?: throw IllegalStateException("Missing ${universe.assetKey} in $NIFTY_UNIVERSES_ASSET.")
        if (constituents.length() != universe.expectedSize) {
            throw IllegalStateException(
                "${universe.assetKey} expected ${universe.expectedSize} constituents; " +
                    "found ${constituents.length()}."
            )
        }

        val symbols = HashSet<String>(universe.expectedSize)
        return (0 until constituents.length()).map { index ->
            val item = constituents.getJSONObject(index)
            val symbol = item.optString("symbol").trim().uppercase()
            if (symbol.isBlank() || !symbols.add(symbol)) {
                throw IllegalStateException("Invalid or duplicate symbol in ${universe.assetKey}: '$symbol'.")
            }
            StockUniverseItem(
                name = item.optString("name").trim().ifBlank { symbol },
                symbol = symbol,
                sector = item.optString("sector").trim().ifBlank { "Other" }
            )
        }
    }

    fun getCachedStocks(): List<StockUniverseItem> = cachedStocks ?: benchmarkSymbols

    fun getCachedSectors(): List<String> = cachedSectors ?: listOf("ALL")
}
