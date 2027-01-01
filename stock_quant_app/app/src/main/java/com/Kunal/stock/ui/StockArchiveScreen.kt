package com.Kunal.stock.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.Kunal.stock.data.*
import com.Kunal.stock.ui.theme.BearishRed
import com.Kunal.stock.ui.theme.BullishGreen
import com.Kunal.stock.ui.theme.ElectricBlue
import com.Kunal.stock.ui.theme.GoldWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StockArchiveScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val performanceStore = remember(context) { StockScanPerformanceStore(context.applicationContext) }
    var records by remember { mutableStateOf<List<StockScanPerformanceRecord>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var refreshingId by remember { mutableStateOf<String?>(null) }
    var refreshingAll by remember { mutableStateOf(false) }

    LaunchedEffect(performanceStore, searchQuery) {
        records = withContext(Dispatchers.IO) { performanceStore.loadRecords(searchQuery) }
    }
    DisposableEffect(performanceStore) {
        onDispose { performanceStore.close() }
    }

    val sdf = remember { SimpleDateFormat("dd-MMM-yyyy", Locale.getDefault()) }
    val groupedByDay = remember(records) { records.groupBy { sdf.format(Date(it.signalDay)) } }
    var collapsedDays by remember { mutableStateOf<Set<String>>(emptySet()) }

    val totalTargets = records.count { r -> r.horizons.any { it.outcome == StockReturnOutcome.TARGET_HIT } }
    val totalStops = records.count { r -> r.horizons.any { it.outcome == StockReturnOutcome.STOP_HIT } }
    val totalTracking = records.count { r ->
        r.horizons.any { it.outcome == StockReturnOutcome.TRACKING || it.outcome == StockReturnOutcome.WAITING }
    }
    val totalResolved = totalTargets + totalStops
    val winRate = if (totalResolved > 0) (totalTargets * 100.0 / totalResolved) else 0.0

    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Backtest Scorecard Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("BTST & Swing Archive Scorecard", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                        Text("${records.size} archived picks · tracks Target vs Stop hits", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(
                        onClick = {
                            if (!refreshingAll) {
                                scope.launch {
                                    refreshingAll = true
                                    try {
                                        val symbols = records.map { it.symbol }.distinct().take(25)
                                        withContext(Dispatchers.IO) {
                                            symbols.forEach { sym ->
                                                val candles = PlaybookScanner.fetchHistoryForPerformance(sym, 60)
                                                if (candles.isNotEmpty()) {
                                                    performanceStore.recordPriceHistory(sym, candles, searchQuery)
                                                }
                                            }
                                        }
                                        records = withContext(Dispatchers.IO) { performanceStore.loadRecords(searchQuery) }
                                    } finally {
                                        refreshingAll = false
                                    }
                                }
                            }
                        },
                        enabled = !refreshingAll && records.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        if (refreshingAll) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                            Text("Syncing…", fontSize = 11.sp)
                        } else {
                            Icon(Icons.Default.Refresh, null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Verify Outcomes", fontSize = 11.sp)
                        }
                    }
                }
                Divider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    ArchiveStat("Target Hit", "$totalTargets", BullishGreen)
                    ArchiveStat("SL Hit", "$totalStops", BearishRed)
                    ArchiveStat("Tracking", "$totalTracking", ElectricBlue)
                    ArchiveStat("Win Rate", if (totalResolved > 0) "${String.format(Locale.US, "%.1f", winRate)}%" else "—", if (winRate >= 50.0) BullishGreen else GoldWarning)
                }
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("Search archived stock symbol or sector…") },
            leadingIcon = { Icon(Icons.Default.Search, null, modifier = Modifier.size(18.dp)) },
            shape = RoundedCornerShape(10.dp)
        )

        if (records.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (searchQuery.isBlank()) "No Top-3 BTST picks archived yet. Picks from the 3:15 PM / evening scan save here automatically."
                    else "No archived records match '$searchQuery'.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                groupedByDay.forEach { (dayDate, dayRecords) ->
                    val isOpen = !collapsedDays.contains(dayDate)
                    val dayTargets = dayRecords.count { r -> r.horizons.any { it.outcome == StockReturnOutcome.TARGET_HIT } }
                    val dayStops = dayRecords.count { r -> r.horizons.any { it.outcome == StockReturnOutcome.STOP_HIT } }

                    item(key = "day-$dayDate") {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, if (isOpen) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth().clickable {
                                collapsedDays = if (isOpen) collapsedDays + dayDate else collapsedDays - dayDate
                            }
                        ) {
                            Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(if (isOpen) Icons.Default.FolderOpen else Icons.Default.Folder, null, tint = ElectricBlue, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("$dayDate (${dayRecords.size})", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (dayTargets > 0) Text("🎯 $dayTargets", color = BullishGreen, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    if (dayStops > 0) Text("❌ $dayStops", color = BearishRed, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    Icon(if (isOpen) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }

                    if (isOpen) {
                        items(dayRecords, key = { it.id }) { record ->
                            ArchiveRecordCard(
                                record = record,
                                isRefreshing = refreshingId == record.id,
                                onRefresh = {
                                    if (refreshingId == null && !refreshingAll) {
                                        scope.launch {
                                            refreshingId = record.id
                                            try {
                                                val candles = withContext(Dispatchers.IO) { PlaybookScanner.fetchHistoryForPerformance(record.symbol, 60) }
                                                if (candles.isNotEmpty()) {
                                                    records = withContext(Dispatchers.IO) { performanceStore.recordPriceHistory(record.symbol, candles, searchQuery) }
                                                }
                                            } finally {
                                                refreshingId = null
                                            }
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArchiveStat(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, color = color, fontWeight = FontWeight.Bold, fontSize = 15.sp)
    }
}

@Composable
private fun ArchiveRecordCard(record: StockScanPerformanceRecord, isRefreshing: Boolean, onRefresh: () -> Unit) {
    val signalDateStr = SimpleDateFormat("dd-MMM-yyyy", Locale.getDefault()).format(Date(record.signalDay))
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text(record.symbol.removeSuffix(".NS"), fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text(listOf(record.sector, record.recommendation).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("Entry ₹${String.format(Locale.US, "%.2f", record.entryPrice)}", fontWeight = FontWeight.Bold)
                    Text(signalDateStr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(
                "Target ₹${record.targetPrice.takeIf { it > 0 }?.let { String.format(Locale.US, "%.2f", it) } ?: "—"} · SL ₹${record.stopLoss.takeIf { it > 0 }?.let { String.format(Locale.US, "%.2f", it) } ?: "—"}",
                style = MaterialTheme.typography.labelSmall
            )
            record.horizons.firstOrNull()?.let { res ->
                val retText = res.returnPct?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—"
                val col = when (res.outcome) {
                    StockReturnOutcome.TARGET_HIT -> BullishGreen
                    StockReturnOutcome.STOP_HIT -> BearishRed
                    else -> ElectricBlue
                }
                Text(
                    when (res.outcome) {
                        StockReturnOutcome.TARGET_HIT -> "🎯 Target Hit on ${res.eventDate ?: "Day ${res.eventDay}"} ($retText)"
                        StockReturnOutcome.STOP_HIT -> "❌ Stop Hit on ${res.eventDate ?: "Day ${res.eventDay}"} ($retText)"
                        StockReturnOutcome.HORIZON_COMPLETE -> "✅ 10-Session Complete ($retText)"
                        StockReturnOutcome.TRACKING -> "⏳ Tracking (${res.observedSessions}/${res.horizon.sessions}d) · $retText"
                        StockReturnOutcome.WAITING -> "Waiting for next market session open"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = col
                )
            }
            TextButton(onClick = onRefresh, enabled = !isRefreshing, modifier = Modifier.align(Alignment.End), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                if (isRefreshing) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text(" Checking…", fontSize = 11.sp)
                } else {
                    Icon(Icons.Default.Refresh, null, Modifier.size(14.dp))
                    Text(" Update Price", fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
fun StockDeepDiveCard(stock: StockScanItem) {
    val directionColor = when (stock.analysisSide) {
        "Bullish" -> BullishGreen
        "Bearish" -> BearishRed
        else -> GoldWarning
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        border = BorderStroke(1.dp, directionColor.copy(alpha = 0.5f))
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column {
                    Text(stock.symbol.removeSuffix(".NS"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("${stock.sector} · ${stock.pattern}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(stock.recommendation, color = directionColor, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
            Text(
                (stock.close.takeIf { it > 0 }?.let { "₹${String.format(Locale.US, "%.2f", it)}" } ?: "Price N/A") +
                    " · ${String.format(Locale.US, "%+.2f", stock.changePct)}% · Score ${stock.score}/10",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            StockEvidenceRow("Volume ratio", stock.volumeRatio.takeIf { it > 0 }?.let { "${String.format(Locale.US, "%.1f", it)}× avg" } ?: "—")
            StockEvidenceRow("RSI 14", if (stock.rsi14 > 0) String.format(Locale.US, "%.1f", stock.rsi14) else "—")
            StockEvidenceRow("EMA 20", if (stock.ema20 > 0) "₹${String.format(Locale.US, "%.2f", stock.ema20)}" else "—")
            StockEvidenceRow("Entry", stock.entry.takeIf { it > 0 }?.let { "₹${String.format(Locale.US, "%.2f", it)}" } ?: "—")
            StockEvidenceRow("Target", stock.targetPrice.takeIf { it > 0 }?.let { "₹${String.format(Locale.US, "%.2f", it)}" } ?: "—")
            StockEvidenceRow("Stop loss", stock.stopLoss.takeIf { it > 0 }?.let { "₹${String.format(Locale.US, "%.2f", it)}" } ?: "—")
            StockEvidenceRow("Risk / reward", stock.riskReward.takeIf { it > 0 }?.let { "1:${String.format(Locale.US, "%.1f", it)}" } ?: "—")
            StockEvidenceRow("Chart pattern", stock.chartPattern.ifBlank { stock.candlePattern.ifBlank { "—" } })
            StockEvidenceRow("Bar date", stock.barDate.ifBlank { "—" })
            if (stock.candles.isNotEmpty()) {
                StockCandlestickChart(stock.candles)
            }
            stock.signals.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun StockCandlestickChart(history: List<StockCandle>) {
    var weekly by remember { mutableStateOf(false) }
    val bars = remember(history, weekly) {
        val sorted = history.sortedBy { it.time }
        if (weekly) sorted.chunked(5).map { g ->
            StockCandle(g.first().time, g.first().open, g.maxOf { it.high }, g.minOf { it.low }, g.last().close, g.sumOf { it.volume })
        } else sorted.takeLast(25)
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Price Action Chart", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                FilterChip(selected = !weekly, onClick = { weekly = false }, label = { Text("1D") }, modifier = Modifier.height(30.dp))
                FilterChip(selected = weekly, onClick = { weekly = true }, label = { Text("1W") }, modifier = Modifier.height(30.dp))
            }
        }
        if (bars.isNotEmpty()) {
            val gridClr = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
            Canvas(Modifier.fillMaxWidth().height(210.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.background)) {
                val high = bars.maxOf { it.high }
                val low = bars.minOf { it.low }
                val spread = (high - low).coerceAtLeast(0.01)
                val priceHeight = size.height * 0.76f
                val volumeTop = size.height * 0.82f
                val volumeHeight = size.height * 0.14f
                val maxVolume = bars.maxOf { it.volume }.coerceAtLeast(1)
                val candleWidth = (size.width / bars.size * 0.72f).coerceIn(5f, 18f)
                fun y(p: Double) = ((high - p) / spread).toFloat() * (priceHeight - 10f) + 5f
                for (g in 1..3) {
                    val gy = priceHeight * g / 4f
                    drawLine(gridClr, androidx.compose.ui.geometry.Offset(0f, gy), androidx.compose.ui.geometry.Offset(size.width, gy), 1f)
                }
                bars.forEachIndexed { idx, bar ->
                    val x = (idx + 0.5f) * size.width / bars.size
                    val color = if (bar.close >= bar.open) BullishGreen else BearishRed
                    drawLine(color, androidx.compose.ui.geometry.Offset(x, y(bar.high)), androidx.compose.ui.geometry.Offset(x, y(bar.low)), 1.5f)
                    val top = minOf(y(bar.open), y(bar.close))
                    val bottom = maxOf(y(bar.open), y(bar.close))
                    drawRect(color, androidx.compose.ui.geometry.Offset(x - candleWidth / 2f, top), androidx.compose.ui.geometry.Size(candleWidth, (bottom - top).coerceAtLeast(2f)))
                    drawRect(color, androidx.compose.ui.geometry.Offset(x - candleWidth / 2f, top), androidx.compose.ui.geometry.Size(candleWidth, (bottom - top).coerceAtLeast(2f)), style = Stroke(width = 1.5f))
                    val vh = bar.volume.toFloat() / maxVolume * volumeHeight
                    drawRect(color.copy(alpha = 0.55f), androidx.compose.ui.geometry.Offset(x - candleWidth / 2f, volumeTop + volumeHeight - vh), androidx.compose.ui.geometry.Size(candleWidth, vh.coerceAtLeast(1f)))
                }
            }
        }
    }
}

@Composable
private fun StockEvidenceRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
    }
}
