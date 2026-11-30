package com.numbertap.trader

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class Signal { NONE, BUY, SELL }

/**
 * How picky the entry rules are. All levels need: the candle pierced a Bollinger band (20, 2)
 * and closed back inside it.
 *  STRICT: + RSI(14) ≤ 30 / ≥ 70
 *  MEDIUM: + RSI(7)  ≤ 20 / ≥ 80
 *  ACTIVE: band touch + rejection only (RSI shown but not required)
 */
enum class Level(val label: String, val rsiN: Int, val rsiLow: Double, val rsiHigh: Double, val useRsi: Boolean) {
    STRICT("صارم", 14, 30.0, 70.0, true),
    MEDIUM("متوسط", 7, 20.0, 80.0, true),
    ACTIVE("نشط", 7, 0.0, 100.0, false)
}

data class Analysis(
    val signal: Signal,
    val candles: Int,
    val rsi: Double,
    /** -1 = price at/below lower band, 1 = at/above upper band, 0 = inside */
    val band: Int,
    val reason: String
)

/**
 * Mean-reversion strategy: Bollinger Bands (20, 2) + RSI + rejection candle (see [Level]).
 *
 * BUY  (green): last candle's low pierced the lower band and it closed back above it.
 * SELL (red):   last candle's high pierced the upper band and it closed back below it.
 *
 * All indicators are computed by the app from the candles it reads, so nothing has to be
 * drawn on the chart. Every value is invariant to the chart's vertical scale/offset, which is
 * why pixel prices work.
 */
object Strategy {
    const val BB_N = 20
    const val BB_K = 2.0
    const val RSI_N = 14
    val MIN_CANDLES = max(BB_N, RSI_N * 2)

    fun rsi(closes: List<Double>, n: Int = RSI_N): Double {
        if (closes.size <= n) return 50.0
        var gain = 0.0; var loss = 0.0
        for (i in 1..n) {
            val d = closes[i] - closes[i - 1]
            if (d > 0) gain += d else loss -= d
        }
        var avgG = gain / n; var avgL = loss / n
        for (i in n + 1 until closes.size) {
            val d = closes[i] - closes[i - 1]
            avgG = (avgG * (n - 1) + max(d, 0.0)) / n
            avgL = (avgL * (n - 1) + max(-d, 0.0)) / n
        }
        if (avgL == 0.0) return if (avgG == 0.0) 50.0 else 100.0
        val rs = avgG / avgL
        return 100.0 - 100.0 / (1.0 + rs)
    }

    /** Returns (lower, middle, upper) for the last [n] closes. */
    fun bollinger(closes: List<Double>, n: Int = BB_N, k: Double = BB_K): Triple<Double, Double, Double> {
        val w = closes.takeLast(n)
        val mean = w.average()
        val sd = sqrt(w.sumOf { (it - mean) * (it - mean) } / w.size)
        return Triple(mean - k * sd, mean, mean + k * sd)
    }

    fun analyze(c: List<Candle>, level: Level = Level.STRICT): Analysis {
        if (c.size < MIN_CANDLES) {
            return Analysis(Signal.NONE, c.size, Double.NaN, 0, "شموع غير كافية (${c.size}/$MIN_CANDLES)")
        }
        val closes = c.map { it.close }
        val r = rsi(closes, level.rsiN)
        val (lower, _, upper) = bollinger(closes)
        val last = c.last()

        val band = when {
            min(last.low, last.close) <= lower -> -1
            max(last.high, last.close) >= upper -> 1
            else -> 0
        }

        val touchLow = last.low <= lower && last.close >= lower
        val touchHigh = last.high >= upper && last.close <= upper
        val buy = touchLow && (!level.useRsi || r <= level.rsiLow)
        val sell = touchHigh && (!level.useRsi || r >= level.rsiHigh)
        val rsiTxt = if (level.useRsi) " + RSI" else ""

        return when {
            buy -> Analysis(Signal.BUY, c.size, r, band, "ارتداد من الحد السفلي$rsiTxt")
            sell -> Analysis(Signal.SELL, c.size, r, band, "ارتداد من الحد العلوي$rsiTxt")
            touchLow || touchHigh -> Analysis(Signal.NONE, c.size, r, band, "لمس البولنجر لكن RSI لا يؤكد")
            else -> Analysis(Signal.NONE, c.size, r, band, "لا توجد شروط")
        }
    }
}
