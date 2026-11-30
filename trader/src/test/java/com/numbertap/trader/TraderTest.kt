package com.numbertap.trader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TraderTest {

    private val bg = 0xFF131722.toInt()
    private val green = 0xFF26A69A.toInt()
    private val red = 0xFFEF5350.toInt()

    @Test
    fun classifiesTypicalChartColours() {
        assertEquals(ChartReader.BULL, ChartReader.classify(0x26, 0xA6, 0x9A))
        assertEquals(ChartReader.BULL, ChartReader.classify(0x2E, 0xBD, 0x85))
        assertEquals(ChartReader.BEAR, ChartReader.classify(0xEF, 0x53, 0x50))
        assertEquals(ChartReader.BEAR, ChartReader.classify(0xE5, 0x45, 0x5B))
        assertEquals(ChartReader.NONE, ChartReader.classify(0x13, 0x17, 0x22)) // dark bg
        assertEquals(ChartReader.NONE, ChartReader.classify(0xFF, 0xFF, 0xFF)) // white
        assertEquals(ChartReader.NONE, ChartReader.classify(0xFF, 0xD7, 0x00)) // yellow
    }

    /** Draws candles (y grows downward), plus a 2px red price line across the whole chart. */
    private fun render(cs: List<Candle>, w: Int, h: Int, step: Int, bodyW: Int): IntArray {
        val px = IntArray(w * h) { bg }
        fun fill(x0: Int, x1: Int, y0: Int, y1: Int, col: Int) {
            for (y in maxOf(0, y0)..minOf(h - 1, y1)) for (x in maxOf(0, x0)..minOf(w - 1, x1)) px[y * w + x] = col
        }
        cs.forEachIndexed { i, c ->
            val col = if (c.bullish) green else red
            val x0 = 10 + i * step
            val cx = x0 + bodyW / 2
            fill(cx, cx + 1, h - c.high.toInt(), h - c.low.toInt(), col)
            fill(x0, x0 + bodyW - 1, h - maxOf(c.open, c.close).toInt(), h - minOf(c.open, c.close).toInt(), col)
        }
        fill(0, w - 1, 200, 201, red) // thin horizontal price line
        return px
    }

    @Test
    fun readsCandlesBackFromPixels() {
        val src = (0 until 30).map { i ->
            val base = 300.0 + (i % 7) * 15
            if (i % 2 == 0) Candle(base, base + 60, base - 20, base + 40)
            else Candle(base + 40, base + 70, base - 10, base)
        }
        val w = 10 + 30 * 20 + 10; val h = 500
        val got = ChartReader.read(render(src, w, h, 20, 12), w, h, minCount = 6)
        assertEquals(30, got.size)
        for (i in src.indices) {
            assertEquals("direction $i", src[i].bullish, got[i].bullish)
            assertTrue("high $i", abs(src[i].high - got[i].high) <= 2)
            assertTrue("low $i", abs(src[i].low - got[i].low) <= 2)
            assertTrue("open $i", abs(src[i].open - got[i].open) <= 2)
            assertTrue("close $i", abs(src[i].close - got[i].close) <= 2)
        }
    }

    @Test
    fun rsiBasics() {
        val up = (0..40).map { it.toDouble() }
        assertEquals(100.0, Strategy.rsi(up), 1e-9)
        val down = (0..40).map { 100.0 - it }
        assertEquals(0.0, Strategy.rsi(down), 1e-9)
    }

    private fun series(closes: List<Double>): MutableList<Candle> =
        closes.zipWithNext { a, b -> Candle(a, maxOf(a, b) + 1, minOf(a, b) - 1, b) }.toMutableList()

    @Test
    fun buySignalAfterSelloffAndRejection() {
        val closes = (0..35).map { 500.0 - it * 6 + (if (it % 3 == 0) 2.0 else 0.0) }
        val cs = series(closes)
        val prev = cs.last().close
        // long lower wick far below the band, closes slightly up
        cs.add(Candle(prev, prev + 2, prev - 80, prev + 1))
        val a = Strategy.analyze(cs)
        assertEquals(a.reason, Signal.BUY, a.signal)
    }

    @Test
    fun sellSignalAfterRallyAndRejection() {
        val closes = (0..35).map { 100.0 + it * 6 - (if (it % 3 == 0) 2.0 else 0.0) }
        val cs = series(closes)
        val prev = cs.last().close
        cs.add(Candle(prev, prev + 80, prev - 2, prev - 1))
        val a = Strategy.analyze(cs)
        assertEquals(a.reason, Signal.SELL, a.signal)
    }

    @Test
    fun noSignalInSidewaysMarket() {
        val closes = (0..40).map { 300.0 + if (it % 2 == 0) 5.0 else -5.0 }
        assertEquals(Signal.NONE, Strategy.analyze(series(closes)).signal)
    }

    @Test
    fun activeLevelTradesBandTouchWithoutRsiExtreme() {
        val cs = series((0..40).map { 300.0 + if (it % 2 == 0) 5.0 else -5.0 })
        val prev = cs.last().close
        cs.add(Candle(prev, prev + 2, prev - 60, 301.0))
        assertEquals(Signal.NONE, Strategy.analyze(cs, Level.STRICT).signal)
        assertEquals(Signal.NONE, Strategy.analyze(cs, Level.MEDIUM).signal)
        assertEquals(Signal.BUY, Strategy.analyze(cs, Level.ACTIVE).signal)
    }

    @Test
    fun mediumLevelUsesRsi7() {
        val closes = (0..35).map { 500.0 - it * 6 + (if (it % 3 == 0) 2.0 else 0.0) }
        val cs = series(closes)
        val prev = cs.last().close
        cs.add(Candle(prev, prev + 2, prev - 80, prev + 1))
        assertEquals(Signal.BUY, Strategy.analyze(cs, Level.MEDIUM).signal)
        assertEquals(Signal.BUY, Strategy.analyze(cs, Level.ACTIVE).signal)
    }

    @Test
    fun notEnoughCandles() {
        val a = Strategy.analyze(series((0..10).map { it.toDouble() }))
        assertEquals(Signal.NONE, a.signal)
        assertEquals(10, a.candles)
    }
}
