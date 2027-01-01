package com.Kunal.stock.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.Kunal.stock.data.EarlySetupCandidate
import com.Kunal.stock.data.PlaybookScanner
import com.Kunal.stock.data.PlaybookSignal
import com.Kunal.stock.data.StockScanItem
import com.Kunal.stock.data.StockScanPerformanceStore
import com.Kunal.stock.data.UnifiedHorizon
import com.Kunal.stock.data.UnifiedScannerSignal
import com.Kunal.stock.data.UiState
import com.Kunal.stock.data.longTermQualityChecks
import com.Kunal.stock.data.mergeScannerSignals
import com.Kunal.stock.data.selectHighConvictionSignals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UnifiedStockScannerScreen(viewModel: StockScanViewModel = viewModel()) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val allScans by viewModel.allScans.collectAsState()
    val scanStatus by viewModel.scanStatus.collectAsState()
    val isTriggering by viewModel.isTriggering.collectAsState()
    val scope = rememberCoroutineScope()

    var playbookSignals by remember { mutableStateOf<List<PlaybookSignal>>(emptyList()) }
    var earlyCandidates by remember { mutableStateOf<List<EarlySetupCandidate>>(emptyList()) }
    var isChartLinkScanning by remember { mutableStateOf(false) }
    var chartLinkProgress by remember { mutableIntStateOf(0) }
    var chartLinkTotal by remember { mutableIntStateOf(0) }
    var chartLinkSymbol by remember { mutableStateOf("") }
    var chartLinkMessage by remember { mutableStateOf("Run the combined scan to refresh ChartLink signals.") }
    var liveScanMessage by remember { mutableStateOf("Live scanner is ready.") }
    var universeLimit by rememberSaveable { mutableIntStateOf(50) }
    var selectedHorizon by rememberSaveable { mutableStateOf("ALL") }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var trafficMode by rememberSaveable { mutableStateOf("INFO") }
    var capitalInput by rememberSaveable { mutableStateOf("1000000") }
    var longTermFilter by rememberSaveable { mutableStateOf("ALL") }
    var livePrices by remember { mutableStateOf<Map<String, Double>>(emptyMap()) }
    var marketTrend by remember { mutableStateOf<com.Kunal.stock.data.MarketTrendContext?>(null) }
    var marketTrendError by remember { mutableStateOf<String?>(null) }
    val performanceStore = remember(context) { StockScanPerformanceStore(context.applicationContext) }

    DisposableEffect(performanceStore) {
        onDispose { performanceStore.close() }
    }

    LaunchedEffect(allScans) {
        val items = (allScans as? UiState.Success<*>)?.data
            .let { it as? List<*> }
            ?.filterIsInstance<StockScanItem>()
            .orEmpty()
        if (items.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                runCatching { performanceStore.recordSnapshot(items) }
            }
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            val prices = LivePriceFetcher.fetchPrices(
                listOf("NIFTY", "INDIAVIX", "TRENT", "BEL", "HAL", "TITAN", "TCS", "PIDILITIND")
            )
            if (prices.isNotEmpty()) livePrices = livePrices + prices
            delay(15_000)
        }
    }

    LaunchedEffect(Unit) {
        try {
            marketTrend = withContext(Dispatchers.IO) { PlaybookScanner.fetchMarketTrend() }
            if (marketTrend == null) {
                marketTrendError = "Nifty daily history is unavailable; traffic sizing is withheld."
            }
        } catch (e: Exception) {
            marketTrendError = e.localizedMessage ?: "Nifty market history is unavailable."
        }
    }

    val totalCapital = capitalInput.toDoubleOrNull()?.takeIf { it > 0.0 } ?: 1_000_000.0
    val currentNifty = livePrices["NIFTY"]
    val currentVix = livePrices["INDIAVIX"]
    val trend = marketTrend
    val trafficRegime = if (currentNifty != null && currentVix != null && trend != null) {
        calculateTrafficPlannerRegime(
            niftyPrice = currentNifty,
            niftySma50 = trend.sma50,
            niftySma200 = trend.sma200,
            vixValue = currentVix,
            breadthPct = null,
            trafficMode = trafficMode,
            totalCapital = totalCapital
        )
    } else {
        null
    }

    val longTermUniverse = remember(livePrices) { longTermCompounderUniverse(livePrices) }
    val longTermStocks = remember(longTermUniverse, longTermFilter) {
        when (longTermFilter) {
            "QUALIFIED" -> longTermUniverse.filter { it.qualityPassed }
            "TRANCHE_1" -> longTermUniverse.filter { it.trancheTiming == "BUY TRANCHE 1" }
            else -> longTermUniverse
        }
    }

    val liveItems = (allScans as? UiState.Success)?.data.orEmpty()
    val unifiedSignals = remember(liveItems, playbookSignals, earlyCandidates, longTermStocks) {
        val candidates = buildList {
            addAll(mergeScannerSignals(liveItems, playbookSignals, earlyCandidates))
            longTermStocks.forEach { stock ->
                val checks = longTermQualityChecks(
                    qualityPassed = stock.qualityPassed,
                    roce5Yr = stock.roce5Yr,
                    roceMin = stock.roceMin,
                    salesGrowth = stock.salesGrowth,
                    patGrowth = stock.patGrowth,
                    debtEquity = stock.debtEquity,
                    cfoPat = stock.cfoPat
                )
                add(
                    UnifiedScannerSignal(
                        id = "long-term:${stock.symbol}",
                        symbol = stock.symbol,
                        sector = stock.sector,
                        horizon = UnifiedHorizon.LONG_TERM,
                        source = "Long-Term Quality Gate",
                        setup = stock.trancheTiming,
                        action = if (stock.qualityPassed) stock.trancheTiming else "WATCH",
                        price = stock.currentPrice,
                        score = stock.score,
                        summary = "Curated fundamental snapshot · 5Y ROCE ${stock.roce5Yr}% · Sales growth ${stock.salesGrowth}% · verify latest filings",
                        qualityChecksMet = checks
                    )
                )
            }
        }
        selectHighConvictionSignals(candidates, maxPerHorizon = 5)
    }

    val sizedSignals = remember(unifiedSignals, trafficRegime, livePrices) {
        unifiedSignals.map { signal ->
            val cleanSym = signal.symbol.removeSuffix(".NS").uppercase()
            val refreshedPrice = livePrices[signal.symbol] ?: livePrices[cleanSym] ?: signal.price
            val stopDistance = refreshedPrice - signal.stopLoss
            val riskBudget = trafficRegime?.riskPerTrade ?: 0.0
            val updated = if (refreshedPrice > 0.0 && refreshedPrice != signal.price) {
                signal.copy(price = refreshedPrice)
            } else signal
            if (riskBudget > 0.0 && stopDistance > 0.0 && updated.horizon != UnifiedHorizon.LONG_TERM) {
                val shares = kotlin.math.floor(riskBudget / stopDistance).toInt()
                if (shares > 0) {
                    updated.copy(
                        summary = "${updated.summary} · Planner: $shares shares, ₹${"%,.0f".format(shares * updated.price)} allocation, ₹${"%,.0f".format(shares * stopDistance)} risk"
                    )
                } else {
                    updated
                }
            } else {
                updated
            }
        }
    }

    LaunchedEffect(unifiedSignals) {
        val baseTickers = listOf("NIFTY", "INDIAVIX", "TRENT", "BEL", "HAL", "TITAN", "TCS", "PIDILITIND")
        val signalTickers = unifiedSignals.map { it.symbol.removeSuffix(".NS").uppercase() }.distinct()
        val combinedTickers = (baseTickers + signalTickers).distinct().take(40)
        if (combinedTickers.isNotEmpty()) {
            val fresh = LivePriceFetcher.fetchPrices(combinedTickers)
            if (fresh.isNotEmpty()) livePrices = livePrices + fresh
        }
    }

    val filteredSignals = remember(sizedSignals, selectedHorizon, searchQuery) {
        sizedSignals.filter { signal ->
            (selectedHorizon == "ALL" || signal.horizon.name == selectedHorizon) &&
                (searchQuery.isBlank() ||
                    signal.symbol.contains(searchQuery, ignoreCase = true) ||
                    signal.sector.contains(searchQuery, ignoreCase = true) ||
                    signal.source.contains(searchQuery, ignoreCase = true))
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Column {
                Text("One Scanner · All Horizons", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
                Text(
                    "One run combines Live Scanner and ChartLink. Traffic Planner sizes qualified setups; Long-Term candidates use a separate quality gate.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Minimum quality checks: Intraday 4/5 · Swing 3/5 · Positional 4/5 · Long-Term 5/5. No return is guaranteed; confirm price action.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(50 to "Nifty 50", 100 to "Nifty 100", 0 to "Nifty 500").forEach { (limit, label) ->
                        FilterChip(
                            selected = universeLimit == limit,
                            onClick = { if (!isChartLinkScanning) universeLimit = limit },
                            label = { Text(label) }
                        )
                    }
                }
                Button(
                    onClick = {
                        if (!isTriggering && !scanStatus.isScanning) {
                            viewModel.triggerLiveScan { success, error ->
                                liveScanMessage = if (success) {
                                    "Live scan started; results will stream in as they arrive."
                                } else {
                                    "Live scan failed: ${error ?: "unknown error"}"
                                }
                            }
                        }
                        if (!isChartLinkScanning) {
                            scope.launch {
                                isChartLinkScanning = true
                                chartLinkProgress = 0
                                chartLinkTotal = 0
                                chartLinkSymbol = ""
                                chartLinkMessage = "ChartLink scan running..."
                                try {
                                    val result = PlaybookScanner.scan(
                                        context = context,
                                        niftyAbove200 = marketTrend?.above200,
                                        universeLimit = universeLimit
                                    ) { progress, total, symbol ->
                                        chartLinkProgress = progress
                                        chartLinkTotal = total
                                        chartLinkSymbol = symbol
                                    }
                                    playbookSignals = result.signals
                                    earlyCandidates = result.earlyCandidates
                                    PlaybookScanner.saveSignals(
                                        context,
                                        result.signals.filter { it.aiAction == "BUY" }
                                    )
                                    chartLinkMessage =
                                        "ChartLink complete: ${result.signals.size} setup signals, " +
                                            "${result.earlyCandidates.size} early watches; " +
                                            "history available for ${result.usableHistorySymbols}/${result.universeSize} constituents."
                                } catch (e: Exception) {
                                    chartLinkMessage = "ChartLink scan failed: ${e.localizedMessage ?: e.javaClass.simpleName}"
                                } finally {
                                    isChartLinkScanning = false
                                }
                            }
                        }
                    },
                    enabled = !isChartLinkScanning && (!isTriggering && !scanStatus.isScanning),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isChartLinkScanning || isTriggering || scanStatus.isScanning) {
                        CircularProgressIndicator(modifier = Modifier.width(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    } else {
                        androidx.compose.material3.Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (isChartLinkScanning || scanStatus.isScanning) "Scanning..." else "Run Combined Scan")
                }
                Text(liveScanMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    if (isChartLinkScanning) "ChartLink: $chartLinkSymbol ($chartLinkProgress / $chartLinkTotal)"
                    else chartLinkMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            TrafficPlannerSummaryCard(
                trafficMode = trafficMode,
                onTrafficModeChange = { trafficMode = it },
                capitalInput = capitalInput,
                onCapitalChange = { capitalInput = it },
                niftyPrice = currentNifty,
                vixValue = currentVix,
                marketTrend = trend,
                regime = trafficRegime,
                error = marketTrendError
            )
        }

        item {
            Column {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Search symbol, sector, or source") },
                    singleLine = true
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "ALL" to "All",
                        "INTRADAY" to "Intraday",
                        "SWING" to "Swing",
                        "POSITIONAL" to "Positional",
                        "LONG_TERM" to "Long-Term"
                    ).forEach { (key, label) ->
                        FilterChip(
                            selected = selectedHorizon == key,
                            onClick = { selectedHorizon = key },
                            label = { Text(label) }
                        )
                    }
                }
                Text(
                    "${filteredSignals.size} candidates · live, ChartLink, planner, and long-term sources",
                    modifier = Modifier.padding(top = 5.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Long-Term quality gate: 5/5 checks required · ${longTermUniverse.count {
                        longTermQualityChecks(
                            it.qualityPassed,
                            it.roce5Yr,
                            it.roceMin,
                            it.salesGrowth,
                            it.patGrowth,
                            it.debtEquity,
                            it.cfoPat
                        ) == 5
                    }}/${longTermUniverse.size} pass",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "ALL" to "All Compounders",
                        "QUALIFIED" to "Quality Pass",
                        "TRANCHE_1" to "Buy Tranche 1"
                    ).forEach { (key, label) ->
                        FilterChip(
                            selected = longTermFilter == key,
                            onClick = { longTermFilter = key },
                            label = { Text(label) }
                        )
                    }
                }
            }
        }

        if (allScans is UiState.Loading) {
            item {
                Text("Connecting to Live Scanner results…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else if (allScans is UiState.Error) {
            item {
                Text(
                    "Live Scanner unavailable: ${(allScans as UiState.Error).message}",
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        if (filteredSignals.isEmpty()) {
            item {
                Text(
                    "No candidates match this horizon yet. Run the combined scan or change the filter.",
                    modifier = Modifier.padding(vertical = 18.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(filteredSignals, key = { it.id }) { signal ->
                UnifiedSignalCard(
                    signal = signal,
                    longTermStock = longTermStocks.firstOrNull {
                        signal.horizon == UnifiedHorizon.LONG_TERM && it.symbol == signal.symbol
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TrafficPlannerSummaryCard(
    trafficMode: String,
    onTrafficModeChange: (String) -> Unit,
    capitalInput: String,
    onCapitalChange: (String) -> Unit,
    niftyPrice: Double?,
    vixValue: Double?,
    marketTrend: com.Kunal.stock.data.MarketTrendContext?,
    regime: TrafficPlannerRegime?,
    error: String?
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = regime?.stateBackground ?: MaterialTheme.colorScheme.surfaceVariant
        ),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = regime?.let { "Traffic Planner · STATE ${it.stateNum}: ${it.colorName}" } ?: "Traffic Planner · Market data loading",
                color = Color.White,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = regime?.stateDesc ?: error ?: "Waiting for live Nifty, VIX, and daily moving-average data. Planner sizing stays unavailable until then.",
                color = Color.White,
                style = MaterialTheme.typography.bodySmall
            )
            if (niftyPrice != null && vixValue != null) {
                val trendData = marketTrend
                if (trendData != null) {
                    Text(
                        "Nifty ${"%,.1f".format(niftyPrice)} · 50-DMA ${"%,.1f".format(trendData.sma50)} · 200-DMA ${"%,.1f".format(trendData.sma200)} · VIX ${"%.1f".format(vixValue)} · Risk / trade ₹${"%,.0f".format(regime?.riskPerTrade ?: 0.0)}",
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "5-session Nifty move ${"%.1f".format(trendData.change5dPct)}% · Panic ${if (regime?.isPanic == true) "ACTIVE" else "OFF"} · Breadth unavailable",
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = trafficMode == "INFO",
                    onClick = { onTrafficModeChange("INFO") },
                    label = { Text("Info sizing") }
                )
                FilterChip(
                    selected = trafficMode == "STRICT",
                    onClick = { onTrafficModeChange("STRICT") },
                    label = { Text("Strict sizing") }
                )
                OutlinedTextField(
                    value = capitalInput,
                    onValueChange = { if (it.all(Char::isDigit)) onCapitalChange(it) },
                    modifier = Modifier.width(150.dp),
                    label = { Text("Capital ₹") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
            }
            Text(
                "Planner reference: 10 slots · max 4 Swing / 6 Positional · max 2 per sector · 3 new picks per scan · 8% stop (slot usage is not live)",
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun UnifiedSignalCard(signal: UnifiedScannerSignal, longTermStock: LongTermStockItem? = null) {
    var expanded by rememberSaveable(signal.id) { mutableStateOf(false) }
    val signalColor = when (signal.action.uppercase()) {
        "BUY", "BUY TRANCHE 1", "PLAN" -> Color(0xFF2E7D32)
        "SKIP", "WAIT" -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.primary
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f)),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .then(if (longTermStock != null) Modifier.clickable { expanded = !expanded } else Modifier)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(signal.symbol, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold)
                    Text("${signal.source} · ${signal.sector}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    signal.horizon.label,
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(signal.action, color = signalColor, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                Text(signal.setup, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            Text(
                "Price ₹${"%,.2f".format(signal.price)} · Quality checks ${signal.qualityChecksMet}/5 (minimum ${signal.horizon.minimumQualityChecks}/5)",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (signal.stopLoss > 0.0 || signal.target > 0.0) {
                Text(
                    listOfNotNull(
                        signal.stopLoss.takeIf { it > 0.0 }?.let { "Stop ₹${"%,.2f".format(it)}" },
                        signal.target.takeIf { it > 0.0 }?.let { "Target / pivot ₹${"%,.2f".format(it)}" }
                    ).joinToString(" · "),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (signal.summary.isNotBlank()) {
                Text(signal.summary, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (longTermStock != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("5-Yr ROCE", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("${longTermStock.roce5Yr}% (min ${longTermStock.roceMin}%)", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("3-Yr Sales/PAT", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("+${longTermStock.salesGrowth}% / +${longTermStock.patGrowth}%", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Debt/Equity · CFO/PAT", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("${longTermStock.debtEquity} · ${(longTermStock.cfoPat * 100).toInt()}%", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                }
                AnimatedVisibility(visible = expanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("Bull case: ${longTermStock.bullCase}", fontSize = 11.sp)
                        Text("Bear case: ${longTermStock.bearCase}", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                        Text("Forensic check: ${longTermStock.forensicNote}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Text(
                    if (expanded) "Tap to collapse research details" else "Tap for bull case, bear case, and forensic notes",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
