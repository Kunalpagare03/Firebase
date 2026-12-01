package com.Kunal.stock.data

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

data class OptionDirectionalConsensus(
    val trendLabel: String = "UNAVAILABLE",
    val earlyReversalWatch: String = "NONE",
    val direction: String = "WAIT",
    val compositeScore: Double = 0.0,
    val priceActionScore: Double = 0.0,
    val trendEfficiency: Double = 0.0,
    val regressionFit: Double = 0.0,
    val structureScore: Double = 0.0,
    val supportResistanceScore: Double = 0.0,
    val optionFlowScore: Double = 0.0,
    val reversalScore: Double = 0.0,
    val evidenceStrength: Int = 0,
    val tradeEligible: Boolean = false,
    val blocker: String = "Waiting for live market evidence.",
    val evidence: List<String> = emptyList(),
    val rawDirection: String = "MIXED",
    val rawTrendLabel: String = "NEUTRAL",
    val rawCompositeScore: Double = 0.0,
    val rawOptionFlowScore: Double = 0.0,
    val shortTermReturn5mPct: Double? = null,
    val shortTermReturn15mPct: Double? = null,
    val emaRead: String = "Neutral",
    val rsiValue: Double? = null
)

object OptionSignalConsensus {
    private data class MinuteBar(
        val time: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double
    )

    private data class PriceFeatures(
        val momentum5: Double,
        val momentum15: Double,
        val acceleration: Double,
        val rsiTurn: Double,
        val macdScore: Double,
        val slopeScore: Double,
        val efficiency5: Double,
        val efficiency15: Double?,
        val regressionFit: Double,
        val atrPct: Double,
        val bars: List<MinuteBar>,
        val rsi: Double
    )

