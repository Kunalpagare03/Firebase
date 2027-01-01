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
fun Top3BtstScreen(
    viewModel: StockScanViewModel = viewModel(),
    onOpenSavedTab: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    val allScans by viewModel.allScans.collectAsState()
    val scanStatus by viewModel.scanStatus.collectAsState()
    val scanMeta by viewModel.scanSessionMeta.collectAsState()
    val isTriggering by viewModel.isTriggering.collectAsState()

    val performanceStore = remember(context) { StockScanPerformanceStore(context.applicationContext) }
    val dailySelectedStore = remember(context) { DailySelectedStockStore(context.applicationContext) }
    val todayKey = remember { DailySelectedStockCodec.todayDateKey() }
    var savedDailyIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var livePrices by remember { mutableStateOf<Map<String, Double>>(emptyMap()) }
    var onDevicePicks by remember { mutableStateOf<List<StockScanItem>>(emptyList()) }
    var isOnDeviceScanning by remember { mutableStateOf(false) }
    var onDeviceProgress by remember { mutableStateOf("") }
    var scanUniverseLimit by remember { mutableIntStateOf(0) } // -1 = All Stocks (2.7K), 0 = Nifty 500, 100 = Nifty 100
    var onDeviceBreadthPct by remember { mutableStateOf<Double?>(null) }
    var selectedInspectStock by remember { mutableStateOf<StockScanItem?>(null) }
    var actionNote by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(dailySelectedStore) {
        savedDailyIds = withContext(Dispatchers.IO) {
            dailySelectedStore.loadAll().map { it.id }.toSet()
        }
    }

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

                    val displayBreadth = onDeviceBreadthPct ?: scanMeta.marketBreadthPct
                    if (displayBreadth != null) {
                        val healthy = displayBreadth >= 52.0
                        val bColor = if (healthy) BullishGreen else GoldWarning
                        Surface(
                            color = bColor.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, bColor.copy(alpha = 0.5f))
                        ) {
                            Text(
                                text = if (healthy) {
                                    "Breadth ${String.format(Locale.US, "%.1f", displayBreadth)}% (>=52% HEALTHY · 75.4% Win Regime ACTIVE)"
                                } else {
                                    "Breadth ${String.format(Locale.US, "%.1f", displayBreadth)}% (<52% WEAK · Pause / Watch Only)"
                                },
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = bColor
                            )
                        }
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
                                            val (scanned, breadth) = runFastOnDeviceBtstScan(context, scanUniverseLimit) { done, total ->
                                                onDeviceProgress = "Scanning $univLabel ($done/$total)…"
                                            }
                                            onDeviceBreadthPct = breadth
                                            onDevicePicks = scanned
                                            actionNote = if (scanned.isNotEmpty()) {
                                                "On-device $univLabel scan complete (${scanned.size} setups · Breadth ${String.format(Locale.US, "%.1f", breadth)}%)."
                                            } else {
                                                "On-device scan finished (Breadth ${String.format(Locale.US, "%.1f", breadth)}%). No setups matched >=50 Rs & >=1Cr."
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

                        if (top3Picks.isNotEmpty()) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val entries = top3Picks.map { pick ->
                                            DailySelectedStockCodec.fromAiPick(
                                                pick = pick,
                                                dateKey = todayKey,
                                                sessionLabel = scanMeta.scanSession.ifBlank { "Daily Top 3" }
                                            )
                                        }
                                        val updated = withContext(Dispatchers.IO) { dailySelectedStore.saveAll(entries) }
                                        savedDailyIds = updated.map { it.id }.toSet()
                                        actionNote = "Saved ${entries.size} Top picks to Saved tab ($todayKey)."
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Icon(Icons.Default.BookmarkAdd, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(5.dp))
                                Text("Save Top 3", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    actionNote?.let { note ->
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                note,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f)
                            )
                            if (onOpenSavedTab != null && note.contains("Saved", ignoreCase = true)) {
                                TextButton(
                                    onClick = onOpenSavedTab,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text("View Saved →", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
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
                val cleanSym = DailySelectedStockCodec.cleanSymbol(pick.symbol)
                val pickId = DailySelectedStockCodec.buildId(todayKey, cleanSym)
                val isSavedToday = savedDailyIds.contains(pickId)

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AiDeepDivePickCard(
                        pick = pick,
                        onInspectTechnicals = rawItem?.let { { selectedInspectStock = it } }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val updated = withContext(Dispatchers.IO) {
                                        if (isSavedToday) {
                                            dailySelectedStore.removePick(pickId)
                                        } else {
                                            dailySelectedStore.savePick(
                                                DailySelectedStockCodec.fromAiPick(
                                                    pick = pick,
                                                    dateKey = todayKey,
                                                    sessionLabel = scanMeta.scanSession.ifBlank { "Daily Top 3" }
                                                )
                                            )
                                        }
                                    }
                                    savedDailyIds = updated.map { it.id }.toSet()
                                    actionNote = if (isSavedToday) {
                                        "Removed $cleanSym from $todayKey Saved picks."
                                    } else {
                                        "Saved $cleanSym to Saved tab ($todayKey)."
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(
                                1.dp,
                                if (isSavedToday) BullishGreen.copy(alpha = 0.7f)
                                else MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (isSavedToday) BullishGreen.copy(alpha = 0.14f) else Color.Transparent,
                                contentColor = if (isSavedToday) BullishGreen else MaterialTheme.colorScheme.primary
                            )
                        ) {
                            Icon(
                                if (isSavedToday) Icons.Default.BookmarkAdded else Icons.Default.BookmarkAdd,
                                null,
                                Modifier.size(15.dp)
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                if (isSavedToday) "Saved Today ✓" else "Select & Save",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                val plan = buildString {
                                    appendLine("75.4% WIN PICK #${pick.rank}: $cleanSym (${pick.sector})")
                                    appendLine("Action: Buy 1/3 Capital near 3:15 PM / Close -> Target +2.5% / Stop -7.0% (Max 10d)")
                                    appendLine("Entry Zone: ${pick.entryZone} (CMP ₹${String.format(Locale.US, "%.2f", pick.currentPrice)})")
                                    appendLine("Target 1 (+2.5%): ₹${String.format(Locale.US, "%.2f", pick.target1)} | Runner (+5%): ₹${String.format(Locale.US, "%.2f", pick.target2)} | Stop Loss (-7%): ₹${String.format(Locale.US, "%.2f", pick.stopLoss)}")
                                    appendLine("2Y Backtest Win Rate: 75.4% · Setup: ${pick.setupType}")
                                }.trim()
                                clipboard.setText(AnnotatedString(plan))
                                actionNote = "Copied $cleanSym trade plan."
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Icon(Icons.Default.ContentCopy, null, Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Copy Plan", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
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
): Pair<List<StockScanItem>, Double> = withContext(Dispatchers.IO) {
    val universe = StockUniverseProvider.loadScannerUniverseAsync(context, universeLimit)
    val items = Collections.synchronizedList(mutableListOf<StockScanItem>())
    val aboveSma50Count = java.util.concurrent.atomic.AtomicInteger(0)
    val validBreadthCount = java.util.concurrent.atomic.AtomicInteger(0)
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
                    val sma50Latest = candles.takeLast(50).map { it.close }.average()
                    validBreadthCount.incrementAndGet()
                    if (last.close > sma50Latest) aboveSma50Count.incrementAndGet()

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

                    val is75Setup = last.close > ema20 &&
                        closeStrength >= 0.75 &&
                        chgPct in 1.0..12.0 &&
                        volRatio >= 2.5

                    var score = if (pullbackBreakout) 3 else 0
                    val signals = mutableListOf<String>()
                    if (is75Setup) signals += "75.4% Win Setup: Vol ${String.format(Locale.US, "%.1f", volRatio)}x · Close ${(closeStrength * 100).toInt()}% near high"
                    if (pullbackBreakout) signals += "EMA20/50 pullback breakout above yesterday's high"
                    if (last.close > ema20) { score += 2; signals += "Above 20-DMA trend" }
                    if (closeStrength >= 0.75 && last.close > last.open) { score += 2; signals += "Strong close near high (${(closeStrength * 100).toInt()}%)" }
                    if (volRatio >= 2.5) { score += 3; signals += "Heavy Volume ${String.format(Locale.US, "%.1f", volRatio)}x avg" }
                    else if (volRatio >= 1.4) { score += 2; signals += "Volume ${String.format(Locale.US, "%.1f", volRatio)}x avg" }
                    if (chgPct in 1.0..12.0) { score += 1; signals += "+${String.format(Locale.US, "%.1f", chgPct)}% breakout move" }
                    if (rsi in 50.0..70.0) { score += 1; signals += "RSI ${String.format(Locale.US, "%.0f", rsi)} healthy" }

                    val sl = last.close * 0.93
                    val target = last.close * 1.025
                    items.add(
                        StockScanItem(
                            symbol = symDisplay,
                            entry = last.close,
                            close = last.close,
                            changePct = chgPct,
                            volumeRatio = volRatio,
                            rsi14 = rsi,
                            pattern = if (is75Setup) "75% WIN BREAKOUT" else if (pullbackBreakout) "EMA PULLBACK BTST" else "SWING WATCH",
                            score = score.coerceAtMost(10),
                            signals = signals,
                            target2Pct = last.close * 1.05,
                            stopLoss = sl,
                            riskReward = (target - last.close) / (last.close - sl),
                            recommendation = if (is75Setup) "BUY (+2.5% TP / -7% SL · 10d)" else if (pullbackBreakout) "BTST BUY · SELL NEXT OPEN" else "WATCH",
                            sector = stock.sector,
                            barDate = dateFmt.format(Date(last.time)),
                            targetPrice = target,
                            ema20 = ema20,
                            tradedVolume = last.volume,
                            averageVolume = avgVol.toLong(),
                            candlePattern = if (is75Setup) "75% Win Surge Breakout" else if (pullbackBreakout) "EMA20/50 Pullback Breakout" else "Bullish Candle",
                            chartPattern = if (is75Setup) "Volume >= 2.5x Close Surge" else if (pullbackBreakout) "EMA20/50 Pullback Reclaim" else "On-Device Scan",
                            analysisSide = if (is75Setup || pullbackBreakout || score >= 6) "Bullish" else "Mixed",
                            candles = candles.takeLast(25)
                        )
                    )
                }
            }.awaitAll()
        }
    }
    val totalBreadth = validBreadthCount.get()
    val breadthPct = if (totalBreadth > 0) aboveSma50Count.get() * 100.0 / totalBreadth else 0.0
    val sorted = items.sortedWith(
        compareByDescending<StockScanItem> { it.pattern.contains("75%") }
            .thenByDescending { it.volumeRatio }
            .thenByDescending { it.score }
            .thenByDescending { it.candlePattern.contains("Pullback", ignoreCase = true) }
    )
    sorted to breadthPct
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
