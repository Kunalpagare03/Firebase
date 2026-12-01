package com.Kunal.stock.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.Kunal.stock.data.OptionSentimentData
import com.Kunal.stock.data.UiState
import com.Kunal.stock.data.OptionSignalConsensus
import kotlinx.coroutines.delay
import java.util.Locale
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

data class OiReading(
    val symbol: String,
    val spot: Double,
    val futurePriceChg: Double,
    val futureOiChg: Double,
    val buildupClass: String,
    val pcr: Double,
    val freshPosRatio: Double,
    val writerBias: Double,
    val callWall: Double,
    val putWall: Double,
    val maxPain: Double,
    val expectedMove: Double,
    val trendScore: Int, // -4 to +4
    val verdict: String,
    val dataSource: String,
    val recommendedOption: String
)

data class OptionSetupRule(
    val code: String,
    val name: String,
    val index: String,
    val mode: String, // LIVE / PAPER / BIASED
    val entryRule: String,
    val stopRule: String,
    val targetRule: String,
    val statsWinRate: String
)

private fun computeLiveOiReading(
    symbol: String,
    data: OptionSentimentData?,
    yahooSpot: Double?
): OiReading {
    val spot = data?.spotPrice?.takeIf { it > 0.0 }
        ?: yahooSpot?.takeIf { it > 0.0 }
        ?: LivePriceFetcher.getBestPrice(symbol)

    if (data == null || data.symbol != symbol) {
        return OiReading(
            symbol = symbol,
            spot = spot,
            futurePriceChg = 0.0,
            futureOiChg = 0.0,
            buildupClass = "Loading Firestore chain...",
            pcr = 1.0,
            freshPosRatio = 0.0,
            writerBias = 0.0,
            callWall = kotlin.math.round((spot * 1.012) / 100.0) * 100.0,
            putWall = kotlin.math.round((spot * 0.988) / 100.0) * 100.0,
            maxPain = kotlin.math.round(spot / 50.0) * 50.0,
            expectedMove = kotlin.math.round(spot * 0.009 * 10.0) / 10.0,
            trendScore = 0,
            verdict = "WAITING FOR CHAIN DATA",
            dataSource = "Spot Sync Only",
            recommendedOption = "Loading..."
        )
    }

    val oiTr = data.oiTrendReading
    val useHistoricalTr = oiTr.available && oiTr.pcr != null && oiTr.pcr > 0.0

    val pcr = (oiTr.pcr?.takeIf { useHistoricalTr } ?: data.pcrOi).takeIf { it > 0.0 } ?: 1.0

    // Near-ATM rows for Writer Bias, dPCR, Call/Put Wall, ATM straddle move
    val nearRows = data.optionChain.filter {
        it.strike > 0.0 && spot > 0.0 && abs(it.strike - spot) / spot <= 0.03
    }
    val callDeltaSum = nearRows.sumOf { it.callOiChange }.toDouble()
    val putDeltaSum = nearRows.sumOf { it.putOiChange }.toDouble()
    val totalNearOi = nearRows.sumOf { it.callOi + it.putOi }.toDouble().coerceAtLeast(1.0)
    val totalAbsDelta = (abs(callDeltaSum) + abs(putDeltaSum)).coerceAtLeast(1.0)

    val dpcr = if (useHistoricalTr) oiTr.dpcr
    else if (callDeltaSum > 0 && putDeltaSum > 0) (putDeltaSum / callDeltaSum)
    else if (totalAbsDelta > 1.0) ((putDeltaSum - callDeltaSum) / totalAbsDelta)
    else 0.0

    val writerBias = if (useHistoricalTr) oiTr.writerBias
    else ((putDeltaSum - callDeltaSum) / totalAbsDelta).coerceIn(-1.0, 1.0)

    val callWall = oiTr.callWall?.takeIf { useHistoricalTr && it > 0.0 }
        ?: data.resistanceZones.firstOrNull()?.takeIf { it > 0.0 }
        ?: nearRows.maxByOrNull { it.callOi }?.strike
        ?: (kotlin.math.round((spot * 1.012) / 100.0) * 100.0)

    val putWall = oiTr.putWall?.takeIf { useHistoricalTr && it > 0.0 }
        ?: data.supportZones.firstOrNull()?.takeIf { it > 0.0 }
        ?: nearRows.maxByOrNull { it.putOi }?.strike
        ?: (kotlin.math.round((spot * 0.988) / 100.0) * 100.0)

    val maxPain = oiTr.maxPain?.takeIf { useHistoricalTr && it > 0.0 }
        ?: data.maxPain.takeIf { it > 0.0 }
        ?: (kotlin.math.round(spot / 50.0) * 50.0)

    val atmRow = data.optionChain.minByOrNull { abs(it.strike - spot) }
    val atmStraddle = if (atmRow != null && atmRow.callLtp > 0 && atmRow.putLtp > 0) {
        (atmRow.callLtp + atmRow.putLtp) * 0.85
    } else null
    val expectedMove = oiTr.expectedMove?.takeIf { useHistoricalTr && it > 0.0 }
        ?: atmStraddle
        ?: (kotlin.math.round(spot * 0.009 * 10.0) / 10.0)

    val futPriceChg = oiTr.futuresChangePct?.takeIf { useHistoricalTr }
        ?: data.priceChangePct
    val futOiChg = oiTr.oiChangePct?.takeIf { useHistoricalTr }
        ?: ((putDeltaSum + callDeltaSum) / totalNearOi * 100.0)

    val buildupClass = if (useHistoricalTr) {
        oiTr.buildup
    } else {
        when {
            data.oiBuildupOverall.contains("Bullish", ignoreCase = true) && futPriceChg >= 0 -> "LONG BUILD-UP (+1)"
            data.oiBuildupOverall.contains("Bearish", ignoreCase = true) && futPriceChg <= 0 -> "SHORT BUILD-UP (-1)"
            putDeltaSum > callDeltaSum * 1.15 -> "PUT WRITING SUPPORT (+1)"
            callDeltaSum > putDeltaSum * 1.15 -> "CALL WRITING RESISTANCE (-1)"
            else -> data.oiBuildupOverall.ifBlank { "BALANCED / NEUTRAL (0)" }
        }
    }

    val consensus = OptionSignalConsensus.evaluate(data, spotQuoteFresh = false, optionChainFresh = data.optionChain.isNotEmpty())
    val watchSig = OptionSignalConsensus.buildWatchSignal(data, consensus)

    val trendScore = if (useHistoricalTr) {
        oiTr.trendScore
    } else {
        var s = 0
        if (pcr >= 1.1) s += 1 else if (pcr <= 0.9) s -= 1
        if (writerBias >= 0.15) s += 1 else if (writerBias <= -0.15) s -= 1
        if (consensus.rawDirection == "BULLISH") s += 1 else if (consensus.rawDirection == "BEARISH") s -= 1
        if (maxPain > spot * 1.002) s += 1 else if (maxPain < spot * 0.998) s -= 1
        s.coerceIn(-4, 4)
    }

    val verdict = when {
        trendScore >= 2 -> "BULLISH (CE Side Bias)"
        trendScore == 1 -> "MILD BULLISH (CE Bias)"
        trendScore <= -2 -> "BEARISH (PE Side Bias)"
        trendScore == -1 -> "MILD BEARISH (PE Bias)"
        else -> "NEUTRAL / RANGE-BOUND"
    }

    val recText = if (watchSig.strike > 0.0) {
        "${watchSig.action}: ${watchSig.recommendedContract} @ ₹${String.format(Locale.US, "%.2f", watchSig.estimatedPremium)}"
    } else {
        data.candidateContract.takeIf { it.isNotBlank() && it != "WAIT" } ?: "WAIT"
    }

    return OiReading(
        symbol = symbol,
        spot = spot,
        futurePriceChg = kotlin.math.round(futPriceChg * 100.0) / 100.0,
        futureOiChg = kotlin.math.round(futOiChg * 100.0) / 100.0,
        buildupClass = buildupClass,
        pcr = kotlin.math.round(pcr * 100.0) / 100.0,
        freshPosRatio = kotlin.math.round(dpcr * 100.0) / 100.0,
        writerBias = kotlin.math.round(writerBias * 100.0) / 100.0,
        callWall = callWall,
        putWall = putWall,
        maxPain = maxPain,
        expectedMove = kotlin.math.round(expectedMove * 100.0) / 100.0,
        trendScore = trendScore,
        verdict = verdict,
        dataSource = if (useHistoricalTr) "NSE EOD Bhavcopy (${oiTr.exchangeDate})" else "Live Option Chain (${data.fetchedAt.ifBlank { "Session" }})",
        recommendedOption = recText
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OiTrendAndSetupsScreen(
    viewModel: OptionSentimentViewModel = viewModel()
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val selectedSymbol by viewModel.selectedSymbol.collectAsState()
    val uiState by viewModel.uiState.collectAsState()
    val liveQuote by viewModel.liveQuote.collectAsState()

    val activeIndex = if (selectedSymbol in listOf("NIFTY", "BANKNIFTY", "SENSEX")) selectedSymbol else "NIFTY"

    var yahooSpots by remember { mutableStateOf<Map<String, Double>>(emptyMap()) }
    LaunchedEffect(Unit) {
        while (true) {
            val fetched = LivePriceFetcher.fetchPrices(listOf("NIFTY", "BANKNIFTY", "SENSEX"))
            if (fetched.isNotEmpty()) yahooSpots = yahooSpots + fetched
            delay(15_000)
        }
    }

    val rawData = (uiState as? UiState.Success)?.data
    val mergedData = remember(rawData, liveQuote, activeIndex) {
        if (rawData != null && rawData.symbol == activeIndex) {
            val qSpot = liveQuote?.spotPrice?.takeIf { it.isFinite() && it > 0.0 }
            if (qSpot != null) rawData.copy(spotPrice = qSpot) else rawData
        } else null
    }

    val currentReading = remember(activeIndex, mergedData, yahooSpots) {
        computeLiveOiReading(activeIndex, mergedData, yahooSpots[activeIndex])
    }

    val setupCatalog = remember {
        listOf(
            OptionSetupRule(
                code = "S01",
                name = "Expiry Iron Condor (Nifty 4x Stop)",
                index = "NIFTY",
                mode = "LIVE",
                entryRule = "09:16 AM: Sell 0.5% OTM CE & PE, buy wings 1.5% further out at live bid/ask.",
                stopRule = "4x stop on sold legs; hold intact legs to 15:30 settlement.",
                targetRule = "Expiry close at 15:30; full premium decay.",
                statsWinRate = "404 expiries, 68% won, +₹649/lot (t 4.8)"
            ),
            OptionSetupRule(
                code = "S02",
                name = "Expiry Iron Condor (Sensex 3x Stop)",
                index = "SENSEX",
                mode = "LIVE",
                entryRule = "09:16 AM: Sell 0.5% OTM CE & PE, buy wings 1.5% further out.",
                stopRule = "3x stop on each sold leg; wings never sold early.",
                targetRule = "Expiry close at 15:30.",
                statsWinRate = "148 expiries, 66% won, +₹1,181/lot (t 4.1)"
            ),
            OptionSetupRule(
                code = "S03",
                name = "Hero Zero (13:15 Directional)",
                index = "NIFTY & SENSEX",
                mode = "PAPER",
                entryRule = "13:15 PM: Buy ATM or 0.25% OTM option in 13:15 direction (price vs VWAP) only if Ask <= 70% of fair value table.",
                stopRule = "Fixed small budget: 0.25% capital per expiry. Zero averaging.",
                targetRule = "Sell at 3x or exit at 15:15 sharp.",
                statsWinRate = "Tested 1,296 rules: 0.5-1% gap side has 5.2% 10x rate."
            ),
            OptionSetupRule(
                code = "S04",
                name = "First-Hour Bias (9:15-10:15)",
                index = "ALL INDICES",
                mode = "BIAS / FILTER",
                entryRule = "9:15-10:15 candle: green body >= 60% of range, range >= 1.2x 20-day avg.",
                stopRule = "Filter only: favours longs, warns against call selling/shorts.",
                targetRule = "73.2% closed higher on Nifty (41 days tested, p 0.004).",
                statsWinRate = "73% win edge as directional regime filter."
            ),
            OptionSetupRule(
                code = "S05",
                name = "15-Min EMA 9/21 Cross",
                index = "NIFTY, BANK NIFTY",
                mode = "PAPER",
                entryRule = "15-minute bar: EMA 9 crosses EMA 21 between 09:45 and 14:00. Enter at next bar open.",
                stopRule = "1.5x ATR(14) stop loss.",
                targetRule = "Target 2R, exit at 15:15.",
                statsWinRate = "97 trades, +0.08R edge. Paper tracking."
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
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    0 to "🧮 11 OI Formulas (Live)",
                    1 to "📑 v8 Setup Cards"
                ).forEach { (idx, label) ->
                    val isSelected = selectedTab == idx
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { selectedTab = idx }
                            .border(
                                1.dp,
                                if (isSelected) NeonCyan else BorderClr,
                                RoundedCornerShape(8.dp)
                            ),
                        color = if (isSelected) NeonCyan.copy(alpha = 0.15f) else BgCard2
                    ) {
                        Text(
                            text = label,
                            modifier = Modifier.padding(vertical = 8.dp),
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
            if (selectedTab == 0) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("NIFTY", "BANKNIFTY", "SENSEX").forEach { sym ->
                            val isSel = activeIndex == sym
                            FilterChip(
                                selected = isSel,
                                onClick = { viewModel.setSymbol(sym) },
                                label = { Text(sym, fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                item {
                    val isBull = currentReading.trendScore > 0
                    val isBear = currentReading.trendScore < 0
                    val trendColor = when {
                        isBull -> GreenUp
                        isBear -> RedDown
                        else -> NeonGold
                    }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = BgCard),
                        border = BorderStroke(1.dp, trendColor.copy(alpha = 0.65f))
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(
                                        text = "${currentReading.symbol} Live OI & Trend",
                                        fontWeight = FontWeight.ExtraBold,
                                        fontSize = 16.sp,
                                        color = TextHigh
                                    )
                                    Text(
                                        text = "Spot: ₹${"%,.2f".format(currentReading.spot)}",
                                        fontSize = 12.sp,
                                        color = TextMid
                                    )
                                    Text(
                                        text = currentReading.dataSource,
                                        fontSize = 10.sp,
                                        color = NeonCyan
                                    )
                                }

                                Surface(
                                    color = trendColor.copy(0.18f),
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, trendColor)
                                ) {
                                    Text(
                                        text = "F11 Score: ${if (currentReading.trendScore > 0) "+${currentReading.trendScore}" else "${currentReading.trendScore}"}",
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        fontWeight = FontWeight.ExtraBold,
                                        fontSize = 14.sp,
                                        color = trendColor
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            Divider(color = BorderClr, thickness = 0.5.dp)
                            Spacer(modifier = Modifier.height(8.dp))

                            Text(
                                text = "Verdict: ${currentReading.verdict}",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = trendColor
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Surface(
                                color = trendColor.copy(alpha = 0.12f),
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(0.5.dp, trendColor.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "Option Candidate: ${currentReading.recommendedOption}",
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                    color = TextHigh
                                )
                            }
                        }
                    }
                }

                item {
                    Text(
                        text = "🔬 The 11 Open-Interest Formulas (Live Sync)",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = NeonCyan
                    )
                }

                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = BgCard2),
                        border = BorderStroke(0.5.dp, BorderClr)
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            FormulaRow("F1/F2 Price & OI Chg", "${String.format(Locale.US, "%+.2f", currentReading.futurePriceChg)}% Price / ${String.format(Locale.US, "%+.2f", currentReading.futureOiChg)}% OI")
                            FormulaRow("F3 Build-Up Class", currentReading.buildupClass)
                            FormulaRow("F4 Put-Call Ratio (PCR)", "${currentReading.pcr} (${if (currentReading.pcr >= 1.1) "+1 Bullish" else if (currentReading.pcr <= 0.9) "-1 Bearish" else "0 Neutral"})")
                            FormulaRow("F5 Fresh Position (dPCR)", "${String.format(Locale.US, "%+.2f", currentReading.freshPosRatio)}")
                            FormulaRow("F6 Writer Bias", "${String.format(Locale.US, "%+.2f", currentReading.writerBias)} (${if (currentReading.writerBias >= 0.15) "Put Writing" else if (currentReading.writerBias <= -0.15) "Call Writing" else "Balanced"})")
                            FormulaRow("F7 Call & Put Wall", "Call: ${"%,.0f".format(currentReading.callWall)} / Put: ${"%,.0f".format(currentReading.putWall)}")
                            FormulaRow("F8 Max Pain Strike", "₹${"%,.0f".format(currentReading.maxPain)}")
                            FormulaRow("F10 Expected Move (ATM)", "±₹${currentReading.expectedMove} (${String.format(Locale.US, "%.2f", if (currentReading.spot > 0) currentReading.expectedMove / currentReading.spot * 100 else 0.0)}%)")
                        }
                    }
                }
            } else {
                item {
                    Text(
                        text = "🎯 Tested Option Setups (Expiry Condors, Hero-Zero, Biases)",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = NeonGold
                    )
                }

                items(setupCatalog) { setup ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = BgCard),
                        border = BorderStroke(1.dp, if (setup.mode == "LIVE") GreenUp.copy(0.4f) else BorderClr)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${setup.code}: ${setup.name}",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    color = TextHigh,
                                    modifier = Modifier.weight(1f)
                                )
                                Surface(
                                    color = if (setup.mode == "LIVE") GreenUp.copy(0.15f) else NeonGold.copy(0.15f),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        text = setup.mode,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (setup.mode == "LIVE") GreenUp else NeonGold
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text("Index: ${setup.index}", fontSize = 11.sp, color = NeonCyan)
                            Spacer(modifier = Modifier.height(8.dp))
                            Divider(color = BorderClr, thickness = 0.5.dp)
                            Spacer(modifier = Modifier.height(8.dp))

                            Text("• Entry: ${setup.entryRule}", fontSize = 11.sp, color = TextHigh.copy(alpha = 0.9f))
                            Spacer(modifier = Modifier.height(4.dp))
                            Text("• Stop: ${setup.stopRule}", fontSize = 11.sp, color = RedDown.copy(alpha = 0.9f))
                            Spacer(modifier = Modifier.height(4.dp))
                            Text("• Target / Exit: ${setup.targetRule}", fontSize = 11.sp, color = GreenUp.copy(alpha = 0.9f))
                            Spacer(modifier = Modifier.height(6.dp))
                            Surface(color = BgCard2, shape = RoundedCornerShape(6.dp)) {
                                Text(
                                    text = "📊 Historical Edge: ${setup.statsWinRate}",
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    fontSize = 10.sp,
                                    color = TextMid
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FormulaRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 11.sp, color = TextMid)
        Text(value, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = TextHigh)
    }
}
