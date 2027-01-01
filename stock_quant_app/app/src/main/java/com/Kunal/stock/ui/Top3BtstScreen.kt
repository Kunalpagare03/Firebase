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
                                        onDeviceProgress = "Scanning Nifty 50 BTST leaders…"
                                        try {
                                            val scanned = runFastOnDeviceBtstScan(context) { done, total ->
                                                onDeviceProgress = "Scanning Nifty 50 ($done/$total)…"
                                            }
                                            if (scanned.isNotEmpty()) {
                                                onDevicePicks = scanned
                                                actionNote = "On-device scan complete (${scanned.size} stocks evaluated)."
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
                                appendLine("Buy / Entry: ${pick.entryZone} (CMP ₹${String.format(Locale.US, "%.2f", pick.currentPrice)})")
                                appendLine("Sell Next Open / T1: ₹${String.format(Locale.US, "%.2f", pick.target1)} (+${String.format(Locale.US, "%.1f", pick.target1Pct)}%) | T2: ₹${String.format(Locale.US, "%.2f", pick.target2)}")
                                appendLine("Stop Loss: ₹${String.format(Locale.US, "%.2f", pick.stopLoss)} (-${String.format(Locale.US, "%.1f", pick.stopLossPct)}%) · R:R ${pick.riskRewardRatio}")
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
    onProgress: (Int, Int) -> Unit
): List<StockScanItem> = withContext(Dispatchers.IO) {
    val universe = StockUniverseProvider.loadScannerUniverseAsync(context, 50)
    val items = Collections.synchronizedList(mutableListOf<StockScanItem>())
    var done = 0
    val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    coroutineScope {
        universe.chunked(10).forEach { batch ->
            batch.map { stock ->
                async {
                    val candles = PlaybookScanner.fetchHistoryForPerformance(stock.symbol, 90)
                    done++
                    onProgress(done, universe.size)
                    if (candles.size < 25) return@async
                    val last = candles.last()
                    if (last.close < 50.0) return@async
                    val prev = candles[candles.lastIndex - 1]
                    val ema20 = candles.takeLast(20).map { it.close }.average()
                    val avgVol = candles.dropLast(1).takeLast(20).map { it.volume.toDouble() }.average().coerceAtLeast(1.0)
                    val volRatio = last.volume / avgVol
                    val chgPct = ((last.close / prev.close) - 1.0) * 100.0
                    val range = (last.high - last.low).coerceAtLeast(0.01)
                    val closeStrength = (last.close - last.low) / range

                    // Simple 14-bar RSI
                    val diffs = candles.takeLast(15).zipWithNext { a, b -> b.close - a.close }
                    val gains = diffs.filter { it > 0 }.sum() / 14.0
                    val losses = -diffs.filter { it < 0 }.sum() / 14.0
                    val rsi = if (losses == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + gains / losses)

                    var score = 0
                    val signals = mutableListOf<String>()
                    if (last.close > ema20) { score += 2; signals += "Above 20-DMA trend" }
                    if (closeStrength >= 0.65 && last.close > last.open) { score += 3; signals += "Strong close near high (${(closeStrength * 100).toInt()}%)" }
                    if (volRatio >= 1.3) { score += 2; signals += "Volume ${String.format(Locale.US, "%.1f", volRatio)}x avg" }
                    if (chgPct in 0.4..6.0) { score += 2; signals += "Clean +${String.format(Locale.US, "%.1f", chgPct)}% session gain" }
                    if (rsi in 50.0..70.0) { score += 1; signals += "RSI ${String.format(Locale.US, "%.0f", rsi)} sweet spot" }

                    val sl = last.close * 0.97
                    val target = last.close * 1.035
                    items.add(
                        StockScanItem(
                            symbol = "${stock.symbol}.NS",
                            entry = last.close,
                            close = last.close,
                            changePct = chgPct,
                            volumeRatio = volRatio,
                            rsi14 = rsi,
                            pattern = "BTST NEXT-OPEN",
                            score = score,
                            signals = signals,
                            target2Pct = last.close * 1.02,
                            stopLoss = sl,
                            riskReward = (target - last.close) / (last.close - sl),
                            recommendation = if (score >= 6) "BTST BUY · SELL NEXT OPEN" else "WATCH",
                            sector = stock.sector,
                            barDate = dateFmt.format(Date(last.time)),
                            targetPrice = target,
                            ema20 = ema20,
                            tradedVolume = last.volume,
                            averageVolume = avgVol.toLong(),
                            candlePattern = if (closeStrength >= 0.7) "Strong BTST Close" else "Bullish Candle",
                            chartPattern = "On-Device 3:15 BTST",
                            analysisSide = if (score >= 5) "Bullish" else "Mixed",
                            candles = candles.takeLast(25)
                        )
                    )
                }
            }.awaitAll()
        }
    }
    items.sortedByDescending { it.score }
}
