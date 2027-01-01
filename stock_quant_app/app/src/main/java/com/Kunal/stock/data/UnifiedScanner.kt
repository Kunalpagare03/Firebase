package com.Kunal.stock.data

import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale

enum class UnifiedHorizon(val label: String, val minimumQualityChecks: Int) {
    INTRADAY("INTRADAY", 4),
    SWING("SWING", 3),
    POSITIONAL("POSITIONAL", 4),
    LONG_TERM("LONG-TERM", 5)
}

data class UnifiedScannerSignal(
    val id: String,
    val symbol: String,
    val sector: String,
    val horizon: UnifiedHorizon,
    val source: String,
    val setup: String,
    val action: String,
    val price: Double,
    val score: Double,
    val stopLoss: Double = 0.0,
    val target: Double = 0.0,
    val summary: String,
    val qualityChecksMet: Int = 0
)

fun liveScannerQualityChecks(item: StockScanItem, nowMillis: Long = System.currentTimeMillis()): Int? {
    val price = item.close.takeIf { it > 0.0 } ?: item.entry
    val rawScore = maxOf(item.score, item.baseScore)
    val riskReward = item.riskReward.takeIf { it > 0.0 }
        ?: if (item.stopLoss > 0.0 && item.targetPrice > price) {
            (item.targetPrice - price) / (price - item.stopLoss).coerceAtLeast(0.01)
        } else 0.0
    val bullishBuy = item.recommendation.contains("BUY", ignoreCase = true) &&
        !item.recommendation.contains("SELL", ignoreCase = true) &&
        !item.analysisSide.equals("Bearish", ignoreCase = true)

    if (!bullishBuy ||
        item.symbol.isBlank() ||
        price <= 0.0 ||
        item.stopLoss <= 0.0 ||
        item.stopLoss >= price ||
        item.targetPrice <= price ||
        !isRecentMarketBar(item.barDate, nowMillis)
    ) return null

    return listOf(
        rawScore >= 8 || (item.baseBreakout && item.baseScore >= 4),
        item.volumeRatio >= 1.5,
        item.rsi14 in 50.0..68.0,
        item.ema20 > 0.0 && price > item.ema20 && item.changePct in 0.1..5.0,
        riskReward.isFinite() && riskReward >= 1.0
    ).count { it }
}

fun chartLinkQualityChecks(signal: PlaybookSignal): Int? {
    val price = signal.currentPrice.takeIf { it > 0.0 } ?: signal.signalClose
    if (signal.aiAction != "BUY" ||
        signal.symbol.isBlank() ||
        price <= 0.0 ||
        signal.stopLoss <= 0.0 ||
        signal.stopLoss >= price ||
        signal.refTarget1 <= price
    ) return null

    val riskReward = (signal.refTarget1 - price) / (price - signal.stopLoss)
    if (!riskReward.isFinite() || riskReward < 1.0) return null
    val isDipSetup = signal.setup in setOf(
        PlaybookSetup.A,
        PlaybookSetup.N01,
        PlaybookSetup.N03,
        PlaybookSetup.N04,
        PlaybookSetup.N08,
        PlaybookSetup.SWING_1,
        PlaybookSetup.SWING_2
    )
    val rsiHealthy = if (isDipSetup) {
        signal.rsi14 in 15.0..68.0
    } else {
        signal.rsi14 in 45.0..68.0
    }
    return listOf(
        signal.setup.proven,
        signal.strengthRank >= 80,
        signal.niftyAbove200,
        signal.dailyValueCr >= 10.0,
        rsiHealthy
    ).count { it }
}

fun earlyRadarQualityChecks(candidate: EarlySetupCandidate): Int? {
    if (candidate.symbol.isBlank() || candidate.close <= 0.0) return null
    return listOf(
        candidate.score >= 75,
        candidate.distanceToPivotPct in 0.0..3.0,
        candidate.change5dPct > 0.0,
        candidate.volumeRatio >= 1.5,
        candidate.rsi14 in 50.0..68.0
    ).count { it }
}

fun longTermQualityChecks(
    qualityPassed: Boolean,
    roce5Yr: Double,
    roceMin: Double,
    salesGrowth: Double,
    patGrowth: Double,
    debtEquity: Double,
    cfoPat: Double
): Int {
    if (!qualityPassed) return 0
    return listOf(
        roce5Yr >= 20.0 && roceMin >= 15.0,
        salesGrowth >= 10.0,
        patGrowth >= 10.0,
        debtEquity <= 0.5,
        cfoPat >= 0.8
    ).count { it }
}

