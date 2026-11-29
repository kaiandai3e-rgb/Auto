package com.numbertap.trader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One candle in "pixel price" units (higher = higher on screen). Only relative values matter. */
data class Candle(val open: Double, val high: Double, val low: Double, val close: Double) {
    val bullish: Boolean get() = close >= open
}

/**
 * Turns a screenshot of a candlestick chart into a list of candles, left to right.
 *
 * How: each pixel is classified as "bull" (green/teal hues) or "bear" (red hues). Each column
 * takes its dominant colour and its longest vertical coloured segment. Consecutive columns of
 * the same colour form one candle: the tallest segment is the wick (high/low), the outer
 * columns give the body (open/close). Thin horizontal lines (price line, grid) are ignored
 * because a column needs [minCount] coloured pixels to count.
 */
object ChartReader {
    const val NONE: Byte = 0
    const val BULL: Byte = 1
    const val BEAR: Byte = 2

    fun classify(r: Int, g: Int, b: Int): Byte {
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        if (mx < 70) return NONE
        val d = mx - mn
        if (d < 40 || d < 0.35 * mx) return NONE
        val h = when (mx) {
            r -> 60.0 * (((g - b).toDouble() / d).mod(6.0))
            g -> 60.0 * ((b - r).toDouble() / d + 2.0)
            else -> 60.0 * ((r - g).toDouble() / d + 4.0)
        }
        return when {
            h in 80.0..190.0 -> BULL
            h <= 25.0 || h >= 330.0 -> BEAR
            else -> NONE
        }
    }

    /**
     * @param pixels ARGB pixels, row-major, size w*h
     * @param minCount minimum coloured pixels for a column to count (≈ 2dp in px)
     */
    fun read(pixels: IntArray, w: Int, h: Int, minCount: Int): List<Candle> {
        val cls = ByteArray(w * h)
        for (i in 0 until w * h) {
            val p = pixels[i]
            cls[i] = classify((p shr 16) and 255, (p shr 8) and 255, p and 255)
        }

        // Erase horizontal lines (current-price line, coloured grid): a row where one colour
        // covers more than half of the width can't be candles.
        for (y in 0 until h) {
            var bull = 0; var bear = 0
            val o = y * w
            for (x in 0 until w) when (cls[o + x]) { BULL -> bull++; BEAR -> bear++ }
            val lineK = when { bull > w / 2 -> BULL; bear > w / 2 -> BEAR; else -> NONE }
            if (lineK != NONE) for (x in 0 until w) if (cls[o + x] == lineK) cls[o + x] = NONE
        }

        val colClass = ByteArray(w)
        val segTop = IntArray(w)
        val segBot = IntArray(w)
        for (x in 0 until w) {
            var bull = 0; var bear = 0
            for (y in 0 until h) {
                when (cls[y * w + x]) { BULL -> bull++; BEAR -> bear++ }
            }
            val k = if (bull >= bear) BULL else BEAR
            if (max(bull, bear) < minCount) continue
            // longest contiguous segment of class k; gaps thinner than minCount (anti-aliasing,
            // a price/grid line drawn over the candle) don't break it
            var bestS = -1; var bestE = -2; var s = -1; var last = -10
            for (y in 0 until h) {
                if (cls[y * w + x] == k) {
                    if (s < 0 || y - last > minCount) s = y
                    last = y
                    if (last - s > bestE - bestS) { bestS = s; bestE = last }
                }
            }
            if (bestE - bestS + 1 < minCount) continue
            colClass[x] = k; segTop[x] = bestS; segBot[x] = bestE
        }

        data class Run(val a: Int, val b: Int, val k: Byte)
        val runs = ArrayList<Run>()
        var x = 0
        while (x < w) {
            val k = colClass[x]
            if (k == NONE) { x++; continue }
            var e = x
            while (e + 1 < w && colClass[e + 1] == k) e++
            runs.add(Run(x, e, k))
            x = e + 1
        }
        if (runs.isEmpty()) return emptyList()

        // Drop runs much wider/narrower than typical (price labels, merged blobs, noise).
        val widths = runs.map { it.b - it.a + 1 }.sorted()
        val med = widths[widths.size / 2].toDouble()
        val kept = runs.filter {
            val rw = it.b - it.a + 1
            rw <= med * 2.5 && rw >= med * 0.4
        }

        return kept.map { r ->
            val rw = r.b - r.a + 1
            var top = Int.MAX_VALUE; var bot = Int.MIN_VALUE
            for (c in r.a..r.b) { top = min(top, segTop[c]); bot = max(bot, segBot[c]) }
            val bodyCols = when {
                rw >= 6 -> listOf(r.a, r.a + 1, r.b - 1, r.b)
                rw >= 4 -> listOf(r.a, r.b)
                else -> (r.a..r.b).toList()
            }
            // filled candle: all outer columns = body; hollow: border columns = body.
            // For very thin candles we can't separate wick from body, take the shortest.
            val bodyCol = if (rw >= 4) bodyCols.maxBy { segBot[it] - segTop[it] }
                          else bodyCols.minBy { segBot[it] - segTop[it] }
            val bTop = segTop[bodyCol]; val bBot = segBot[bodyCol]
            val hi = (h - top).toDouble(); val lo = (h - bot).toDouble()
            val upper = (h - bTop).toDouble(); val lower = (h - bBot).toDouble()
            if (r.k == BULL) Candle(lower, hi, lo, upper) else Candle(upper, hi, lo, lower)
        }
    }

    /** Average candle body as a share of its range – handy sanity metric for the UI. */
    fun bodyRatio(c: Candle): Double {
        val range = c.high - c.low
        return if (range <= 0) 1.0 else abs(c.close - c.open) / range
    }
}