    fun evaluate(
        data: OptionSentimentData,
        spotQuoteFresh: Boolean,
        optionChainFresh: Boolean,
        nowMillis: Long = System.currentTimeMillis()
    ): OptionDirectionalConsensus {
        val bars = minuteBars(data.spotHistory, nowMillis)
        val latestSampleMillis = data.spotHistory.asSequence()
            .filter { it.time > 0L && it.value.isFinite() && it.value > 0.0 }
            .map { if (it.time < 100_000_000_000L) it.time * 1000L else it.time }
            .filter { it <= nowMillis + 60_000L }
            .maxOrNull() ?: nowMillis
        val sessionBars = if (bars.size >= 6) bars else minuteBars(data.spotHistory, latestSampleMillis)
        val price = priceFeatures(bars)
        val sessionPrice = price ?: priceFeatures(sessionBars)
        val momentumAvailable = price != null && bars.size >= 6
        val momentum5 = price?.momentum5 ?: sessionPrice?.momentum5 ?: 0.0
        val momentum15 = price?.momentum15 ?: sessionPrice?.momentum15 ?: 0.0
        val trendEfficiency = (price ?: sessionPrice)?.let {
            0.65 * it.efficiency5 + 0.35 * (it.efficiency15 ?: it.efficiency5)
        } ?: 0.0
        val priceActionScore = computePriceActionScore(price)
        val sessionPriceActionScore = if (price != null) priceActionScore else computePriceActionScore(sessionPrice)
        val structureScore = (
            0.42 * directionTextScore(data.chartTrend) +
                0.33 * directionTextScore(data.trendline) +
                0.25 * patternScore(data.chartPattern)
            ).coerceIn(-1.0, 1.0)
        val levelScore = supportResistanceScore(data, momentum5, sessionBars)
        val observedOptionFlowScore = optionFlowScore(data)
        val optionFlowScore = observedOptionFlowScore.takeIf { optionChainFresh } ?: 0.0
        val compositeScore = (
            0.34 * priceActionScore +
                0.23 * structureScore +
                0.19 * levelScore +
                0.24 * optionFlowScore
            ).coerceIn(-1.0, 1.0)
        val rawCompositeScore = (
            0.34 * sessionPriceActionScore +
                0.22 * structureScore +
                0.16 * levelScore +
                0.28 * observedOptionFlowScore
            ).coerceIn(-1.0, 1.0)

        val rsiTurn = price?.rsiTurn ?: sessionPrice?.rsiTurn ?: 0.0
        val reversalScore = (
            0.32 * ((price ?: sessionPrice)?.acceleration.orZero()) +
                0.22 * rsiTurn +
                0.18 * (price ?: sessionPrice)?.macdScore.orZero() +
                0.18 * levelScore +
                0.10 * optionFlowScore
            ).coerceIn(-1.0, 1.0)
        val broaderTrend = 0.60 * momentum15 + 0.40 * structureScore
        val earlyReversal = when {
            !spotQuoteFresh || !momentumAvailable -> "NONE"
            broaderTrend >= 0.18 && reversalScore <= -0.34 -> "EARLY BEARISH REVERSAL WATCH"
            broaderTrend <= -0.18 && reversalScore >= 0.34 -> "EARLY BULLISH REVERSAL WATCH"
            else -> "NONE"
        }
        val direction = when {
            compositeScore >= 0.22 -> "BULLISH"
            compositeScore <= -0.22 -> "BEARISH"
            else -> "MIXED"
        }
        val rawDirection = when {
            rawCompositeScore >= 0.14 -> "BULLISH"
            rawCompositeScore <= -0.14 -> "BEARISH"
            observedOptionFlowScore >= 0.18 -> "BULLISH"
            observedOptionFlowScore <= -0.18 -> "BEARISH"
            data.finalSignal.contains("Bull", ignoreCase = true) -> "BULLISH"
            data.finalSignal.contains("Bear", ignoreCase = true) -> "BEARISH"
            else -> "MIXED"
        }
        val rawTrendLabel = when {
            rawDirection == "BULLISH" && observedOptionFlowScore >= 0.2 -> "BULLISH · PRICE & OI SUPPORT"
            rawDirection == "BEARISH" && observedOptionFlowScore <= -0.2 -> "BEARISH · CALL WRITING & WEAKNESS"
            rawDirection == "BULLISH" -> "BULLISH TREND"
            rawDirection == "BEARISH" -> "BEARISH TREND"
            else -> "SIDEWAYS / RANGE-BOUND"
        }
        val trendLabel = when {
            !spotQuoteFresh -> "STALE · WAITING FOR LIVE PRICE"
            !optionChainFresh -> "WAIT · OPTION CHAIN STALE"
            !momentumAvailable -> "WAIT · COLLECTING PRICE HISTORY"
            earlyReversal != "NONE" -> "$earlyReversal · NOT CONFIRMED"
            direction == "BULLISH" -> "BULLISH · CONFLUENCE"
            direction == "BEARISH" -> "BEARISH · CONFLUENCE"
            else -> "MIXED / TRANSITION"
        }

        val hasChainEvidence = hasDirectionalChainEvidence(data)
        val priceAligned = abs(priceActionScore) >= 0.18 &&
            sign(priceActionScore) == sign(optionFlowScore)
        val structureAligned = abs(structureScore) >= 0.12 &&
            sign(structureScore) == sign(compositeScore)
        val levelsAligned = abs(levelScore) >= 0.18 &&
            sign(levelScore) == sign(compositeScore)
        val levelsOrStructureConfirm = structureAligned || levelsAligned
        val strongEvidenceConflict = listOf(
            priceActionScore to 0.45,
            structureScore to 0.35,
            levelScore to 0.35,
            optionFlowScore to 0.45
        ).any { (score, minimumStrength) ->
            abs(score) >= minimumStrength && sign(score) != sign(compositeScore)
        }
        val chainPremiumAvailable = when (direction) {
            "BULLISH" -> data.optionChain.any { row ->
                row.strike > 0.0 && row.strike.isFinite() &&
                    abs(row.strike - data.spotPrice) / data.spotPrice <= 0.015 &&
                    row.callLtp.isFinite() && row.callLtp > 0.0
            }
            "BEARISH" -> data.optionChain.any { row ->
                row.strike > 0.0 && row.strike.isFinite() &&
                    abs(row.strike - data.spotPrice) / data.spotPrice <= 0.015 &&
                    row.putLtp.isFinite() && row.putLtp > 0.0
            }
            else -> false
        }
        val strongMomentumAndFlow = abs(priceActionScore) >= 0.28 &&
            abs(optionFlowScore) >= 0.22 &&
            sign(priceActionScore) == sign(optionFlowScore)
        val evidenceGroups = listOf(
            abs(priceActionScore) >= 0.18,
            abs(structureScore) >= 0.12 || abs(levelScore) >= 0.18 || strongMomentumAndFlow,
            abs(optionFlowScore) >= 0.15
        ).count { it }

        val blocker = when {
            !spotQuoteFresh -> "WAIT: Angel One live underlying quote is stale or unavailable."
            !optionChainFresh -> "WAIT: option-chain snapshot is stale or unavailable."
            !momentumAvailable -> "WAIT: collect at least six recent one-minute price bars."
            !hasChainEvidence -> "WAIT: option-chain positioning evidence is incomplete."
            earlyReversal != "NONE" -> "WAIT: reversal risk is emerging; wait for price and chain confirmation."
            direction == "MIXED" -> "WAIT: combined price, structure, levels and chain score is not directional."
            !priceAligned -> "WAIT: price momentum and option-chain flow do not agree."
            strongEvidenceConflict -> "WAIT: a major price, structure, level or option-flow input opposes the combined bias."
            !levelsOrStructureConfirm && !strongMomentumAndFlow -> "WAIT: trendline/chart structure or support/resistance does not confirm."
            evidenceGroups < 3 -> "WAIT: fewer than three independent evidence groups confirm."
            !chainPremiumAvailable -> "WAIT: no near-ATM option premium is available from the chain."
            abs(compositeScore) < 0.24 -> "WAIT: confluence score is below the trade threshold."
            else -> ""
        }
        val tradeEligible = blocker.isEmpty()
        val displayPrice = price ?: sessionPrice
        val emaRead = if (displayPrice != null && displayPrice.bars.size >= 13) {
            val es = emaTrendScore(displayPrice.bars.map { it.close }, displayPrice.atrPct)
            when {
                es >= 0.15 -> "Bullish (EMA 5 > 13)"
                es <= -0.15 -> "Bearish (EMA 5 < 13)"
                else -> "Flat / Sideways"
            }
        } else {
            data.trendline.ifBlank { "Neutral" }
        }
        val evidence = buildList {
            if (price != null) {
                add(
                    "Price: 5m ${formatReturnPct(price.bars, 5)}, " +
                        "15m ${formatReturnPct(price.bars, 15)}; " +
                        "EMA/MACD/slope/RSI composite ${formatScore(priceActionScore)}"
                )
                add(
                    "Trend persistence: ER5 ${formatScore(price.efficiency5)}, " +
                        "ER15 ${price.efficiency15?.let(::formatScore) ?: "unavailable"}; " +
                        "log-price regression R² ${formatScore(price.regressionFit)}"
                )
            } else if (sessionPrice != null) {
                add(
                    "Last Session Price: 5m ${formatReturnPct(sessionPrice.bars, 5)}, " +
                        "15m ${formatReturnPct(sessionPrice.bars, 15)}; " +
                        "EMA/RSI composite ${formatScore(sessionPriceActionScore)}"
                )
            } else {
                add("Price momentum unavailable: insufficient recent one-minute bars")
            }
            add("Chart/trendline/pattern score ${formatScore(structureScore)} (${data.chartTrend} · ${data.trendline} · ${data.chartPattern})")
            add("Support/resistance score ${formatScore(levelScore)}")
            add("Early reversal score ${formatScore(reversalScore)}")
            add(if (optionChainFresh) {
                "Option-chain flow score ${formatScore(optionFlowScore)} · PCR OI ${formatMetric(data.pcrOi)}"
            } else {
                "Session option-chain flow ${formatScore(observedOptionFlowScore)} · PCR OI ${formatMetric(data.pcrOi)} (chain snapshot >6m old)"
            })
            if (earlyReversal != "NONE") {
                add("$earlyReversal · reversal score ${formatScore(reversalScore)}")
            }
        }
        return OptionDirectionalConsensus(
            trendLabel = trendLabel,
            earlyReversalWatch = earlyReversal,
            direction = direction,
            compositeScore = compositeScore,
            priceActionScore = priceActionScore,
            trendEfficiency = trendEfficiency,
            regressionFit = (price ?: sessionPrice)?.regressionFit ?: 0.0,
            structureScore = structureScore,
            supportResistanceScore = levelScore,
            optionFlowScore = optionFlowScore,
            reversalScore = reversalScore,
            evidenceStrength = (abs(compositeScore) * 100.0).toInt().coerceIn(0, 100),
            tradeEligible = tradeEligible,
            blocker = blocker,
            evidence = evidence,
            rawDirection = rawDirection,
            rawTrendLabel = rawTrendLabel,
            rawCompositeScore = rawCompositeScore,
            rawOptionFlowScore = observedOptionFlowScore,
            shortTermReturn5mPct = displayPrice?.let { returnFraction(it.bars, 5)?.times(100.0) },
            shortTermReturn15mPct = displayPrice?.let { returnFraction(it.bars, 15)?.times(100.0) },
            emaRead = emaRead,
            rsiValue = displayPrice?.rsi
        )
    }

