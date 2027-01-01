package com.Kunal.stock.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class UnifiedScannerTest {
    @Test
    fun combinesOnlyQualifiedLiveChartLinkAndEarlyRadarSignals() {
        val signals = mergeScannerSignals(
            liveScans = listOf(strongLiveCandidate()),
            playbookSignals = listOf(
                PlaybookSignal(
                    id = "XYZ_SWING",
                    symbol = "XYZ",
                    sector = "Technology",
                    setup = PlaybookSetup.SWING_1,
                    horizon = "SWING",
                    techScore = 85.0,
                    signalClose = 240.0,
                    currentPrice = 240.0,
                    stopLoss = 216.0,
                    refTarget1 = 264.0,
                    aiAction = "BUY",
                    niftyAbove200 = true,
                    strengthRank = 90,
                    rsi14 = 60.0,
                    dailyValueCr = 30.0
                )
            ),
            earlyCandidates = listOf(
                EarlySetupCandidate(
                    symbol = "DEF",
                    sector = "Technology",
                    stage = "PRE-BREAKOUT WATCH",
                    score = 78,
                    close = 80.0,
                    pivot = 84.0,
                    distanceToPivotPct = 2.5,
                    change5dPct = 2.0,
                    rsi14 = 55.0,
                    volumeRatio = 1.8,
                    reasons = listOf("Near pivot")
                )
            )
        )

        assertEquals(3, signals.size)
        assertEquals(UnifiedHorizon.INTRADAY, signals[0].horizon)
        assertEquals(UnifiedHorizon.SWING, signals[1].horizon)
        assertEquals("ChartLink Early Radar", signals[2].source)
        assertTrue(signals.all { it.qualityChecksMet == 5 && it.symbol.isNotBlank() })
    }

    @Test
    fun excludesWeakOrStaleLiveScannerItems() {
        val candidate = strongLiveCandidate()
        val now = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            .parse("2026-01-10")!!
            .time

        assertEquals(4, liveScannerQualityChecks(candidate.copy(barDate = "2026-01-10", volumeRatio = 1.1), now))
        assertEquals(4, liveScannerQualityChecks(candidate.copy(barDate = "2026-01-10", rsi14 = 74.0), now))
        assertNull(liveScannerQualityChecks(candidate.copy(barDate = "2026-01-01"), now))
    }

    @Test
    fun capsPicksPerHorizonAndDeduplicatesSymbols() {
        val signals = (1..7).map { index ->
            UnifiedScannerSignal(
                id = "signal-$index",
                symbol = if (index == 7) "STK1" else "STK$index",
                sector = "Technology",
                horizon = UnifiedHorizon.SWING,
                source = "ChartLink",
                setup = "Setup $index",
                action = "BUY",
                price = 100.0,
                score = 80.0,
                summary = "Qualified",
                qualityChecksMet = 5
            )
        }

        val selected = selectHighConvictionSignals(signals, maxPerHorizon = 5)

        assertEquals(5, selected.size)
        assertEquals(1, selected.count { it.symbol == "STK1" })
        assertEquals(5, selected.first { it.symbol == "STK1" }.qualityChecksMet)
    }

    @Test
    fun appliesDifferentQualityFloorsForEachHorizon() {
        fun signal(id: String, horizon: UnifiedHorizon, checks: Int) = UnifiedScannerSignal(
            id = id,
            symbol = id,
            sector = "Technology",
            horizon = horizon,
            source = "Test",
            setup = "Test setup",
            action = "BUY",
            price = 100.0,
            score = 80.0,
            summary = "Test",
            qualityChecksMet = checks
        )

        val selected = selectHighConvictionSignals(
            listOf(
                signal("swing3", UnifiedHorizon.SWING, 3),
                signal("swing2", UnifiedHorizon.SWING, 2),
                signal("positional4", UnifiedHorizon.POSITIONAL, 4),
                signal("positional3", UnifiedHorizon.POSITIONAL, 3),
                signal("intraday4", UnifiedHorizon.INTRADAY, 4),
                signal("intraday3", UnifiedHorizon.INTRADAY, 3),
                signal("long4", UnifiedHorizon.LONG_TERM, 4),
                signal("long5", UnifiedHorizon.LONG_TERM, 5)
            )
        )

        assertEquals(setOf("swing3", "positional4", "intraday4", "long5"), selected.map { it.id }.toSet())
    }

    @Test
    fun longTermRequiresAllFiveFundamentalQualityChecks() {
        assertEquals(5, longTermQualityChecks(true, 28.0, 20.0, 12.0, 13.0, 0.2, 0.9))
        assertEquals(4, longTermQualityChecks(true, 28.0, 20.0, 12.0, 13.0, 0.2, 0.7))
        assertEquals(0, longTermQualityChecks(false, 28.0, 20.0, 12.0, 13.0, 0.2, 0.9))
    }

    @Test
    fun keepsPositionalAndLongTermHorizonsDistinct() {
        assertEquals(UnifiedHorizon.POSITIONAL, unifiedHorizonFromText("POSITIONAL N08"))
        assertEquals(UnifiedHorizon.LONG_TERM, unifiedHorizonFromText("Long-Term Quality Gate"))
    }

    @Test
    fun allowsOversoldRsiOnMeanReversionPlaybookDipSetups() {
        val dipSignal = PlaybookSignal(
            id = "ABC_N03",
            symbol = "ABC",
            sector = "Banking",
            setup = PlaybookSetup.N03,
            horizon = "POSITIONAL",
            techScore = 82.0,
            signalClose = 100.0,
            currentPrice = 100.0,
            stopLoss = 92.0,
            refTarget1 = 108.0,
            aiAction = "BUY",
            niftyAbove200 = true,
            strengthRank = 85,
            rsi14 = 34.0,
            dailyValueCr = 25.0
        )

        assertEquals(5, chartLinkQualityChecks(dipSignal))
    }

    private fun strongLiveCandidate() = StockScanItem(
        symbol = "ABC",
        entry = 125.0,
        close = 125.0,
        changePct = 2.0,
        volumeRatio = 2.0,
        rsi14 = 60.0,
        pattern = "INTRADAY breakout",
        score = 8,
        stopLoss = 120.0,
        riskReward = 1.0,
        recommendation = "INTRADAY BUY WATCH",
        barDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()),
        targetPrice = 130.0,
        ema20 = 121.0,
        baseScore = 4,
        baseBreakout = true,
        analysisSide = "Bullish"
    )
}
