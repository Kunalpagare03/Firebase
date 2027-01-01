package com.Kunal.stock.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.Kunal.stock.data.*
import com.Kunal.stock.ui.theme.BullishGreen
import com.Kunal.stock.ui.theme.ElectricBlue
import com.Kunal.stock.ui.theme.GoldWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Top3BtstScreen(viewModel: StockScanViewModel = viewModel()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    val allScans by viewModel.allScans.collectAsState()
    val scanStatus by viewModel.scanStatus.collectAsState()
    val scanMeta by viewModel.scanSessionMeta.collectAsState()
    val isTriggering by viewModel.isTriggering.collectAsState()

    val performanceStore = remember(context) { StockScanPerformanceStore(context.applicationContext) }
    var livePrices by remember { mutableStateOf<Map<String, Double>>(emptyMap()) }
    var onDevicePicks by remember { mutableStateOf<List<StockScanItem>>(emptyList()) }
    var isOnDeviceScanning by remember { mutableStateOf(false) }
    var onDeviceProgress by remember { mutableStateOf("") }
    var scanUniverseLimit by remember { mutableIntStateOf(0) } // -1 = All Stocks (2.7K), 0 = Nifty 500, 100 = Nifty 100
    var selectedInspectStock by remember { mutableStateOf<StockScanItem?>(null) }
    var actionNote by remember { mutableStateOf<String?>(null) }

    DisposableEffect(performanceStore) {
        onDispose { performanceStore.close() }
    }

    val cloudItems = remember(allScans) {
        (allScans as? UiState.Success<*>)?.data
            .let { it as? List<*> }
            ?.filterIsInstance<StockScanItem>()
            .orEmpty()
    }

    // Prefer fresh on-device scan if triggered, else cloud items
    val effectiveSource = remember(cloudItems, onDevicePicks) {
        if (onDevicePicks.isNotEmpty()) onDevicePicks else cloudItems
    }

    val refreshedItems = remember(effectiveSource, livePrices) {
        effectiveSource.map { item ->
            val clean = item.symbol.removeSuffix(".NS").uppercase()
            val live = livePrices[item.symbol] ?: livePrices[clean]
            if (live != null && live > 0.0) item.copy(close = live) else item
        }
    }

    // Isolate strictly ONLY Top 3 BTST / Next-Open stocks (>= ₹50 price floor)
    val top3Picks = remember(refreshedItems) {
        val eligible = refreshedItems.filter {
            val price = if (it.close > 0.0) it.close else it.entry
            price >= 50.0
        }
        val bullish = eligible.filter {
            !it.analysisSide.equals("Bearish", ignoreCase = true) &&
                !it.recommendation.contains("SELL", ignoreCase = true)
        }
        AiStockDeepDiveAgent.analyzeScanItems(bullish.ifEmpty { eligible }, maxPicks = 3)
    }

    // Auto-archive the Top 3 picks daily into SQLite for Next-Open / Target vs SL tracking
    LaunchedEffect(top3Picks, refreshedItems) {
        if (top3Picks.isNotEmpty()) {
            val topItems = top3Picks.mapNotNull { pick ->
                refreshedItems.firstOrNull { it.symbol.equals(pick.symbol, ignoreCase = true) }
            }
            if (topItems.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    runCatching { performanceStore.recordSnapshot(topItems) }
                }
            }
        }
    }

    // Poll real-time Yahoo prices for the Top 3 picks every 15 seconds
    LaunchedEffect(top3Picks) {
        val symbols = top3Picks.map { it.symbol.removeSuffix(".NS").uppercase() }.distinct()
        if (symbols.isNotEmpty()) {
            while (true) {
                val fresh = LivePriceFetcher.fetchPrices(symbols)
                if (fresh.isNotEmpty()) livePrices = livePrices + fresh
                delay(15_000)
            }
        }
    }

    // Detailed Deep-Dive Sheet for a tapped pick
    if (selectedInspectStock != null) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Button(onClick = { selectedInspectStock = null }) {
                Icon(Icons.Default.ArrowBack, null)
                Spacer(Modifier.width(6.dp))
                Text("Back to Top 3 BTST")
            }
            StockDeepDiveCard(selectedInspectStock!!)
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                border = BorderStroke(1.dp, ElectricBlue.copy(alpha = 0.5f))
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("3:15 PM & Evening Top 3", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold)
                            Text(
                                scanMeta.scanSession,
                                style = MaterialTheme.typography.labelMedium,
                                color = ElectricBlue,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Surface(
                            color = BullishGreen.copy(alpha = 0.15f),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, BullishGreen.copy(alpha = 0.5f))
                        ) {
                            Text(
                                "ONLY TOP 3",
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = BullishGreen
                            )
                        }
                    }

                    Text(
                        scanMeta.nextOpenStrategy,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (scanMeta.scanTimeIst.isNotBlank() || scanStatus.lastScanTime.isNotBlank()) {
                        Text(
                            "Last Sync: ${scanMeta.scanTimeIst.ifBlank { scanStatus.lastScanTime }}",
                            style = MaterialTheme.typography.labelSmall,
                            color = GoldWarning,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(-1 to "All Stocks (2.7K)", 0 to "Nifty 500", 100 to "Nifty 100 (Fast)").forEach { (limit, label) ->
                            FilterChip(
                                selected = scanUniverseLimit == limit,
                                onClick = { if (!isOnDeviceScanning) scanUniverseLimit = limit },
                                label = { Text(label, fontSize = 11.sp) }
                            )
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (!isTriggering && !scanStatus.isScanning) {
                                    viewModel.triggerLiveScan { ok, err ->
                                        actionNote = if (ok) "Cloud scan requested." else "Cloud trigger note: ${err ?: "error"}"
                                    }
                                }
                                if (!isOnDeviceScanning) {
                                    scope.launch {
                                        isOnDeviceScanning = true
                                        val univLabel = when (scanUniverseLimit) {
                                            -1 -> "All Stocks (2.7K)"
                                            0 -> "Nifty 500"
                                            else -> "Nifty 100"
                                        }
                                        onDeviceProgress = "Scanning $univLabel BTST leaders…"
                                        try {
                                            val scanned = runFastOnDeviceBtstScan(context, scanUniverseLimit) { done, total ->
                                                onDeviceProgress = "Scanning $univLabel ($done/$total)…"
                                            }
                                            if (scanned.isNotEmpty()) {
                                                onDevicePicks = scanned
                                                actionNote = "On-device $univLabel scan complete (${scanned.size} stocks evaluated)."
                                            }
                                        } catch (e: Exception) {
                                            actionNote = "Fast scan error: ${e.localizedMessage ?: "network error"}"
                                        } finally {
                                            isOnDeviceScanning = false
                                        }
                                    }
                                }
                            },
                            enabled = !isOnDeviceScanning,
                            modifier = Modifier.weight(1f)
                        ) {
                            if (isOnDeviceScanning || scanStatus.isScanning) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                                Spacer(Modifier.width(8.dp))
                                Text(if (isOnDeviceScanning) onDeviceProgress else scanStatus.status, maxLines = 1, fontSize = 12.sp)
                            } else {
                                Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Run BTST Scan", fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    actionNote?.let { note ->
                        Text(note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }

        if (allScans is UiState.Loading && top3Picks.isEmpty() && !isOnDeviceScanning) {
            item {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(10.dp))
                        Text("Loading today's Top 3 BTST picks…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        } else if (top3Picks.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Text(
                        "No qualified picks loaded yet. Tap 'Run BTST Scan' above or wait for the automated 3:15 PM / evening IST scan.",
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            item {
                AiDeepDiveHeaderBanner(
                    totalEvaluated = refreshedItems.size,
                    shortlistedCount = top3Picks.size,
                    sourceName = if (onDevicePicks.isNotEmpty()) "Live 3:15 / On-Device Scanner" else scanMeta.scanSession
                )
            }

            items(top3Picks, key = { it.symbol }) { pick ->
                val rawItem = refreshedItems.firstOrNull { it.symbol.equals(pick.symbol, ignoreCase = true) }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AiDeepDivePickCard(
                        pick = pick,
                        onInspectTechnicals = rawItem?.let { { selectedInspectStock = it } }
                    )
                    OutlinedButton(
                        onClick = {
                            val plan = buildString {
                                appendLine("BTST #${pick.rank}: ${pick.symbol.removeSuffix(".NS")} (${pick.sector})")
                                appendLine("Action: Buy near 3:15 PM / Close (1/3 Capital Allocation) → Sell at Next 09:15 AM Market Open")
                                appendLine("Entry Zone: ${pick.entryZone} (CMP ₹${String.format(Locale.US, "%.2f", pick.currentPrice)})")
                                appendLine("Ref Target 1: ₹${String.format(Locale.US, "%.2f", pick.target1)} (+${String.format(Locale.US, "%.1f", pick.target1Pct)}%) | SL: ₹${String.format(Locale.US, "%.2f", pick.stopLoss)} (-${String.format(Locale.US, "%.1f", pick.stopLossPct)}%)")
                                appendLine("Score: ${pick.aiConvictionScore}/100 · ${pick.setupType}")
                            }.trim()
                            clipboard.setText(AnnotatedString(plan))
                            actionNote = "Copied ${pick.symbol.removeSuffix(".NS")} trade plan."
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Icon(Icons.Default.ContentCopy, null, Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy ${pick.symbol.removeSuffix(".NS")} Next-Open Plan", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

private suspend fun runFastOnDeviceBtstScan(
    context: android.content.Context,
    universeLimit: Int = 0,
    onProgress: (Int, Int) -> Unit
): List<StockScanItem> = withContext(Dispatchers.IO) {
    val universe = StockUniverseProvider.loadScannerUniverseAsync(context, universeLimit)
    val items = Collections.synchronizedList(mutableListOf<StockScanItem>())
    var done = 0
    val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    coroutineScope {
        universe.chunked(12).forEach { batch ->
            batch.map { stock ->
                async {
                    val candles = PlaybookScanner.fetchHistoryForPerformance(stock.symbol, 90)
                    done++
                    onProgress(done, universe.size)
                    if (candles.size < 55) return@async
                    val last = candles.last()
                    if (last.close < 50.0) return@async
                    val prev = candles[candles.lastIndex - 1]
                    val ema20Series = computeEmaSeries(candles.map { it.close }, 20)
                    val ema50Series = computeEmaSeries(candles.map { it.close }, 50)
                    val ema20 = ema20Series.last()
                    val avgVol = candles.dropLast(1).takeLast(20).map { it.volume.toDouble() }.average().coerceAtLeast(1.0)
                    if (avgVol * last.close < 10_000_000.0) return@async
                    val vol20Prev = candles.dropLast(1).takeLast(20).map { it.volume.toDouble() }.average()
                    val volRatio = last.volume / avgVol
                    val chgPct = ((last.close / prev.close) - 1.0) * 100.0
                    if (last.high <= last.low || (chgPct >= 4.7 && last.close >= last.high * 0.998)) return@async
                    val range = (last.high - last.low).coerceAtLeast(0.01)
                    val closeStrength = (last.close - last.low) / range
                    val symDisplay = if (stock.symbol.contains(".")) stock.symbol else "${stock.symbol}.NS"

                    // Exact Chartink EMA 20/50 Pullback Breakout check (+ Rs 50 floor)
                    val ema20Prev = ema20Series[candles.lastIndex - 1]
                    val ema50Prev = ema50Series[candles.lastIndex - 1]
                    val ema50SixAgo = ema50Series[candles.lastIndex - 6]
                    val max15High2Ago = candles.subList(candles.lastIndex - 16, candles.lastIndex - 1).maxOf { it.high }
                    val pullbackBreakout = ema20Prev > ema50Prev &&
                        ema50Prev > ema50SixAgo &&
                        prev.close >= ema50Prev &&
                        prev.close < ema20Prev &&
                        prev.low >= ema50Prev * 0.97 &&
                        max15High2Ago > ema20Prev * 1.03 &&
                        prev.close >= 20.0 &&
                        vol20Prev * prev.close >= 10_000_000.0 &&
                        prev.low <= prev.high * 0.99 &&
                        prev.low >= prev.high * 0.90 &&
                        last.close >= prev.high * 1.0005 &&
                        prev.low < last.close * 0.99 &&
                        prev.low >= last.close * 0.90

                    // Simple 14-bar RSI
                    val diffs = candles.takeLast(15).zipWithNext { a, b -> b.close - a.close }
                    val gains = diffs.filter { it > 0 }.sum() / 14.0
                    val losses = -diffs.filter { it < 0 }.sum() / 14.0
                    val rsi = if (losses == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + gains / losses)

                    var score = if (pullbackBreakout) 3 else 0
                    val signals = mutableListOf<String>()
                    if (pullbackBreakout) signals += "EMA20/50 pullback breakout above yesterday's high"
                    if (last.close > ema20) { score += 2; signals += "Above 20-DMA trend" }
                    if (closeStrength >= 0.65 && last.close > last.open) { score += 3; signals += "Strong close near high (${(closeStrength * 100).toInt()}%)" }
                    if (volRatio >= 1.3) { score += 2; signals += "Volume ${String.format(Locale.US, "%.1f", volRatio)}x avg" }
                    if (chgPct in 0.4..6.0) { score += 2; signals += "Clean +${String.format(Locale.US, "%.1f", chgPct)}% session gain" }
                    if (rsi in 50.0..70.0) { score += 1; signals += "RSI ${String.format(Locale.US, "%.0f", rsi)} sweet spot" }

                    val sl = last.close * 0.97
                    val target = last.close * 1.035
                    items.add(
                        StockScanItem(
                            symbol = symDisplay,
                            entry = last.close,
                            close = last.close,
                            changePct = chgPct,
                            volumeRatio = volRatio,
                            rsi14 = rsi,
                            pattern = if (pullbackBreakout) "EMA PULLBACK BTST" else "BTST NEXT-OPEN",
                            score = score.coerceAtMost(10),
                            signals = signals,
                            target2Pct = last.close * 1.02,
                            stopLoss = sl,
                            riskReward = (target - last.close) / (last.close - sl),
                            recommendation = if (pullbackBreakout || score >= 6) "BTST BUY · SELL NEXT OPEN" else "WATCH",
                            sector = stock.sector,
                            barDate = dateFmt.format(Date(last.time)),
                            targetPrice = target,
                            ema20 = ema20,
                            tradedVolume = last.volume,
                            averageVolume = avgVol.toLong(),
                            candlePattern = if (pullbackBreakout) "EMA20/50 Pullback Breakout" else if (closeStrength >= 0.7) "Strong BTST Close" else "Bullish Candle",
                            chartPattern = if (pullbackBreakout) "EMA20/50 Pullback Reclaim" else "On-Device 3:15 BTST",
                            analysisSide = if (pullbackBreakout || score >= 5) "Bullish" else "Mixed",
                            candles = candles.takeLast(25)
                        )
                    )
                }
            }.awaitAll()
        }
    }
    items.sortedWith(
        compareByDescending<StockScanItem> { it.score }
            .thenByDescending { it.candlePattern.contains("Pullback", ignoreCase = true) }
            .thenByDescending { it.volumeRatio }
            .thenByDescending { it.riskReward }
    )
}

private fun computeEmaSeries(values: List<Double>, period: Int): List<Double> {
    if (values.isEmpty()) return emptyList()
    val alpha = 2.0 / (period + 1)
    val result = MutableList(values.size) { values.first() }
    var ema = values.take(period.coerceAtMost(values.size)).average()
    for (i in values.indices) {
        ema = if (i < period) values.take(i + 1).average() else values[i] * alpha + ema * (1.0 - alpha)
        result[i] = ema
    }
    return result
}