    private fun computePriceActionScore(price: PriceFeatures?): Double {
        if (price == null) return 0.0
        val emaScore = emaTrendScore(price.bars.map { it.close }, price.atrPct)
        val rsiScore = ((price.rsi - 50.0) / 22.0).coerceIn(-1.0, 1.0)
        val efficiency = 0.65 * price.efficiency5 + 0.35 * (price.efficiency15 ?: price.efficiency5)
        return (
            0.30 * price.momentum5 +
                0.16 * price.momentum15 +
                0.12 * emaScore +
                0.10 * price.macdScore +
                0.08 * price.slopeScore +
                0.08 * rsiScore +
                0.16 * efficiency
            ).coerceIn(-1.0, 1.0)
    }

    fun buildLiveSignal(
        data: OptionSentimentData,
        consensus: OptionDirectionalConsensus
    ): LiveTradeSignal {
        if (!consensus.tradeEligible || data.spotPrice <= 0.0) return LiveTradeSignal()
        val optionType = if (consensus.direction == "BULLISH") "CE" else "PE"
        return constructOptionSignal(data, consensus, optionType, action = if (optionType == "CE") "BUY CALL" else "BUY PUT")
    }

    /**
     * Builds a concrete CE or PE contract watch even when the strict live auto-execution gate
     * is in WAIT state (e.g. market closed, consolidating range, or missing one pillar).
     */
    fun buildWatchSignal(
        data: OptionSentimentData,
        consensus: OptionDirectionalConsensus
    ): LiveTradeSignal {
        if (consensus.tradeEligible) return buildLiveSignal(data, consensus)
        if (data.spotPrice <= 0.0 || data.optionChain.isEmpty()) return LiveTradeSignal()

        val inferredDirection = when {
            consensus.rawDirection == "BULLISH" -> "CE"
            consensus.rawDirection == "BEARISH" -> "PE"
            data.deepDirection.contains("CALL", ignoreCase = true) -> "CE"
            data.deepDirection.contains("PUT", ignoreCase = true) -> "PE"
            consensus.rawOptionFlowScore >= 0.05 -> "CE"
            consensus.rawOptionFlowScore <= -0.05 -> "PE"
            data.pcrOi > 1.05 -> "CE"
            data.pcrOi in 0.01..0.95 -> "PE"
            data.finalSignal.contains("Bull", ignoreCase = true) -> "CE"
            else -> "PE"
        }

        val primary = constructOptionSignal(
            data,
            consensus,
            inferredDirection,
            action = if (inferredDirection == "CE") "WATCH CALL" else "WATCH PUT",
            maxStrikeDistancePct = 0.025
        )
        if (primary.strike > 0.0) return primary

        val altSide = if (inferredDirection == "CE") "PE" else "CE"
        return constructOptionSignal(
            data,
            consensus,
            altSide,
            action = if (altSide == "CE") "WATCH CALL" else "WATCH PUT",
            maxStrikeDistancePct = 0.03
        )
    }