fun selectHighConvictionSignals(
    signals: List<UnifiedScannerSignal>,
    maxPerHorizon: Int = 5
): List<UnifiedScannerSignal> {
    if (maxPerHorizon <= 0) return emptyList()
    return signals
        .filter {
            it.qualityChecksMet >= it.horizon.minimumQualityChecks &&
                it.price > 0.0 &&
                it.action != "SKIP" &&
                it.action != "WAIT"
        }
        .groupBy { it.horizon }
        .values
        .flatMap { horizonSignals ->
            horizonSignals
                .groupBy { it.symbol }
                .values
                .mapNotNull { sameSymbol -> sameSymbol.maxByOrNull { it.qualityChecksMet * 100 + it.score.toInt() } }
                .sortedWith(
                    compareByDescending<UnifiedScannerSignal> { it.qualityChecksMet }
                        .thenByDescending { it.score }
                        .thenBy { it.symbol }
                )
                .take(maxPerHorizon)
        }
        .sortedWith(compareBy<UnifiedScannerSignal> { it.horizon.ordinal }.thenByDescending { it.qualityChecksMet })
}

fun unifiedHorizonFromText(value: String): UnifiedHorizon {
    val normalized = value.uppercase()
    return when {
        "INTRADAY" in normalized -> UnifiedHorizon.INTRADAY
        "SWING" in normalized -> UnifiedHorizon.SWING
        "LONG" in normalized -> UnifiedHorizon.LONG_TERM
        else -> UnifiedHorizon.POSITIONAL
    }
}

fun mergeScannerSignals(
    liveScans: List<StockScanItem>,
    playbookSignals: List<PlaybookSignal>,
    earlyCandidates: List<EarlySetupCandidate>,
    nowMillis: Long = System.currentTimeMillis()
): List<UnifiedScannerSignal> = buildList {
    liveScans.forEach { item ->
        val checks = liveScannerQualityChecks(item, nowMillis) ?: return@forEach
        add(
            UnifiedScannerSignal(
                id = "live:${item.symbol}:${item.pattern}:${item.recommendation}",
                symbol = item.symbol,
                sector = item.sector,
                horizon = unifiedHorizonFromText("${item.pattern} ${item.recommendation}"),
                source = "Live Scanner",
                setup = item.pattern.ifBlank { item.chartPattern.ifBlank { "Live setup" } },
                action = item.recommendation.ifBlank { "WATCH" },
                price = item.close.takeIf { it > 0.0 } ?: item.entry,
                score = item.score.toDouble(),
                stopLoss = item.stopLoss,
                target = item.targetPrice,
                summary = item.signals.joinToString(" · ").ifBlank { item.recommendation },
                qualityChecksMet = checks
            )
        )
    }
    playbookSignals.forEach { signal ->
        val checks = chartLinkQualityChecks(signal) ?: return@forEach
        add(
            UnifiedScannerSignal(
                id = "chartlink:${signal.id}",
                symbol = signal.symbol,
                sector = signal.sector,
                horizon = unifiedHorizonFromText(signal.horizon),
                source = "ChartLink",
                setup = signal.setup.label,
                action = signal.aiAction,
                price = signal.currentPrice.takeIf { it > 0.0 } ?: signal.signalClose,
                score = signal.techScore,
                stopLoss = signal.stopLoss,
                target = signal.refTarget1,
                summary = signal.aiReason.ifBlank { signal.aiNote },
                qualityChecksMet = checks
            )
        )
    }
    earlyCandidates.forEach { candidate ->
        val checks = earlyRadarQualityChecks(candidate) ?: return@forEach
        add(
            UnifiedScannerSignal(
                id = "early:${candidate.symbol}:${candidate.stage}",
                symbol = candidate.symbol,
                sector = candidate.sector,
                horizon = UnifiedHorizon.SWING,
                source = "ChartLink Early Radar",
                setup = candidate.stage,
                action = "WATCH",
                price = candidate.close,
                score = candidate.score.toDouble(),
                target = candidate.pivot,
                summary = candidate.reasons.joinToString(" · "),
                qualityChecksMet = checks
            )
        )
    }
}

private fun isRecentMarketBar(date: String, nowMillis: Long): Boolean {
    if (date.isBlank()) return false
    val parsed = try {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(date)
    } catch (_: ParseException) {
        null
    } ?: return false
    val age = nowMillis - parsed.time
    return age >= -24 * 60 * 60 * 1000L && age <= 4 * 24 * 60 * 60 * 1000L
}
