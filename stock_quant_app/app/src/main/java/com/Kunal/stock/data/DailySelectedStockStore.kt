package com.Kunal.stock.data

import android.content.Context
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class DailyPickStatus(val label: String) {
    OPEN("OPEN"),
    TARGET_HIT("TARGET HIT"),
    SL_HIT("SL HIT"),
    EXITED("EXITED");

    companion object {
        fun fromRaw(raw: String?): DailyPickStatus =
            values().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: OPEN
    }
}

data class DailySelectedStock(
    val id: String,
    val dateKey: String,
    val symbol: String,
    val sector: String,
    val entryPrice: Double,
    val targetPrice: Double,
    val stopLoss: Double,
    val setupType: String,
    val sessionLabel: String,
    val status: DailyPickStatus = DailyPickStatus.OPEN,
    val savedAtMs: Long = System.currentTimeMillis(),
    val lastPrice: Double = 0.0,
    val note: String = ""
) {
    val referencePrice: Double
        get() = if (lastPrice > 0.0) lastPrice else entryPrice

    val pnlPct: Double?
        get() = if (entryPrice > 0.0 && lastPrice > 0.0) ((lastPrice / entryPrice) - 1.0) * 100.0 else null
}

data class DailySelectedSummary(
    val totalCount: Int,
    val openCount: Int,
    val targetHitCount: Int,
    val slHitCount: Int,
    val exitedCount: Int,
    val winRatePct: Double?,
    val avgPnlPct: Double?
)

object DailySelectedStockCodec {
    private val istZone = TimeZone.getTimeZone("Asia/Kolkata")

    fun todayDateKey(nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = istZone }
        return fmt.format(Date(nowMs))
    }

    fun cleanSymbol(raw: String): String =
        raw.trim().uppercase(Locale.US).removeSuffix(".NS").removeSuffix(".BO")

    fun buildId(dateKey: String, symbol: String): String =
        "${dateKey.trim()}|${cleanSymbol(symbol)}"

    fun fromAiPick(
        pick: AiDeepDivePick,
        dateKey: String = todayDateKey(),
        sessionLabel: String = "3:15 PM / Daily Top 3",
        nowMs: Long = System.currentTimeMillis()
    ): DailySelectedStock {
        val clean = cleanSymbol(pick.symbol)
        val entry = pick.currentPrice
        val target = if (pick.target1 > 0.0) pick.target1 else entry * 1.025
        val sl = if (pick.stopLoss > 0.0) pick.stopLoss else entry * 0.93
        return DailySelectedStock(
            id = buildId(dateKey, clean),
            dateKey = dateKey,
            symbol = clean,
            sector = pick.sector.ifBlank { "NSE Equity" },
            entryPrice = entry,
            targetPrice = target,
            stopLoss = sl,
            setupType = pick.setupType.ifBlank { "75% Win Setup" },
            sessionLabel = sessionLabel,
            status = DailyPickStatus.OPEN,
            savedAtMs = nowMs,
            lastPrice = entry,
            note = "1/3 Capital · +2.5% TP / -7% SL (Max 10d)"
        )
    }

    fun encode(items: List<DailySelectedStock>): String =
        items.joinToString("\n") { item ->
            listOf(
                item.id,
                item.dateKey,
                item.symbol,
                item.sector,
                item.entryPrice.toString(),
                item.targetPrice.toString(),
                item.stopLoss.toString(),
                item.setupType,
                item.sessionLabel,
                item.status.name,
                item.savedAtMs.toString(),
                item.lastPrice.toString(),
                item.note
            ).joinToString("|") { field -> URLEncoder.encode(field, "UTF-8") }
        }

    fun decode(raw: String?): List<DailySelectedStock> {
        if (raw.isNullOrBlank()) return emptyList()
        val result = mutableListOf<DailySelectedStock>()
        raw.lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val parts = line.split("|").map { URLDecoder.decode(it, "UTF-8") }
            if (parts.size < 12) return@forEach
            val dateKey = parts[1].trim()
            val symbol = cleanSymbol(parts[2])
            if (dateKey.isBlank() || symbol.isBlank()) return@forEach
            val id = parts[0].ifBlank { buildId(dateKey, symbol) }
            result.add(
                DailySelectedStock(
                    id = id,
                    dateKey = dateKey,
                    symbol = symbol,
                    sector = parts[3].ifBlank { "NSE Equity" },
                    entryPrice = parts[4].toDoubleOrNull() ?: 0.0,
                    targetPrice = parts[5].toDoubleOrNull() ?: 0.0,
                    stopLoss = parts[6].toDoubleOrNull() ?: 0.0,
                    setupType = parts[7].ifBlank { "Daily Pick" },
                    sessionLabel = parts[8].ifBlank { "Daily Pick" },
                    status = DailyPickStatus.fromRaw(parts[9]),
                    savedAtMs = parts[10].toLongOrNull() ?: 0L,
                    lastPrice = parts[11].toDoubleOrNull() ?: 0.0,
                    note = parts.getOrNull(12).orEmpty()
                )
            )
        }
        return sortRecords(result)
    }

    fun upsert(existing: List<DailySelectedStock>, incoming: List<DailySelectedStock>): List<DailySelectedStock> {
        val byId = LinkedHashMap<String, DailySelectedStock>()
        existing.forEach { byId[it.id] = it }
        incoming.forEach { item ->
            val clean = cleanSymbol(item.symbol)
            val id = buildId(item.dateKey, clean)
            val prev = byId[id]
            byId[id] = if (prev != null) {
                item.copy(
                    id = id,
                    symbol = clean,
                    status = prev.status,
                    lastPrice = if (item.lastPrice > 0.0) item.lastPrice else prev.lastPrice
                )
            } else {
                item.copy(id = id, symbol = clean)
            }
        }
        return sortRecords(byId.values.toList())
    }

    fun sortRecords(items: List<DailySelectedStock>): List<DailySelectedStock> =
        items.sortedWith(
            compareByDescending<DailySelectedStock> { it.dateKey }
                .thenByDescending { it.savedAtMs }
                .thenBy { it.symbol }
        )

    fun summarize(items: List<DailySelectedStock>): DailySelectedSummary {
        val open = items.count { it.status == DailyPickStatus.OPEN }
        val target = items.count { it.status == DailyPickStatus.TARGET_HIT }
        val sl = items.count { it.status == DailyPickStatus.SL_HIT }
        val exited = items.count { it.status == DailyPickStatus.EXITED }
        val resolved = target + sl
        val winRate = if (resolved > 0) (target * 100.0 / resolved) else null
        val pnls = items.mapNotNull { it.pnlPct }
        val avgPnl = if (pnls.isNotEmpty()) pnls.average() else null
        return DailySelectedSummary(
            totalCount = items.size,
            openCount = open,
            targetHitCount = target,
            slHitCount = sl,
            exitedCount = exited,
            winRatePct = winRate,
            avgPnlPct = avgPnl
        )
    }
}

class DailySelectedStockStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun loadAll(): List<DailySelectedStock> =
        DailySelectedStockCodec.decode(prefs.getString(KEY_ITEMS, null))

    @Synchronized
    fun savePick(item: DailySelectedStock): List<DailySelectedStock> {
        val updated = DailySelectedStockCodec.upsert(loadAll(), listOf(item))
        persist(updated)
        return updated
    }

    @Synchronized
    fun saveAll(items: List<DailySelectedStock>): List<DailySelectedStock> {
        if (items.isEmpty()) return loadAll()
        val updated = DailySelectedStockCodec.upsert(loadAll(), items)
        persist(updated)
        return updated
    }

    @Synchronized
    fun updateStatus(id: String, status: DailyPickStatus): List<DailySelectedStock> {
        val updated = loadAll().map {
            if (it.id == id) it.copy(status = status) else it
        }
        persist(updated)
        return updated
    }

    @Synchronized
    fun updateLivePrices(prices: Map<String, Double>): List<DailySelectedStock> {
        if (prices.isEmpty()) return loadAll()
        val normalized = prices.entries.associate { (k, v) ->
            DailySelectedStockCodec.cleanSymbol(k) to v
        }
        var changed = false
        val updated = loadAll().map { item ->
            val live = normalized[DailySelectedStockCodec.cleanSymbol(item.symbol)]
            if (live != null && live > 0.0 && live != item.lastPrice) {
                changed = true
                item.copy(lastPrice = live)
            } else {
                item
            }
        }
        if (changed) persist(updated)
        return updated
    }

    @Synchronized
    fun removePick(id: String): List<DailySelectedStock> {
        val updated = loadAll().filterNot { it.id == id }
        persist(updated)
        return updated
    }

    @Synchronized
    fun removeDay(dateKey: String): List<DailySelectedStock> {
        val updated = loadAll().filterNot { it.dateKey == dateKey }
        persist(updated)
        return updated
    }

    private fun persist(items: List<DailySelectedStock>) {
        val trimmed = DailySelectedStockCodec.sortRecords(items).take(MAX_SAVED_PICKS)
        prefs.edit().putString(KEY_ITEMS, DailySelectedStockCodec.encode(trimmed)).apply()
    }

    companion object {
        private const val PREFS_NAME = "daily_selected_stocks_prefs"
        private const val KEY_ITEMS = "daily_selected_entries_v1"
        private const val MAX_SAVED_PICKS = 300
    }
}