    private fun constructOptionSignal(
        data: OptionSentimentData,
        consensus: OptionDirectionalConsensus,
        optionType: String,
        action: String,
        maxStrikeDistancePct: Double = 0.015
    ): LiveTradeSignal {
        val optionRow = data.optionChain
            .filter { row ->
                row.strike > 0.0 && row.strike.isFinite() &&
                    abs(row.strike - data.spotPrice) / data.spotPrice <= maxStrikeDistancePct &&
                    (if (optionType == "CE") row.callLtp else row.putLtp) > 0.0
            }
            .minByOrNull { abs(it.strike - data.spotPrice) }
            ?: return LiveTradeSignal()
        val entryPremium = if (optionType == "CE") optionRow.callLtp else optionRow.putLtp
        if (!entryPremium.isFinite() || entryPremium <= 0.0) return LiveTradeSignal()

        val price = priceFeatures(minuteBars(data.spotHistory, System.currentTimeMillis()))
        val atrMove = max(data.spotPrice * (price?.atrPct ?: 0.003) * 1.5, data.spotPrice * 0.002)
        val support = data.supportZones.filter { it.isFinite() && it > 0.0 && it < data.spotPrice }
            .maxOrNull()
        val resistance = data.resistanceZones.filter { it.isFinite() && it > data.spotPrice }
            .minOrNull()
        val targetSpot = if (optionType == "CE") {
            resistance?.takeIf { it - data.spotPrice in (data.spotPrice * 0.0015)..(atrMove * 3.0) }
                ?: (data.spotPrice + atrMove)
        } else {
            support?.takeIf { data.spotPrice - it in (data.spotPrice * 0.0015)..(atrMove * 3.0) }
                ?: (data.spotPrice - atrMove)
        }
        val stopLossSpot = if (optionType == "CE") {
            support?.takeIf { data.spotPrice - it in (data.spotPrice * 0.001)..(atrMove * 2.0) }
                ?: (data.spotPrice - max(atrMove / 1.5, data.spotPrice * 0.001))
        } else {
            resistance?.takeIf { it - data.spotPrice in (data.spotPrice * 0.001)..(atrMove * 2.0) }
                ?: (data.spotPrice + max(atrMove / 1.5, data.spotPrice * 0.001))
        }
        val favorableMove = abs(targetSpot - data.spotPrice)
        val adverseMove = abs(stopLossSpot - data.spotPrice)
        val delta = abs(if (optionType == "CE") data.callDelta else data.putDelta)
            .takeIf { it in 0.05..1.0 } ?: 0.50
        val gamma = abs(data.gamma).takeIf { it.isFinite() } ?: 0.0
        val rewardPremium = premiumMove(delta, gamma, favorableMove).coerceIn(entryPremium * 0.12, entryPremium * 1.50)
        val riskPremium = premiumMove(delta, gamma, adverseMove).coerceIn(entryPremium * 0.10, entryPremium * 0.80)
        val targetPremium = entryPremium + rewardPremium
        val stopLossPremium = max(0.01, entryPremium - riskPremium)
        val ratio = rewardPremium / riskPremium
        val strikeLabel = if (optionRow.strike % 1.0 == 0.0) {
            optionRow.strike.toLong().toString()
        } else {
            String.format(Locale.US, "%.1f", optionRow.strike)
        }
        val strength = if (consensus.tradeEligible) {
            consensus.evidenceStrength
        } else {
            (abs(consensus.rawCompositeScore) * 100.0).toInt().coerceIn(20, 85)
        }
        return LiveTradeSignal(
            recommendedContract = "${data.symbol} $strikeLabel $optionType",
            action = action,
            optionType = optionType,
            strike = optionRow.strike,
            entrySpot = data.spotPrice,
            targetSpot = targetSpot,
            stopLossSpot = stopLossSpot,
            estimatedPremium = entryPremium,
            targetPremium = targetPremium,
            stopLossPremium = stopLossPremium,
            riskRewardRatio = String.format(Locale.US, "%.2f:1", ratio),
            confidenceScore = strength
        )
    }

