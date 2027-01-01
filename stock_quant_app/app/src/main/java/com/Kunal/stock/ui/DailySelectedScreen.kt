package com.Kunal.stock.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.Kunal.stock.data.*
import com.Kunal.stock.ui.theme.BearishRed
import com.Kunal.stock.ui.theme.BullishGreen
import com.Kunal.stock.ui.theme.ElectricBlue
import com.Kunal.stock.ui.theme.GoldWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DailySelectedScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { DailySelectedStockStore(context.applicationContext) }

    var records by remember { mutableStateOf<List<DailySelectedStock>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var statusFilter by remember { mutableStateOf<DailyPickStatus?>(null) }
    var collapsedDays by remember { mutableStateOf<Set<String>>(emptySet()) }
    var isRefreshingLive by remember { mutableStateOf(false) }
    var showAddDialog by remember { mutableStateOf(false) }
    var pendingDeleteDay by remember { mutableStateOf<String?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(store) {
        records = withContext(Dispatchers.IO) { store.loadAll() }
    }

    // Periodically refresh live prices while this tab is visible
    LaunchedEffect(records.size) {
        if (records.isEmpty()) return@LaunchedEffect
        while (true) {
            val symbols = records.map { it.symbol }.distinct()
            if (symbols.isNotEmpty()) {
                val fresh = runCatching { LivePriceFetcher.fetchPrices(symbols) }.getOrDefault(emptyMap())
                if (fresh.isNotEmpty()) {
                    records = withContext(Dispatchers.IO) { store.updateLivePrices(fresh) }
                }
            }
            delay(20_000)
        }
    }

    val filteredRecords = remember(records, searchQuery, statusFilter) {
        val q = searchQuery.trim().lowercase(Locale.US)
        records.filter { item ->
            val matchesStatus = statusFilter == null || item.status == statusFilter
            val matchesQuery = q.isBlank() ||
                item.symbol.lowercase(Locale.US).contains(q) ||
                item.sector.lowercase(Locale.US).contains(q) ||
                item.dateKey.contains(q) ||
                item.setupType.lowercase(Locale.US).contains(q)
            matchesStatus && matchesQuery
        }
    }

    val summary = remember(records) { DailySelectedStockCodec.summarize(records) }
    val groupedByDay = remember(filteredRecords) { filteredRecords.groupBy { it.dateKey } }

    if (showAddDialog) {
        AddDailyStockDialog(
            onDismiss = { showAddDialog = false },
            onSave = { symbolRaw, entryOpt, targetOpt, stopOpt, noteRaw ->
                scope.launch {
                    val clean = DailySelectedStockCodec.cleanSymbol(symbolRaw)
                    if (clean.isBlank()) return@launch
                    val fetchedPrice = if (entryOpt != null && entryOpt > 0.0) {
                        entryOpt
                    } else {
                        val map = runCatching { LivePriceFetcher.fetchPrices(listOf(clean)) }.getOrDefault(emptyMap())
                        map[clean] ?: map["$clean.NS"] ?: 0.0
                    }
                    if (fetchedPrice <= 0.0) {
                        statusMessage = "Could not fetch live price for $clean — enter Entry ₹ manually."
                        return@launch
                    }
                    val target = targetOpt?.takeIf { it > 0.0 } ?: (fetchedPrice * 1.025)
                    val sl = stopOpt?.takeIf { it > 0.0 } ?: (fetchedPrice * 0.93)
                    val todayKey = DailySelectedStockCodec.todayDateKey()
                    val entry = DailySelectedStock(
                        id = DailySelectedStockCodec.buildId(todayKey, clean),
                        dateKey = todayKey,
                        symbol = clean,
                        sector = "Manual Pick",
                        entryPrice = fetchedPrice,
                        targetPrice = target,
                        stopLoss = sl,
                        setupType = "Daily Selected Stock",
                        sessionLabel = "Manual Add ($todayKey)",
                        status = DailyPickStatus.OPEN,
                        savedAtMs = System.currentTimeMillis(),
                        lastPrice = fetchedPrice,
                        note = noteRaw.trim()
                    )
                    records = withContext(Dispatchers.IO) { store.savePick(entry) }
                    statusMessage = "Saved $clean under $todayKey at ₹${String.format(Locale.US, "%.2f", fetchedPrice)}."
                    showAddDialog = false
                }
            }
        )
    }

    if (pendingDeleteDay != null) {
        val day = pendingDeleteDay!!
        AlertDialog(
            onDismissRequest = { pendingDeleteDay = null },
            title = { Text("Remove Day's Picks?") },
            text = { Text("Delete all saved daily picks for ${formatDisplayDate(day)}?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            records = withContext(Dispatchers.IO) { store.removeDay(day) }
                            pendingDeleteDay = null
                        }
                    }
                ) {
                    Text("Delete", color = BearishRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteDay = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Daily Selected Summary Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, ElectricBlue.copy(alpha = 0.5f))
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Daily Selected Stocks", fontWeight = FontWeight.ExtraBold, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${summary.totalCount} saved across ${records.map { it.dateKey }.distinct().size} days",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (!isRefreshingLive && records.isNotEmpty()) {
                                    scope.launch {
                                        isRefreshingLive = true
                                        try {
                                            val symbols = records.map { it.symbol }.distinct()
                                            val fresh = runCatching { LivePriceFetcher.fetchPrices(symbols) }.getOrDefault(emptyMap())
                                            if (fresh.isNotEmpty()) {
                                                records = withContext(Dispatchers.IO) { store.updateLivePrices(fresh) }
                                                statusMessage = "Updated live prices for ${fresh.size} stocks."
                                            }
                                        } finally {
                                            isRefreshingLive = false
                                        }
                                    }
                                }
                            },
                            enabled = !isRefreshingLive && records.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            if (isRefreshingLive) {
                                CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.Refresh, null, Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Live", fontSize = 11.sp)
                            }
                        }
                        Button(
                            onClick = { showAddDialog = true },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.Add, null, Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Add Stock", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Divider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    DailyStat("Open", "${summary.openCount}", ElectricBlue)
                    DailyStat("Target Hit", "${summary.targetHitCount}", BullishGreen)
                    DailyStat("SL Hit", "${summary.slHitCount}", BearishRed)
                    DailyStat(
                        "Win Rate",
                        summary.winRatePct?.let { "${String.format(Locale.US, "%.0f", it)}%" } ?: "—",
                        if ((summary.winRatePct ?: 0.0) >= 60.0) BullishGreen else GoldWarning
                    )
                    DailyStat(
                        "Avg P&L",
                        summary.avgPnlPct?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—",
                        if ((summary.avgPnlPct ?: 0.0) >= 0.0) BullishGreen else BearishRed
                    )
                }

                statusMessage?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        // Filter chips row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = statusFilter == null,
                onClick = { statusFilter = null },
                label = { Text("All (${records.size})", fontSize = 11.sp) }
            )
            DailyPickStatus.values().forEach { status ->
                val count = records.count { it.status == status }
                FilterChip(
                    selected = statusFilter == status,
                    onClick = { statusFilter = if (statusFilter == status) null else status },
                    label = { Text("${status.label} ($count)", fontSize = 11.sp) }
                )
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("Search symbol, date (yyyy-MM-dd) or setup…") },
            leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) },
            trailingIcon = {
                if (searchQuery.isNotBlank()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(Icons.Default.Clear, null, Modifier.size(16.dp))
                    }
                }
            },
            shape = RoundedCornerShape(10.dp)
        )

        if (filteredRecords.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Icon(
                        Icons.Default.BookmarkBorder,
                        null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(36.dp)
                    )
                    Text(
                        if (records.isEmpty()) {
                            "No daily stocks saved yet. Tap 'Select & Save' on any pick in the Top 3 Picks tab, or tap '+ Add Stock' above."
                        } else {
                            "No saved picks match the current filter."
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                groupedByDay.forEach { (dateKey, dayItems) ->
                    val isOpen = !collapsedDays.contains(dateKey)
                    val wins = dayItems.count { it.status == DailyPickStatus.TARGET_HIT }
                    val losses = dayItems.count { it.status == DailyPickStatus.SL_HIT }

                    item(key = "header-$dateKey") {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(
                                1.dp,
                                if (isOpen) ElectricBlue.copy(alpha = 0.55f)
                                else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    collapsedDays = if (isOpen) collapsedDays + dateKey else collapsedDays - dateKey
                                }
                        ) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Default.CalendarToday,
                                        null,
                                        tint = ElectricBlue,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text(
                                            "${formatDisplayDate(dateKey)} (${dayItems.size})",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp
                                        )
                                        Text(dateKey, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (wins > 0) Text("🎯 $wins", color = BullishGreen, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    if (losses > 0) Text("❌ $losses", color = BearishRed, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    IconButton(
                                        onClick = { pendingDeleteDay = dateKey },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(Icons.Default.DeleteOutline, "Delete day", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                                    }
                                    Icon(
                                        if (isOpen) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                        null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }

                    if (isOpen) {
                        items(dayItems, key = { it.id }) { item ->
                            DailySelectedCard(
                                item = item,
                                onStatusChange = { newStatus ->
                                    scope.launch {
                                        records = withContext(Dispatchers.IO) {
                                            store.updateStatus(item.id, newStatus)
                                        }
                                    }
                                },
                                onDelete = {
                                    scope.launch {
                                        records = withContext(Dispatchers.IO) {
                                            store.removePick(item.id)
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
private fun DailyStat(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, color = color, fontWeight = FontWeight.Bold, fontSize = 14.sp)
    }
}

@Composable
private fun DailySelectedCard(
    item: DailySelectedStock,
    onStatusChange: (DailyPickStatus) -> Unit,
    onDelete: () -> Unit
) {
    val pnl = item.pnlPct
    val pnlColor = when {
        pnl == null -> MaterialTheme.colorScheme.onSurfaceVariant
        pnl >= 0.0 -> BullishGreen
        else -> BearishRed
    }
    val statusColor = when (item.status) {
        DailyPickStatus.OPEN -> ElectricBlue
        DailyPickStatus.TARGET_HIT -> BullishGreen
        DailyPickStatus.SL_HIT -> BearishRed
        DailyPickStatus.EXITED -> GoldWarning
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f))
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(item.symbol, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        Surface(
                            color = statusColor.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(1.dp, statusColor.copy(alpha = 0.5f))
                        ) {
                            Text(
                                item.status.label,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                color = statusColor,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Text(
                        "${item.sector} · ${item.setupType}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        "CMP ₹${String.format(Locale.US, "%.2f", item.referencePrice)}",
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                    Text(
                        pnl?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "Entry ₹${String.format(Locale.US, "%.2f", item.entryPrice)}",
                        color = pnlColor,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Entry ₹${String.format(Locale.US, "%.2f", item.entryPrice)} · 🎯 TP ₹${String.format(Locale.US, "%.2f", item.targetPrice)} · 🛑 SL ₹${String.format(Locale.US, "%.2f", item.stopLoss)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }

            if (item.lastPrice > 0.0 && item.targetPrice > 0.0 && item.lastPrice >= item.targetPrice && item.status == DailyPickStatus.OPEN) {
                Text(
                    "🎯 Live price crossed Target! Tap TARGET HIT below to book.",
                    style = MaterialTheme.typography.labelSmall,
                    color = BullishGreen,
                    fontWeight = FontWeight.SemiBold
                )
            } else if (item.lastPrice > 0.0 && item.stopLoss > 0.0 && item.lastPrice <= item.stopLoss && item.status == DailyPickStatus.OPEN) {
                Text(
                    "⚠️ Live price touched Stop Loss level.",
                    style = MaterialTheme.typography.labelSmall,
                    color = BearishRed,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (item.note.isNotBlank()) {
                Text(item.note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    DailyPickStatus.values().forEach { status ->
                        val active = item.status == status
                        OutlinedButton(
                            onClick = { if (!active) onStatusChange(status) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            border = BorderStroke(1.dp, if (active) statusColor else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (active) statusColor.copy(alpha = 0.16f) else Color.Transparent,
                                contentColor = if (active) statusColor else MaterialTheme.colorScheme.onSurfaceVariant
                            ),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(status.label, fontSize = 10.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Delete, "Remove pick", tint = BearishRed.copy(alpha = 0.85f), modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun AddDailyStockDialog(
    onDismiss: () -> Unit,
    onSave: (symbol: String, entryOpt: Double?, targetOpt: Double?, stopOpt: Double?, note: String) -> Unit
) {
    var symbol by remember { mutableStateOf("") }
    var entry by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var stop by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var isSaving by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!isSaving) onDismiss() },
        title = { Text("Add Daily Selected Stock", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = symbol,
                    onValueChange = { symbol = it.uppercase(Locale.US) },
                    label = { Text("NSE Symbol (e.g. RELIANCE)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters)
                )
                OutlinedTextField(
                    value = entry,
                    onValueChange = { entry = it },
                    label = { Text("Entry ₹ (blank = auto live price)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = target,
                        onValueChange = { target = it },
                        label = { Text("TP (+2.5% auto)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                    OutlinedTextField(
                        value = stop,
                        onValueChange = { stop = it },
                        label = { Text("SL (-7% auto)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                }
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("Note (optional)") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (symbol.isNotBlank() && !isSaving) {
                        isSaving = true
                        onSave(
                            symbol,
                            entry.toDoubleOrNull(),
                            target.toDoubleOrNull(),
                            stop.toDoubleOrNull(),
                            note
                        )
                    }
                },
                enabled = symbol.isNotBlank() && !isSaving
            ) {
                Text(if (isSaving) "Saving…" else "Save Today")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isSaving) {
                Text("Cancel")
            }
        }
    )
}

private fun formatDisplayDate(dateKey: String): String {
    return runCatching {
        val parser = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }
        val formatter = SimpleDateFormat("dd-MMM-yyyy", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }
        val d = parser.parse(dateKey)
        if (d != null) formatter.format(d) else dateKey
    }.getOrDefault(dateKey)
}
