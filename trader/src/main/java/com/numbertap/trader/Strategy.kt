package com.numbertap.trader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class Signal { NONE, BUY, SELL }

/**
 * How picky the entry rules are. Every level needs: the candle pierced a Bollinger band (20, 2)
 * and closed back inside it, while ADX(14) shows no strong trend (bounces fail in strong trends).
 *  STRICT: RSI(14) ≤ 30 / ≥ 70, ADX < 25, rejection wick ≥ body
 *  MEDIUM: RSI(7)  ≤ 20 / ≥ 80, ADX < 30, rejection wick ≥ ½ body
 *  ACTIVE: no RSI condition,     ADX < 40, any rejection
 */
enum class Level(
    val label: String,
    val rsiN: Int,
    val rsiLow: Double,
    val rsiHigh: Double,
    val useRsi: Boolean,
    val maxAdx: Double,
    val minWick: Double
) {
    STRICT("صارم", 14, 30.0, 70.0, true, 25.0, 1.0),
    MEDIUM("متوسط", 7, 20.0, 80.0, true, 30.0, 0.5),
    ACTIVE("نشط", 7, 0.0, 100.0, false, 40.0, 0.0)
}

data class Analysis(
    val signal: Signal,
    val candles: Int,
    val rsi: Double,
    /** -1 = price at/below lower band, 1 = at/above upper band, 0 = inside */
    val band: Int,
    val reason: String,
    val adx: Double = Double.NaN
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
    const val ADX_N = 14
    val MIN_CANDLES = max(BB_N, ADX_N * 2 + 2)

    /** Wilder's ADX: trend strength 0–100 regardless of direction (< 25 ≈ ranging market). */
    fun adx(c: List<Candle>, n: Int = ADX_N): Double {
        if (c.size < 2 * n + 1) return Double.NaN
        val tr = DoubleArray(c.size - 1); val pdm = DoubleArray(c.size - 1); val mdm = DoubleArray(c.size - 1)
        for (i in 1 until c.size) {
            val cur = c[i]; val prev = c[i - 1]
            tr[i - 1] = max(cur.high - cur.low, max(abs(cur.high - prev.close), abs(cur.low - prev.close)))
            val up = cur.high - prev.high; val dn = prev.low - cur.low
            pdm[i - 1] = if (up > dn && up > 0) up else 0.0
            mdm[i - 1] = if (dn > up && dn > 0) dn else 0.0
        }
        fun dx(t: Double, p: Double, m: Double): Double {
            if (t == 0.0) return 0.0
            val pdi = 100 * p / t; val mdi = 100 * m / t
            return if (pdi + mdi == 0.0) 0.0 else 100 * abs(pdi - mdi) / (pdi + mdi)
        }
        var st = 0.0; var sp = 0.0; var sm = 0.0
        for (i in 0 until n) { st += tr[i]; sp += pdm[i]; sm += mdm[i] }
        val dxs = ArrayList<Double>()
        dxs.add(dx(st, sp, sm))
        for (i in n until tr.size) {
            st = st - st / n + tr[i]; sp = sp - sp / n + pdm[i]; sm = sm - sm / n + mdm[i]
            dxs.add(dx(st, sp, sm))
        }
        var a = dxs.take(n).average()
        for (i in n until dxs.size) a = (a * (n - 1) + dxs[i]) / n
        return a
    }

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
        val trend = adx(c)
        val (lower, _, upper) = bollinger(closes)
        val last = c.last()

        val band = when {
            min(last.low, last.close) <= lower -> -1
            max(last.high, last.close) >= upper -> 1
            else -> 0
        }

        val body = abs(last.close - last.open)
        val lowerWick = min(last.open, last.close) - last.low
        val upperWick = last.high - max(last.open, last.close)

        val touchLow = last.low <= lower && last.close >= lower
        val touchHigh = last.high >= upper && last.close <= upper
        val rsiBuy = !level.useRsi || r <= level.rsiLow
        val rsiSell = !level.useRsi || r >= level.rsiHigh
        val ranging = !trend.isNaN() && trend < level.maxAdx
        val wickBuy = lowerWick >= body * level.minWick
        val wickSell = upperWick >= body * level.minWick

        fun res(sig: Signal, why: String) = Analysis(sig, c.size, r, band, why, trend)
        return when {
            touchLow && rsiBuy && ranging && wickBuy -> res(Signal.BUY, "ارتداد من الحد السفلي مؤكد")
            touchHigh && rsiSell && ranging && wickSell -> res(Signal.SELL, "ارتداد من الحد العلوي مؤكد")
            (touchLow || touchHigh) && !ranging -> res(Signal.NONE, "لمس البولنجر لكن الاتجاه قوي (ADX)")
            (touchLow && !rsiBuy) || (touchHigh && !rsiSell) -> res(Signal.NONE, "لمس البولنجر لكن RSI لا يؤكد")
            touchLow || touchHigh -> res(Signal.NONE, "لمس البولنجر لكن ذيل الارتداد ضعيف")
            else -> res(Signal.NONE, "لا توجد شروط")
        }
    }
}