    private fun premiumMove(delta: Double, gamma: Double, spotMove: Double): Double =
        delta * spotMove + 0.5 * gamma * spotMove * spotMove

    private fun minuteBars(points: List<ChartPoint>, nowMillis: Long): List<MinuteBar> {
        val samples = points.mapNotNull { point ->
            if (!point.value.isFinite() || point.value <= 0.0 || point.time <= 0L) return@mapNotNull null
            val timestamp = if (point.time < 100_000_000_000L) point.time * 1000L else point.time
            if (timestamp > nowMillis + 60_000L || timestamp < nowMillis - 2 * 60 * 60 * 1000L) {
                return@mapNotNull null
            }
            timestamp to point.value
        }.sortedBy { it.first }
        val grouped = samples.groupBy { Math.floorDiv(it.first, 60_000L) * 60_000L }
        return grouped.entries.sortedBy { it.key }.map { (minute, values) ->
            MinuteBar(
                time = minute,
                open = values.first().second,
                high = values.maxOf { it.second },
                low = values.minOf { it.second },
                close = values.last().second
            )
        }
    }

    private fun priceFeatures(bars: List<MinuteBar>): PriceFeatures? {
        if (bars.size < 6) return null
        val fiveMinuteReturn = returnFraction(bars, 5) ?: return null
        val fifteenMinuteReturn = returnFraction(bars, 15)
        val recentBars = bars.takeLast(15)
        val ranges = recentBars.mapIndexed { index, bar ->
            val previousClose = recentBars.getOrNull(index - 1)?.close ?: bar.open
            max(bar.high - bar.low, max(abs(bar.high - previousClose), abs(bar.low - previousClose))) / bar.close
        }
        val atrPct = ranges.filter { it.isFinite() && it >= 0.0 }.average().takeIf { it.isFinite() }
            ?.coerceAtLeast(0.00015) ?: 0.00015
        val normalized5 = tanh(fiveMinuteReturn / (atrPct * sqrt(5.0) * 1.25))
        val normalized15 = fifteenMinuteReturn?.let {
            tanh(it / (atrPct * sqrt(15.0) * 1.25))
        } ?: 0.0
        val rsi = rsi(bars.takeLast(8).map { it.close })
        val priorRsi = if (bars.size >= 13) rsi(bars.dropLast(5).takeLast(8).map { it.close }) else rsi
        val closes = bars.map { it.close }
        val regressionTrend = regressionTrend(bars, atrPct)
        return PriceFeatures(
            momentum5 = normalized5,
            momentum15 = normalized15,
            acceleration = (normalized5 - normalized15).coerceIn(-1.0, 1.0),
            rsiTurn = ((rsi - priorRsi) / 18.0).coerceIn(-1.0, 1.0),
            macdScore = macdHistogramScore(closes, atrPct),
            slopeScore = regressionTrend.score,
            efficiency5 = directionalEfficiency(bars, 5) ?: 0.0,
            efficiency15 = directionalEfficiency(bars, 15),
            regressionFit = regressionTrend.fit,
            atrPct = atrPct,
            bars = bars,
            rsi = rsi
        )
    }

