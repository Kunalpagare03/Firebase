package com.Kunal.stock.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DailySelectedStockStoreTest {

    @Test
    fun `encode and decode preserves daily selected stocks and sorting`() {
        val day1 = DailySelectedStock(
            id = "2026-12-30|RELIANCE",
            dateKey = "2026-12-30",
            symbol = "RELIANCE",
            sector = "Energy",
            entryPrice = 1300.0,
            targetPrice = 1332.5,
            stopLoss = 1209.0,
            setupType = "75% Win Surge Breakout",
            sessionLabel = "3:15 PM",
            status = DailyPickStatus.TARGET_HIT,
            savedAtMs = 1000L,
            lastPrice = 1335.0,
            note = "Test"
        )
        val day2 = DailySelectedStock(
            id = "2026-12-31|TCS",
            dateKey = "2026-12-31",
            symbol = "TCS",
            sector = "IT",
            entryPrice = 4000.0,
            targetPrice = 4100.0,
            stopLoss = 3720.0,
            setupType = "75% Win Surge Breakout",
            sessionLabel = "Evening",
            status = DailyPickStatus.OPEN,
            savedAtMs = 2000L,
            lastPrice = 4020.0
        )

        val raw = DailySelectedStockCodec.encode(listOf(day1, day2))
        val decoded = DailySelectedStockCodec.decode(raw)

        assertEquals(2, decoded.size)
        assertEquals("TCS", decoded[0].symbol)
        assertEquals("2026-12-31", decoded[0].dateKey)
        assertEquals(DailyPickStatus.TARGET_HIT, decoded[1].status)
        assertNotNull(decoded[0].pnlPct)
        assertEquals(0.5, decoded[0].pnlPct!!, 0.01)
    }

    @Test
    fun `upsert deduplicates same date and symbol while preserving manual status`() {
        val existing = listOf(
            DailySelectedStock(
                id = "2027-01-01|SBIN",
                dateKey = "2027-01-01",
                symbol = "SBIN",
                sector = "Banks",
                entryPrice = 800.0,
                targetPrice = 820.0,
                stopLoss = 744.0,
                setupType = "75% Win",
                sessionLabel = "3:15 PM",
                status = DailyPickStatus.TARGET_HIT,
                savedAtMs = 100L,
                lastPrice = 822.0
            )
        )
        val incoming = listOf(
            DailySelectedStock(
                id = "2027-01-01|SBIN",
                dateKey = "2027-01-01",
                symbol = "sbin.ns",
                sector = "Banks",
                entryPrice = 800.0,
                targetPrice = 820.0,
                stopLoss = 744.0,
                setupType = "75% Win",
                sessionLabel = "Evening",
                status = DailyPickStatus.OPEN,
                savedAtMs = 200L,
                lastPrice = 825.0
            )
        )

        val merged = DailySelectedStockCodec.upsert(existing, incoming)
        assertEquals(1, merged.size)
        assertEquals("SBIN", merged[0].symbol)
        assertEquals(DailyPickStatus.TARGET_HIT, merged[0].status)
        assertEquals(825.0, merged[0].lastPrice, 0.001)
    }

    @Test
    fun `summarize computes open wins losses and win rate accurately`() {
        val items = listOf(
            DailySelectedStock("2027-01-01|A", "2027-01-01", "A", "IT", 100.0, 102.5, 93.0, "S", "3:15", DailyPickStatus.TARGET_HIT, 1L, 103.0),
            DailySelectedStock("2027-01-01|B", "2027-01-01", "B", "IT", 100.0, 102.5, 93.0, "S", "3:15", DailyPickStatus.TARGET_HIT, 2L, 102.5),
            DailySelectedStock("2027-01-01|C", "2027-01-01", "C", "IT", 100.0, 102.5, 93.0, "S", "3:15", DailyPickStatus.SL_HIT, 3L, 93.0),
            DailySelectedStock("2027-01-01|D", "2027-01-01", "D", "IT", 100.0, 102.5, 93.0, "S", "3:15", DailyPickStatus.OPEN, 4L, 101.0)
        )
        val summary = DailySelectedStockCodec.summarize(items)
        assertEquals(4, summary.totalCount)
        assertEquals(1, summary.openCount)
        assertEquals(2, summary.targetHitCount)
        assertEquals(1, summary.slHitCount)
        assertTrue(summary.winRatePct != null)
        assertEquals(66.67, summary.winRatePct!!, 0.05)
    }
}
