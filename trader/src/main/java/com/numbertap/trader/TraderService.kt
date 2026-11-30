package com.numbertap.trader

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.media.Image
import android.media.ImageReader
import android.media.ToneGenerator
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Foreground service: mirrors the screen, reads the candles inside the yellow box a moment
 * before each candle closes, runs [Strategy], and taps the BUY or SELL spot the user placed.
 */
class TraderService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "trader"
        /** Decide this long before the candle closes, so the trade opens with the next candle. */
        private const val DECIDE_BEFORE_MS = 1000L
        private const val TICK_MS = 200L
        private const val PREVIEW_EVERY_MS = 1000L

        private val TIMEFRAMES = intArrayOf(30, 60, 120, 180, 300, 600, 900, 1800, 3600)
        private val MAX_TRADES = intArrayOf(3, 5, 10, 20, Int.MAX_VALUE)

        @Volatile
        var running = false
            private set
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private lateinit var workThread: HandlerThread
    private lateinit var work: Handler

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    /** Most recent frame; only touched on the worker thread. */
    private var latest: Image? = null
    private var rowBuf = ByteArray(0)
    private var pixels = IntArray(0)
    private var tone: ToneGenerator? = null

    // ---- settings / state (UI thread writes, worker reads) ----
    @Volatile private var active = false
    @Volatile private var live = true // true = tap automatically, false = alerts only
    @Volatile private var level = Level.STRICT
    @Volatile private var tfIndex = 1
    @Volatile private var maxIndex = 2
    @Volatile private var chartRect = Rect()
    @Volatile private var buyX = 0f
    @Volatile private var buyY = 0f
    @Volatile private var sellX = 0f
    @Volatile private var sellY = 0f
    private var decidedFor = -1L
    private var nextAllowed = -1L
    private var trades = 0
    private var lastPreview = 0L

    // ---- overlay views ----
    private lateinit var panel: LinearLayout
    private lateinit var panelParams: WindowManager.LayoutParams
    private lateinit var region: RegionView
    private lateinit var regionParams: WindowManager.LayoutParams
    private lateinit var buyMarker: MarkerView
    private lateinit var buyParams: WindowManager.LayoutParams
    private lateinit var sellMarker: MarkerView
    private lateinit var sellParams: WindowManager.LayoutParams
    private lateinit var moveHandle: HandleView
    private lateinit var moveParams: WindowManager.LayoutParams
    private lateinit var resizeHandle: HandleView
    private lateinit var resizeParams: WindowManager.LayoutParams
    private lateinit var bubble: TextView
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private var minimized = false
    private lateinit var tfBtn: Button
    private lateinit var modeBtn: Button
    private lateinit var maxBtn: Button
    private lateinit var levelBtn: Button
    private lateinit var startBtn: Button
    private lateinit var readout: TextView
    private lateinit var signalView: TextView

    private val dp get() = resources.displayMetrics.density

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running || intent == null) return START_NOT_STICKY
        running = true
        startAsForeground()

        wm = getSystemService(WindowManager::class.java)
        workThread = HandlerThread("chart").also { it.start() }
        work = Handler(workThread.looper)
        tone = try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90) } catch (_: Exception) { null }

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        startCapture(code, data)
        buildOverlays()
        work.postDelayed(tick, 500)
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "قراءة الشارت", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("اللوحة العائمة تعمل")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    // ------------------------------------------------------------------ capture

    private fun realScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    private fun startCapture(code: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data) ?: run { stopSelf(); return }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)

        val (w, h) = realScreenSize()
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireLatestImage() } catch (_: Exception) { null }
            if (img != null) { latest?.close(); latest = img }
        }, work)
        reader = r
        virtualDisplay = mp.createVirtualDisplay(
            "chartreader", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
        )
    }

    /** Copies the chart box out of the latest frame and reads candles. Worker thread only. */
    private fun readCandles(): List<Candle>? {
        val img = latest ?: return null
        val c = Rect(chartRect)
        if (!c.intersect(0, 0, img.width, img.height) || c.width() < 50 || c.height() < 50) return null
        val plane = img.planes[0]
        val buf = plane.buffer
        val rs = plane.rowStride
        val ps = plane.pixelStride
        val cw = c.width(); val ch = c.height()
        val rowBytes = cw * ps
        if (rowBuf.size < rowBytes) rowBuf = ByteArray(rowBytes)
        if (pixels.size != cw * ch) pixels = IntArray(cw * ch)
        for (y in 0 until ch) {
            buf.position((c.top + y) * rs + c.left * ps)
            buf.get(rowBuf, 0, rowBytes)
            val o = y * cw
            for (x in 0 until cw) {
                val i = x * ps
                pixels[o + x] = (0xFF shl 24) or
                    ((rowBuf[i].toInt() and 255) shl 16) or
                    ((rowBuf[i + 1].toInt() and 255) shl 8) or
                    (rowBuf[i + 2].toInt() and 255)
            }
        }
        val minCount = max(3, (2.2f * dp).roundToInt())
        return ChartReader.read(pixels, cw, ch, minCount)
    }

    private val tick = object : Runnable {
        override fun run() {
            try { step() } catch (_: Exception) {}
            if (running) work.postDelayed(this, TICK_MS)
        }
    }

    private fun step() {
        val now = System.currentTimeMillis()
        val tfMs = TIMEFRAMES[tfIndex] * 1000L
        val boundary = now / tfMs + 1          // index of the candle close we're heading to
        val msToClose = boundary * tfMs - now

        if (active && msToClose <= DECIDE_BEFORE_MS && decidedFor != boundary) {
            decidedFor = boundary
            val candles = readCandles()
            if (candles == null) { post("⏱ ${clock()}  تعذرت قراءة الشاشة"); return }
            val a = Strategy.analyze(candles, level)
            showAnalysis(a, msToClose)
            when {
                a.signal == Signal.NONE ->
                    post("⏱ ${clock()}  فحص الشمعة: لا إشارة  (صفقات: $trades)\n${a.reason}")
                boundary < nextAllowed ->
                    post("إشارة ${label(a.signal)} تم تجاهلها (صفقة سابقة ما زالت مفتوحة)")
                else -> act(a, boundary)
            }
            return
        }

        if (now - lastPreview >= PREVIEW_EVERY_MS) {
            lastPreview = now
            val candles = readCandles() ?: return
            showAnalysis(Strategy.analyze(candles, level), msToClose)
        }
    }

    private fun act(a: Analysis, boundary: Long) {
        val buy = a.signal == Signal.BUY
        tone?.startTone(
            if (buy) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK, 300
        )
        val time = clock()
        if (!live) {
            post("🔔 $time  إشارة ${label(a.signal)} (تنبيه فقط — بدون ضغط)\n${a.reason}")
            return
        }
        val svc = TapService.instance
        val ok = svc?.tap(if (buy) buyX else sellX, if (buy) buyY else sellY) ?: false
        if (!ok) { post("✖ إشارة ${label(a.signal)} لكن خدمة الضغط غير مفعلة"); return }
        trades++
        nextAllowed = boundary + 2 // skip the candle in which this trade is running
        val limit = MAX_TRADES[maxIndex]
        post("✔ $time  ضغط ${label(a.signal)}  (${trades}/${if (limit == Int.MAX_VALUE) "∞" else limit})\n${a.reason}")
        if (trades >= limit) main.post { stopDetecting(); signalView.text = "تم الوصول للحد: $trades صفقات. توقف." }
    }

    private fun clock() = String.format(Locale.US, "%tT", System.currentTimeMillis())

    private fun label(s: Signal) = if (s == Signal.BUY) "شراء 🟢" else "بيع 🔴"

    private fun showAnalysis(a: Analysis, msToClose: Long) {
        val rsi = if (a.rsi.isNaN()) "—" else String.format(Locale.US, "%.1f", a.rsi)
        val band = when (a.band) { -1 -> "تحت/عند السفلي"; 1 -> "فوق/عند العلوي"; else -> "داخل" }
        val adx = if (a.adx.isNaN()) "—" else String.format(Locale.US, "%.0f", a.adx)
        val secs = (msToClose / 1000.0).roundToInt()
        main.post {
            readout.text = "شموع: ${a.candles}  |  RSI(${level.rsiN}): $rsi  |  ADX: $adx\nبولنجر: $band  |  الإغلاق بعد: ${secs}ث"
        }
    }

    private fun post(s: String) = main.post { signalView.text = s }

    // ------------------------------------------------------------------ overlays

    private fun overlayParams(w: Int, h: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

    private fun buildOverlays() {
        val (sw, sh) = realScreenSize()

        region = RegionView(this)
        regionParams = overlayParams((sw * 0.9f).toInt(), (sh * 0.45f).toInt()).apply {
            x = (sw * 0.05f).toInt()
            y = (sh * 0.18f).toInt()
            alpha = 0.7f
            // the box itself never takes touches: you can use the chart inside it
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        wm.addView(region, regionParams)

        moveHandle = HandleView(this, "✥ تحريك")
        moveParams = overlayParams((84 * dp).toInt(), (30 * dp).toInt()).apply { alpha = 0.8f }
        wm.addView(moveHandle, moveParams)
        resizeHandle = HandleView(this, "⤡")
        resizeParams = overlayParams((34 * dp).toInt(), (34 * dp).toInt()).apply { alpha = 0.8f }
        wm.addView(resizeHandle, resizeParams)
        positionHandles()
        attachRegionHandles()

        val ms = (64 * dp).toInt()
        buyMarker = MarkerView(this, Color.rgb(0, 200, 90), "شراء")
        buyParams = overlayParams(ms, ms).apply {
            x = (sw * 0.70f).toInt() - ms / 2; y = (sh * 0.85f).toInt(); alpha = 0.7f
        }
        wm.addView(buyMarker, buyParams)
        makeDraggable(buyMarker, buyParams, resizable = false) { updateGeometry() }

        sellMarker = MarkerView(this, Color.rgb(230, 40, 50), "بيع")
        sellParams = overlayParams(ms, ms).apply {
            x = (sw * 0.30f).toInt() - ms / 2; y = (sh * 0.85f).toInt(); alpha = 0.7f
        }
        wm.addView(sellMarker, sellParams)
        makeDraggable(sellMarker, sellParams, resizable = false) { updateGeometry() }

        buildPanel()
        buildBubble()
        main.postDelayed({ updateGeometry() }, 300)
    }

    /** Move handle sits just above the middle of the top edge, resize handle on the bottom-right corner. */
    private fun positionHandles() {
        moveParams.x = regionParams.x + regionParams.width / 2 - moveParams.width / 2
        moveParams.y = regionParams.y - moveParams.height + (4 * dp).toInt()
        resizeParams.x = regionParams.x + regionParams.width - resizeParams.width / 2
        resizeParams.y = regionParams.y + regionParams.height - resizeParams.height / 2
        wm.updateViewLayout(moveHandle, moveParams)
        wm.updateViewLayout(resizeHandle, resizeParams)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachRegionHandles() {
        var sx = 0f; var sy = 0f; var a0 = 0; var b0 = 0
        val minSize = (80 * dp).toInt()
        moveHandle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; a0 = regionParams.x; b0 = regionParams.y }
                MotionEvent.ACTION_MOVE -> {
                    regionParams.x = a0 + (e.rawX - sx).toInt()
                    regionParams.y = max(moveParams.height, b0 + (e.rawY - sy).toInt())
                    wm.updateViewLayout(region, regionParams)
                    positionHandles()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> region.post { updateGeometry() }
            }
            true
        }
        resizeHandle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; a0 = regionParams.width; b0 = regionParams.height }
                MotionEvent.ACTION_MOVE -> {
                    regionParams.width = max(minSize, a0 + (e.rawX - sx).toInt())
                    regionParams.height = max(minSize, b0 + (e.rawY - sy).toInt())
                    wm.updateViewLayout(region, regionParams)
                    positionHandles()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> region.postDelayed({ updateGeometry() }, 50)
            }
            true
        }
    }

    /** Small round button that replaces the panel when it is minimised. Tap = open, drag = move. */
    @SuppressLint("ClickableViewAccessibility")
    private fun buildBubble() {
        bubble = TextView(this).apply {
            text = "📈"
            textSize = 22f
            gravity = Gravity.CENTER
        }
        updateBubble()
        val size = (54 * dp).toInt()
        bubbleParams = overlayParams(size, size)
        var sx = 0f; var sy = 0f; var x0 = 0; var y0 = 0; var dragged = false
        val slop = 10 * dp
        bubble.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX; sy = e.rawY; x0 = bubbleParams.x; y0 = bubbleParams.y; dragged = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx; val dy = e.rawY - sy
                    if (dragged || kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) {
                        dragged = true
                        bubbleParams.x = x0 + dx.toInt(); bubbleParams.y = y0 + dy.toInt()
                        wm.updateViewLayout(bubble, bubbleParams)
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragged) setMinimized(false)
            }
            true
        }
    }

    private fun updateBubble() {
        bubble.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(230, 25, 25, 30))
            setStroke((3 * dp).toInt(), if (active) Color.rgb(0, 200, 90) else Color.rgb(255, 215, 0))
        }
    }

    private fun setMinimized(min: Boolean) {
        if (min == minimized) return
        minimized = min
        if (min) {
            bubbleParams.x = panelParams.x; bubbleParams.y = panelParams.y
            wm.removeView(panel)
            updateBubble()
            wm.addView(bubble, bubbleParams)
        } else {
            panelParams.x = bubbleParams.x; panelParams.y = bubbleParams.y
            wm.removeView(bubble)
            wm.addView(panel, panelParams)
        }
    }

    private fun tfLabel(): String {
        val s = TIMEFRAMES[tfIndex]
        return when {
            s < 60 -> "${s}ث"
            s < 3600 -> "${s / 60}د"
            else -> "${s / 3600}س"
        }
    }

    private fun maxLabel(): String {
        val m = MAX_TRADES[maxIndex]
        return if (m == Int.MAX_VALUE) "الحد: ∞" else "الحد: $m"
    }

    @SuppressLint("SetTextI18n")
    private fun buildPanel() {
        val p = (8 * dp).toInt()
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p, p, p, p)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = GradientDrawable().apply {
                setColor(Color.argb(235, 25, 25, 30))
                cornerRadius = 14 * dp
            }
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "⠿  قارئ الشارت  (اسحب من هنا)"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(p, p, p, p)
        }
        val minBtn = Button(this).apply {
            text = "—  تصغير"
            setOnClickListener { setMinimized(true) }
        }
        titleRow.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(minBtn)
        panel.addView(titleRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tfBtn = Button(this).apply {
            text = "الفريم: ${tfLabel()}"
            setOnClickListener {
                if (active) return@setOnClickListener
                tfIndex = (tfIndex + 1) % TIMEFRAMES.size
                text = "الفريم: ${tfLabel()}"
            }
        }
        modeBtn = Button(this).apply {
            text = "ضغط تلقائي"
            setOnClickListener {
                live = !live
                text = if (live) "ضغط تلقائي" else "تنبيه فقط"
                toast(if (live) "سيضغط تلقائياً على شراء/بيع عند الإشارة (حساب تجريبي أو حقيقي)"
                      else "تنبيه فقط: صوت وكتابة الإشارة بدون ضغط")
            }
        }
        maxBtn = Button(this).apply {
            text = maxLabel()
            setOnClickListener {
                maxIndex = (maxIndex + 1) % MAX_TRADES.size
                text = maxLabel()
            }
        }
        row1.addView(tfBtn); row1.addView(modeBtn); row1.addView(maxBtn)
        panel.addView(row1)

        levelBtn = Button(this).apply {
            text = "مستوى الصرامة: ${level.label}"
            setOnClickListener {
                level = Level.values()[(level.ordinal + 1) % Level.values().size]
                text = "مستوى الصرامة: ${level.label}"
                toast(when (level) {
                    Level.STRICT -> "صارم: بولنجر + RSI(14) 30/70 + ADX<25 + ذيل ارتداد واضح — إشارات قليلة"
                    Level.MEDIUM -> "متوسط: بولنجر + RSI(7) 20/80 + ADX<30"
                    Level.ACTIVE -> "نشط: لمس البولنجر والارتداد + ADX<40 — إشارات أكثر وجودة أقل"
                })
            }
        }
        panel.addView(levelBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        readout = TextView(this).apply {
            text = "شموع: —  |  RSI: —"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(p, p / 2, p, 0)
        }
        panel.addView(readout)

        signalView = TextView(this).apply {
            text = "متوقف"
            setTextColor(Color.rgb(255, 215, 0))
            textSize = 13f
            setPadding(p, p / 2, p, p / 2)
        }
        panel.addView(signalView)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        startBtn = Button(this).apply {
            text = "تشغيل"
            setOnClickListener { if (active) stopDetecting() else startDetecting() }
        }
        val closeBtn = Button(this).apply {
            text = "إغلاق ✕"
            setOnClickListener { stopSelf() }
        }
        row2.addView(startBtn); row2.addView(closeBtn)
        panel.addView(row2)

        panelParams = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT
        ).apply {
            x = (8 * dp).toInt()
            y = (40 * dp).toInt()
        }
        wm.addView(panel, panelParams)
        makeDraggable(title, panelParams, resizable = false, window = panel) {}
    }

    private fun startDetecting() {
        if (live && TapService.instance == null) { toast("فعّل خدمة الضغط من الإعدادات"); return }
        updateGeometry()
        trades = 0
        nextAllowed = -1
        decidedFor = -1
        setTouchable(false)
        active = true
        startBtn.text = "إيقاف"
        updateBubble()
        signalView.text = (if (live) "يعمل (ضغط تلقائي)" else "يعمل (تنبيه فقط)") +
            " — مستوى ${level.label} — ينتظر إغلاق الشمعة…"
    }

    private fun stopDetecting() {
        active = false
        setTouchable(true)
        startBtn.text = "تشغيل"
        updateBubble()
        signalView.text = "متوقف"
    }

    private fun setTouchable(touchable: Boolean) {
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        for ((v, lp) in listOf(
            buyMarker to buyParams, sellMarker to sellParams,
            moveHandle to moveParams, resizeHandle to resizeParams
        )) {
            lp.flags = if (touchable) lp.flags and f.inv() else lp.flags or f
            lp.alpha = if (touchable) 0.7f else 0.3f
            wm.updateViewLayout(v, lp)
        }
        regionParams.alpha = if (touchable) 0.7f else 0.35f
        wm.updateViewLayout(region, regionParams)
    }

    private fun updateGeometry() {
        val loc = IntArray(2)
        region.getLocationOnScreen(loc)
        val inset = (RegionView.BORDER_DP * dp + 3 * dp).toInt()
        chartRect = Rect(
            loc[0] + inset, loc[1] + inset,
            loc[0] + regionParams.width - inset, loc[1] + regionParams.height - inset
        )
        buyMarker.getLocationOnScreen(loc)
        buyX = loc[0] + buyMarker.width / 2f; buyY = loc[1] + buyMarker.height / 2f
        sellMarker.getLocationOnScreen(loc)
        sellX = loc[0] + sellMarker.width / 2f; sellY = loc[1] + sellMarker.height / 2f
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeDraggable(
        handle: View,
        lp: WindowManager.LayoutParams,
        resizable: Boolean,
        window: View = handle,
        onDone: () -> Unit
    ) {
        var sx = 0f; var sy = 0f; var x0 = 0; var y0 = 0; var w0 = 0; var h0 = 0
        var resizing = false
        val corner = 40 * dp
        val minSize = (60 * dp).toInt()
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX; sy = e.rawY; x0 = lp.x; y0 = lp.y
                    w0 = window.width; h0 = window.height
                    resizing = resizable && e.x > w0 - corner && e.y > h0 - corner
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - sx).toInt(); val dy = (e.rawY - sy).toInt()
                    if (resizing) {
                        lp.width = max(minSize, w0 + dx); lp.height = max(minSize, h0 + dy)
                    } else {
                        lp.x = x0 + dx; lp.y = y0 + dy
                    }
                    wm.updateViewLayout(window, lp)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> window.post { onDone() }
            }
            true
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        active = false
        running = false
        for (v in listOf<View?>(
            if (::panel.isInitialized) panel else null,
            if (::region.isInitialized) region else null,
            if (::buyMarker.isInitialized) buyMarker else null,
            if (::sellMarker.isInitialized) sellMarker else null,
            if (::moveHandle.isInitialized) moveHandle else null,
            if (::resizeHandle.isInitialized) resizeHandle else null,
            if (::bubble.isInitialized) bubble else null
        )) {
            try { if (v != null) wm.removeView(v) } catch (_: Exception) {}
        }
        if (::work.isInitialized) {
            work.removeCallbacksAndMessages(null)
            work.post { latest?.close(); latest = null }
        }
        virtualDisplay?.release()
        try { projection?.stop() } catch (_: Exception) {}
        tone?.release()
        if (::workThread.isInitialized) {
            work.post { reader?.close() }
            workThread.quitSafely()
        }
        super.onDestroy()
    }
}