    private fun returnFraction(bars: List<MinuteBar>, minutes: Int): Double? {
        if (bars.size < 3) return null
        val latest = bars.last()
        val targetTime = latest.time - minutes * 60_000L
        val previous = bars.lastOrNull { it.time <= targetTime } ?: return null
        val elapsedMinutes = (latest.time - previous.time) / 60_000.0
        if (elapsedMinutes < minutes * 0.55 || elapsedMinutes > minutes * 1.8) return null
        return latest.close / previous.close - 1.0
    }

    private fun formatReturnPct(bars: List<MinuteBar>, minutes: Int): String =
        returnFraction(bars, minutes)?.let { formatPct(it * 100.0) } ?: "unavailable"

    private fun emaTrendScore(closes: List<Double>, atrPct: Double): Double {
        if (closes.size < 13) return 0.0
        val ema5 = ema(closes, 5)
        val ema13 = ema(closes, 13)
        return tanh(((ema5 - ema13) / closes.last()) / (atrPct * 1.5))
    }

    private fun macdHistogramScore(closes: List<Double>, atrPct: Double): Double {
        if (closes.size < 34) return 0.0
        val macd = (26..closes.lastIndex).map { end ->
            val sample = closes.subList(0, end + 1)
            ema(sample, 12) - ema(sample, 26)
        }
        val histogram = macd.last() - ema(macd, 9)
        return tanh(histogram / (closes.last() * atrPct * 0.35))
    }

    private data class RegressionTrend(val score: Double, val fit: Double)

    private fun regressionTrend(bars: List<MinuteBar>, atrPct: Double): RegressionTrend {
        val sample = bars.takeLast(15)
        if (sample.size < 6 || sample.any { it.close <= 0.0 }) return RegressionTrend(0.0, 0.0)
        if (sample.zipWithNext().any { (left, right) -> right.time - left.time > 240_000L }) {
            return RegressionTrend(0.0, 0.0)
        }
        val x = sample.map { (it.time - sample.first().time) / 60_000.0 }
        val y = sample.map { ln(it.close) }
        val xMean = x.average()
        val yMean = y.average()
        var covariance = 0.0
        var xVariance = 0.0
        var yVariance = 0.0
        sample.indices.forEach { index ->
            val dx = x[index] - xMean
            val dy = y[index] - yMean
            covariance += dx * dy
            xVariance += dx * dx
            yVariance += dy * dy
        }
        if (xVariance == 0.0 || yVariance == 0.0) return RegressionTrend(0.0, 0.0)
        val slopePerMinute = covariance / xVariance
        val rSquared = (covariance * covariance / (xVariance * yVariance)).coerceIn(0.0, 1.0)
        val score = tanh(slopePerMinute / (atrPct * 0.35)) * sqrt(rSquared)
        return RegressionTrend(score.coerceIn(-1.0, 1.0), rSquared)
    }

