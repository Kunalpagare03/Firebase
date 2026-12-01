package com.Kunal.stock.ui

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.Kunal.stock.data.OptionSentimentData
import com.Kunal.stock.data.UiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

private val BgDeep     = Color(0xFF0F081D)
private val BgCard     = Color(0xFF18102B)
private val BgCard2    = Color(0xFF22163D)
private val NeonCyan   = Color(0xFF00F5FF)
private val NeonViolet = Color(0xFF9D4EDD)
private val NeonGold   = Color(0xFFFFD700)
private val GreenUp    = Color(0xFF00E676)
private val RedDown    = Color(0xFFFF5252)
private val TextHigh   = Color(0xFFF5F3FF)
private val TextMid    = Color(0xFFA79BC4)
private val BorderClr  = Color(0xFF352654)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalmAndGhostRadarScreen(
    viewModel: OptionSentimentViewModel = viewModel()
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { viewModel.ensureInitialized(context) }

    val selectedSymbol by viewModel.selectedSymbol.collectAsState()
    val uiState by viewModel.uiState.collectAsState()
    val liveQuote by viewModel.liveQuote.collectAsState()
    val capital by viewModel.tradingCapital.collectAsState()

    val prefs = remember(context) {
        context.applicationContext.getSharedPreferences("calm_radar_prefs", Context.MODE_PRIVATE)
    }
    var selectedSection by remember { mutableIntStateOf(0) } // 0: Calm Mode, 1: Signal Tracker, 2: Rule Radar
    var peekCount by remember { mutableIntStateOf(prefs.getInt("peek_count", 0)) }
    var isRevealed by remember { mutableStateOf(false) }

    val activeData = (uiState as? UiState.Success)?.data
    val currentSpot = liveQuote?.spotPrice?.takeIf { it > 0.0 }
        ?: activeData?.spotPrice?.takeIf { it > 0.0 }
        ?: LivePriceFetcher.getBestPrice(selectedSymbol)

    // Live Condor Blueprint dynamically anchored to active spot & expiry
    val calmTrades = remember(selectedSymbol, currentSpot, activeData, capital) {
        val step = when (selectedSymbol.uppercase()) {
            "BANKNIFTY", "SENSEX" -> 100.0
            else -> 50.0
        }
        val shortCe = kotlin.math.round((currentSpot * 1.005) / step) * step
        val shortPe = kotlin.math.round((currentSpot * 0.995) / step) * step
        val longCe = kotlin.math.round((currentSpot * 1.015) / step) * step
        val longPe = kotlin.math.round((currentSpot * 0.985) / step) * step

        val scRow = activeData?.optionChain?.minByOrNull { abs(it.strike - shortCe) }
        val spRow = activeData?.optionChain?.minByOrNull { abs(it.strike - shortPe) }
        val lcRow = activeData?.optionChain?.minByOrNull { abs(it.strike - longCe) }
        val lpRow = activeData?.optionChain?.minByOrNull { abs(it.strike - longPe) }

        val creditPerShare = ((scRow?.callLtp ?: 0.0) + (spRow?.putLtp ?: 0.0) -
            (lcRow?.callLtp ?: 0.0) - (lpRow?.putLtp ?: 0.0)).coerceAtLeast(0.0)
        val lotSize = getOfficialLotSize(selectedSymbol)
        val estCredit = creditPerShare * lotSize
        val stopRule = if (selectedSymbol == "SENSEX") "3.0x premium stop on sold legs" else "4.0x premium stop on sold legs"

        listOf(
            CalmTradeItem(
                id = "CONDOR-${selectedSymbol}-${activeData?.chainExpiry ?: "CURRENT"}",
                structure = "$selectedSymbol Iron Condor (0.5% + 1.5% Wings)",
                entryTime = activeData?.chainExpiry?.ifBlank { "Active Expiry" } ?: "Active Expiry",
                legs = "SELL ${shortCe.toLong()} CE & ${shortPe.toLong()} PE / BUY ${longCe.toLong()} CE & ${longPe.toLong()} PE",
                status = stopRule,
                stopOrdersAtBroker = true,
                simulatedPnL = estCredit,
                maxLoss = capital * 0.05,
                peekLogged = peekCount
            )
        )
    }

    // Real persisted signal outcome ledger & daily setup archive
    val archivedSignals = remember(selectedSection, activeData?.symbol) {
        val logPrefs = context.applicationContext.getSharedPreferences("option_signal_log", Context.MODE_PRIVATE)
        OptionSignalArchive.decode(logPrefs.getString("records_v1", "") ?: "").asReversed()
    }
    val signalPerf = remember(archivedSignals) { OptionSignalArchive.performance(archivedSignals) }
    val dailySetups = remember(selectedSection, activeData?.symbol) {
        DailySetupArchiveStore.load(context).asReversed()
    }

    val radarCirculars = remember {
        listOf(
            RadarItem(
                circularNumber = "SEBI/HO/MRD/2026/16-OCT",
                date = "15-Oct-2026",
                subject = "Index Derivatives Closing Session Auction & Settlement VWAP",
                impact = "SETTLEMENT RULE UPDATE",
                status = "MONITORED IN EXPIRY LOGIC",
                details = "Expiring index options settle on 15:00-15:30 VWAP. Stop-loss exit cutoff enforced before final settlement window."
            ),
            RadarItem(
                circularNumber = "NSE/F&O/2026/LOT-REVISION",
                date = "01-Nov-2026",
                subject = "Active Lot Sizes: Nifty 65, Bank Nifty 30, Fin Nifty 60, Sensex 20",
                impact = "CONTRACT SIZE SYNC",
                status = "ACTIVE IN LOT CALCULATOR",
                details = "Position sizing math floor(5% capital / risk per lot) uses revised exchange lot sizes across all live CE/PE recommendations."
            )
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDeep)
    ) {
        Surface(
            color = BgCard,
            tonalElevation = 3.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    0 to "🧘 Calm Mode",
                    1 to "📜 Backtest Archive",
                    2 to "📡 Rule Radar"
                ).forEach { (idx, label) ->
                    val isSelected = selectedSection == idx
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { selectedSection = idx }
                            .border(
                                1.dp,
                                if (isSelected) NeonCyan else BorderClr,
                                RoundedCornerShape(8.dp)
                            ),
                        color = if (isSelected) NeonCyan.copy(alpha = 0.15f) else BgCard2
                    ) {
                        Text(
                            text = label,
                            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                            color = if (isSelected) NeonCyan else TextMid,
                            fontSize = 11.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            when (selectedSection) {
                0 -> {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = BgCard),
                            border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.4f))
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .background(GreenUp, CircleShape)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "CALM MODE · $selectedSymbol",
                                            fontWeight = FontWeight.ExtraBold,
                                            fontSize = 14.sp,
                                            color = GreenUp
                                        )
                                    }
                                    Surface(
                                        color = BgCard2,
                                        shape = RoundedCornerShape(6.dp),
                                        border = BorderStroke(0.5.dp, BorderClr)
                                    ) {
                                        Text(
                                            text = "Peeks: $peekCount",
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                            color = NeonGold,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "LIVE condor strikes dynamically synced to $selectedSymbol Spot ₹${String.format("%,.2f", currentSpot)}. Masks intraday noise until 15:30 IST.",
                                    color = TextMid,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Button(
                                        onClick = {
                                            peekCount++
                                            prefs.edit().putInt("peek_count", peekCount).apply()
                                            isRevealed = true
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = NeonViolet.copy(alpha = 0.4f)),
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.Visibility, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Peek & Log", fontSize = 11.sp)
                                    }

                                    Button(
                                        onClick = { isRevealed = !isRevealed },
                                        colors = ButtonDefaults.buttonColors(containerColor = if (isRevealed) RedDown.copy(0.4f) else BgCard2),
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(if (isRevealed) "Mask Credit" else "15:35 Reveal", fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }

                    items(calmTrades) { trade ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = BgCard),
                            border = BorderStroke(1.dp, BorderClr)
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = trade.structure,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp,
                                        color = TextHigh,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = trade.entryTime,
                                        fontSize = 11.sp,
                                        color = TextMid
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = trade.legs,
                                    fontSize = 11.sp,
                                    color = NeonCyan
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Divider(color = BorderClr, thickness = 0.5.dp)
                                Spacer(modifier = Modifier.height(8.dp))

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text("Stop Rule", fontSize = 10.sp, color = TextMid)
                                        Text(trade.status, fontWeight = FontWeight.Bold, fontSize = 11.sp, color = NeonGold)
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text("Net Credit (1 Lot)", fontSize = 10.sp, color = TextMid)
                                        if (isRevealed) {
                                            Text(
                                                text = if (trade.simulatedPnL > 0) "₹${"%,.0f".format(trade.simulatedPnL)}" else "Chain Offline",
                                                fontWeight = FontWeight.ExtraBold,
                                                fontSize = 13.sp,
                                                color = GreenUp
                                            )
                                        } else {
                                            Text(
                                                text = "🔒 MASKED (Calm)",
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 12.sp,
                                                color = TextMid
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                1 -> {
                    item {
                        val openCount = archivedSignals.count { it.outcome == OptionSignalOutcome.OPEN }
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = BgCard),
                            border = BorderStroke(1.dp, NeonViolet.copy(alpha = 0.45f))
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "📜 CE/PE Signal Backtest Scorecard",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    color = NeonViolet
                                )
                                Text(
                                    text = "Tracks every triggered CE/PE contract against live option-chain updates for Target Hit vs SL Hit backtesting.",
                                    color = TextMid,
                                    fontSize = 12.sp
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column {
                                        Text("Total Given", fontSize = 10.sp, color = TextMid)
                                        Text("${archivedSignals.size}", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp, color = TextHigh)
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("Target Hit", fontSize = 10.sp, color = TextMid)
                                        Text("${signalPerf.targetHits}", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp, color = GreenUp)
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("SL Hit", fontSize = 10.sp, color = TextMid)
                                        Text("${signalPerf.stopHits}", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp, color = RedDown)
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text("Open / Other", fontSize = 10.sp, color = TextMid)
                                        Text("$openCount / ${signalPerf.unresolved}", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = NeonGold)
                                    }
                                }
                                Divider(color = BorderClr, thickness = 0.5.dp)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    val rateText = signalPerf.targetHitRatePct?.let {
                                        String.format(Locale.US, "%.1f%% (%d/%d resolved)", it, signalPerf.targetHits, signalPerf.resolved)
                                    } ?: "Awaiting first resolved trade"
                                    val avgRetText = signalPerf.averageObservedReturnPct?.let {
                                        String.format(Locale.US, "Avg %+.1f%%", it)
                                    } ?: "Avg --"
                                    Text("Win Rate: $rateText", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = GreenUp)
                                    Text(avgRetText, fontWeight = FontWeight.Bold, fontSize = 12.sp, color = NeonCyan)
                                }
                            }
                        }
                    }

                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = BgCard),
                            border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.4f))
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "📅 Daily Setup Performance Archive (${dailySetups.size})",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    color = NeonCyan
                                )
                                Text(
                                    text = "Daily snapshots of Consensus CE/PE, Expiry Condors, Straddles, and Hero-Zero setups saved automatically for backtesting.",
                                    color = TextMid,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }

                    if (dailySetups.isEmpty()) {
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                colors = CardDefaults.cardColors(containerColor = BgCard2)
                            ) {
                                Text(
                                    text = "No daily setup snapshots saved yet. Open any index tab during or after fetch to record today's setup performance.",
                                    modifier = Modifier.padding(14.dp),
                                    color = TextMid,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    } else {
                        items(dailySetups.take(30)) { setup ->
                            val isActiveSetup = setup.status.contains("READY", ignoreCase = true) ||
                                setup.status.contains("ELIGIBLE", ignoreCase = true) ||
                                setup.status.contains("ACTIVE", ignoreCase = true)
                            val stColor = if (isActiveSetup) GreenUp else if (setup.status.contains("CANCELLED", ignoreCase = true)) RedDown else NeonGold
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                colors = CardDefaults.cardColors(containerColor = BgCard2),
                                border = BorderStroke(0.5.dp, stColor.copy(alpha = 0.4f))
                            ) {
                                Column(modifier = Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                        Text("${setup.date} · ${setup.symbol} · ${setup.setupName}", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = TextHigh, modifier = Modifier.weight(1f))
                                        Surface(color = stColor.copy(0.15f), shape = RoundedCornerShape(4.dp)) {
                                            Text(setup.status, Modifier.padding(horizontal = 6.dp, vertical = 2.dp), fontSize = 9.sp, fontWeight = FontWeight.Bold, color = stColor)
                                        }
                                    }
                                    if (setup.contract.isNotBlank()) {
                                        Text(setup.contract, fontSize = 11.sp, color = NeonCyan)
                                    }
                                    Text(
                                        "Spot ₹${String.format("%,.0f", setup.entrySpot)} · PCR ${String.format("%.2f", setup.pcrOi)} · ${setup.notes}",
                                        fontSize = 10.sp,
                                        color = TextMid
                                    )
                                }
                            }
                        }
                    }

                    if (archivedSignals.isEmpty()) {
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                colors = CardDefaults.cardColors(containerColor = BgCard2)
                            ) {
                                Text(
                                    text = "No signals archived yet on this device. Confirmed live CE/PE triggers automatically log here.",
                                    modifier = Modifier.padding(14.dp),
                                    color = TextMid,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    } else {
                        items(archivedSignals.take(25)) { rec ->
                            val isTarget = rec.outcome == OptionSignalOutcome.TARGET_HIT
                            val isStop = rec.outcome == OptionSignalOutcome.STOP_HIT
                            val statusColor = when {
                                isTarget -> GreenUp
                                isStop -> RedDown
                                else -> NeonGold
                            }
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                colors = CardDefaults.cardColors(containerColor = BgCard2),
                                border = BorderStroke(0.5.dp, statusColor.copy(alpha = 0.5f))
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                        Text("${rec.symbol} ${rec.strike.toLong()} ${rec.optionType}", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = TextHigh)
                                        Surface(color = statusColor.copy(0.15f), shape = RoundedCornerShape(4.dp)) {
                                            Text(rec.outcome.name.replace("_", " "), Modifier.padding(horizontal = 6.dp, vertical = 2.dp), fontSize = 10.sp, fontWeight = FontWeight.Bold, color = statusColor)
                                        }
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Text("Entry ₹${String.format("%.2f", rec.entryPremium)} · Target ₹${String.format("%.2f", rec.targetPremium)} · SL ₹${String.format("%.2f", rec.stopLossPremium)}", fontSize = 11.sp, color = TextMid)
                                    val dt = SimpleDateFormat("dd MMM HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("Asia/Kolkata") }.format(Date(rec.createdAtMillis))
                                    Text("$dt · ${rec.expiry}", fontSize = 10.sp, color = NeonCyan)
                                }
                            }
                        }
                    }
                }

                2 -> {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = BgCard),
                            border = BorderStroke(1.dp, NeonGold.copy(alpha = 0.4f))
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    text = "📡 Rule-Change Radar (NSE & SEBI Circulars)",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    color = NeonGold
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Tracks exchange lot sizes, settlement VWAP rules, and expiry day updates applied in live calculations.",
                                    color = TextMid,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }

                    items(radarCirculars) { circular ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = BgCard2),
                            border = BorderStroke(0.5.dp, BorderClr)
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = circular.circularNumber,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp,
                                        color = NeonCyan
                                    )
                                    Text(circular.date, fontSize = 10.sp, color = TextMid)
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = circular.subject,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = TextHigh
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Surface(
                                    color = NeonGold.copy(alpha = 0.15f),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        text = "${circular.impact} • ${circular.status}",
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = NeonGold
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(circular.details, fontSize = 11.sp, color = TextMid, lineHeight = 16.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

data class CalmTradeItem(
    val id: String,
    val structure: String,
    val entryTime: String,
    val legs: String,
    val status: String,
    val stopOrdersAtBroker: Boolean,
    val simulatedPnL: Double,
    val maxLoss: Double,
    val peekLogged: Int
)

data class GhostTradeItem(
    val date: String,
    val symbol: String,
    val setup: String,
    val reason: String,
    val outcome: String,
    val outcomeType: String,
    val amount: Double,
    val details: String
)

data class RadarItem(
    val circularNumber: String,
    val date: String,
    val subject: String,
    val impact: String,
    val status: String,
    val details: String
)