/** Yellow box around the chart (yellow is ignored by the candle detector). */
class RegionView(ctx: Context) : View(ctx) {
    companion object { const val BORDER_DP = 3f }
    private val d = ctx.resources.displayMetrics.density
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = BORDER_DP * d; color = Color.rgb(255, 215, 0)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 215, 0); textSize = 13 * d
    }

    override fun onDraw(c: Canvas) {
        val h = border.strokeWidth / 2
        c.drawRect(h, h, width - h, height - h, border)
        c.drawText("منطقة الشموع", 10 * d, 20 * d, text)
    }
}

/** Yellow pill used as the box's move / resize grip (yellow & black are ignored by the reader). */
class HandleView(ctx: Context, private val label: String) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 215, 0) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; textSize = 14 * d; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }

    override fun onDraw(c: Canvas) {
        val r = 10 * d
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, fill)
        val y = height / 2f - (text.descent() + text.ascent()) / 2
        c.drawText(label, width / 2f, y, text)
    }
}

/** Ring + label showing where a tap will land (its centre). */
class MarkerView(ctx: Context, color: Int, private val label: String) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3 * d; this.color = color
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = Color.WHITE; textSize = 12 * d; textAlign = Paint.Align.CENTER
        setShadowLayer(3 * d, 0f, 0f, Color.BLACK)
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        c.drawCircle(cx, cy, width / 2f - 3 * d, ring)
        c.drawCircle(cx, cy, 4 * d, dot)
        c.drawText(label, cx, cy - 8 * d, text)
    }
}