    private fun directionalEfficiency(bars: List<MinuteBar>, minutes: Int): Double? {
        if (bars.size < 4) return null
        val latest = bars.last()
        val targetTime = latest.time - minutes * 60_000L
        val startIndex = bars.indexOfLast { it.time <= targetTime }
        if (startIndex < 0) return null
        val sample = bars.subList(startIndex, bars.size)
        val elapsedMinutes = (latest.time - sample.first().time) / 60_000.0
        if (elapsedMinutes < minutes * 0.55 || elapsedMinutes > minutes * 1.8 ||
            sample.zipWithNext().any { (left, right) -> right.time - left.time > 240_000L }
        ) return null
        val pathLength = sample.zipWithNext().sumOf { (left, right) -> abs(right.close - left.close) }
        if (pathLength <= 0.0) return 0.0
        return ((sample.last().close - sample.first().close) / pathLength).coerceIn(-1.0, 1.0)
    }

    private fun ema(values: List<Double>, period: Int): Double {
        val alpha = 2.0 / (period + 1.0)
        var result = values.take(period).average()
        for (index in period until values.size) {
            result = alpha * values[index] + (1.0 - alpha) * result
        }
        return result
    }

    private fun rsi(values: List<Double>): Double {
        if (values.size < 3) return 50.0
        val changes = values.zipWithNext { previous, current -> current - previous }
        val gains = changes.sumOf { max(0.0, it) } / changes.size
        val losses = changes.sumOf { max(0.0, -it) } / changes.size
        if (losses == 0.0) return if (gains == 0.0) 50.0 else 100.0
        return 100.0 - 100.0 / (1.0 + gains / losses)
    }

    private fun supportResistanceScore(
        data: OptionSentimentData,
        momentum: Double,
        bars: List<MinuteBar>
    ): Double {
        val spot = data.spotPrice
        if (spot <= 0.0) return 0.0
        val localPivots = bars.drop(1).dropLast(1).mapIndexedNotNull { index, bar ->
            val centerIndex = index + 1
            val before = bars[centerIndex - 1]
            val after = bars[centerIndex + 1]
            when {
                bar.low <= before.low && bar.low <= after.low -> true to bar.low
                bar.high >= before.high && bar.high >= after.high -> false to bar.high
                else -> null
            }
        }
        val supports = (data.supportZones + localPivots.filter { it.first }.map { it.second })
            .filter { it.isFinite() && it > 0.0 }
        val resistances = (data.resistanceZones + localPivots.filterNot { it.first }.map { it.second })
            .filter { it.isFinite() && it > 0.0 }
        val supportBelow = supports.filter { it <= spot }.maxOrNull()
        val supportAbove = supports.filter { it > spot }.minOrNull()
        val resistanceBelow = resistances.filter { it < spot }.maxOrNull()
        val resistanceAbove = resistances.filter { it >= spot }.minOrNull()
        val nearbySupport = listOfNotNull(supportBelow, supportAbove).minByOrNull { abs(spot - it) }
        val nearbyResistance = listOfNotNull(resistanceBelow, resistanceAbove).minByOrNull { abs(spot - it) }
        val supportDistance = nearbySupport?.let { abs(spot - it) / spot }
        val resistanceDistance = nearbyResistance?.let { abs(it - spot) / spot }
        return when {
            resistanceBelow != null && spot > resistanceBelow * 1.001 && momentum > 0.12 -> 0.9
            supportAbove != null && spot < supportAbove * 0.999 && momentum < -0.12 -> -0.9
            supportBelow != null && supportDistance != null && supportDistance <= 0.003 && momentum > 0.12 -> 0.72
            resistanceAbove != null && resistanceDistance != null && resistanceDistance <= 0.003 && momentum < -0.12 -> -0.72
            supportDistance != null && supportDistance <= 0.003 && momentum < -0.3 -> -0.35
            resistanceDistance != null && resistanceDistance <= 0.003 && momentum > 0.3 -> 0.35
            else -> 0.0
        }
    }

    private fun optionFlowScore(data: OptionSentimentData): Double {
        val nearRows = data.optionChain.filter {
            it.strike > 0.0 && data.spotPrice > 0.0 &&
                abs(it.strike - data.spotPrice) / data.spotPrice <= 0.025
        }
        var weightedFlow = 0.0
        var totalWeight = 0.0
        var netPutDelta = 0L
        var netCallDelta = 0L
        nearRows.forEach { row ->
            val callSignal = buildupUnderlyingScore(row.callBuild, isCall = true)
            val putSignal = buildupUnderlyingScore(row.putBuild, isCall = false)
            val callWeight = max(abs(row.callOiChange).toDouble(), if (callSignal != 0.0) 1.0 else 0.0)
            val putWeight = max(abs(row.putOiChange).toDouble(), if (putSignal != 0.0) 1.0 else 0.0)
            weightedFlow += callSignal * callWeight + putSignal * putWeight
            totalWeight += callWeight + putWeight
            netCallDelta += row.callOiChange
            netPutDelta += row.putOiChange
        }
        val buildupScore = if (totalWeight > 0.0) weightedFlow / totalWeight else 0.0
        val totalAbsDelta = (abs(netPutDelta) + abs(netCallDelta)).toDouble()
        val oiChangeImbalance = if (totalAbsDelta > 0.0) {
            ((netPutDelta - netCallDelta) / totalAbsDelta).coerceIn(-1.0, 1.0)
        } else 0.0
        val pcrOiScore = ratioScore(data.pcrOi)
        val pcrVolumeScore = ratioScore(data.pcrVolume)
        val narrativeScore = when {
            containsAny(data.oiDirectionalRead, "bullish", "put-side support", "put writing", "put writers") -> 0.55
            containsAny(data.oiDirectionalRead, "bearish", "call-side resistance", "call writing", "call writers") -> -0.55
            containsAny(data.oiBuildupOverall, "bullish") -> 0.45
            containsAny(data.oiBuildupOverall, "bearish") -> -0.45
            else -> 0.0
        }
        return if (abs(buildupScore) > 0.01) {
            (
                0.60 * buildupScore +
                    0.10 * oiChangeImbalance +
                    0.15 * pcrOiScore +
                    0.07 * pcrVolumeScore +
                    0.08 * narrativeScore
                ).coerceIn(-1.0, 1.0)
        } else {
            (
                0.35 * oiChangeImbalance +
                    0.35 * pcrOiScore +
                    0.15 * pcrVolumeScore +
                    0.15 * narrativeScore
                ).coerceIn(-1.0, 1.0)
        }
    }

    private fun hasDirectionalChainEvidence(data: OptionSentimentData): Boolean {
        val hasUsableRows = data.optionChain.any {
            it.strike > 0.0 && it.strike.isFinite() &&
                (it.totalOi > 0L || it.callOiChange != 0L || it.putOiChange != 0L ||
                    it.callBuild.isNotBlank() || it.putBuild.isNotBlank())
        }
        return hasUsableRows || data.pcrOi > 0.0 || data.pcrVolume > 0.0 ||
            data.oiDirectionalRead.isNotBlank()
    }

    private fun buildupUnderlyingScore(value: String, isCall: Boolean): Double {
        val text = value.lowercase(Locale.US)
        if (text.contains("long buildup")) return if (isCall) 1.0 else -1.0
        if (text.contains("short buildup")) return if (isCall) -1.0 else 1.0
        if (text.contains("short covering")) return if (isCall) 1.0 else -1.0
        if (text.contains("long unwinding")) return if (isCall) -1.0 else 1.0
        return 0.0
    }

    private fun ratioScore(value: Double): Double {
        if (!value.isFinite() || value <= 0.0) return 0.0
        return tanh(ln(value) / ln(1.35))
    }

    private fun directionTextScore(value: String): Double = when {
        containsAny(value, "bullish", "uptrend", "higher high", "breakout up") -> 1.0
        containsAny(value, "bearish", "downtrend", "lower low", "breakdown") -> -1.0
        else -> 0.0
    }

    private fun patternScore(value: String): Double = when {
        containsAny(value, "double-bottom", "bull flag", "bullish engulf", "inverse head", "ascending triangle", "bullish breakout") -> 1.0
        containsAny(value, "double-top", "bear flag", "bearish engulf", "head and shoulders", "descending triangle", "bearish breakdown") -> -1.0
        else -> directionTextScore(value) * 0.6
    }

    private fun containsAny(value: String, vararg phrases: String): Boolean {
        val text = value.lowercase(Locale.US)
        return phrases.any { text.contains(it) }
    }

    private fun sign(value: Double): Int = when {
        value > 0.0 -> 1
        value < 0.0 -> -1
        else -> 0
    }

    private fun formatPct(value: Double): String = String.format(Locale.US, "%+.3f%%", value)
    private fun formatScore(value: Double): String = String.format(Locale.US, "%+.2f", value)
    private fun formatMetric(value: Double): String =
        if (value.isFinite() && value > 0.0) String.format(Locale.US, "%.2f", value) else "unavailable"

    private fun Double?.orZero(): Double = this ?: 0.0
}
