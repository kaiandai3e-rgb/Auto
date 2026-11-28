package com.numbertap

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max

/**
 * Foreground service that:
 *  1. mirrors the screen into an ImageReader (MediaProjection),
 *  2. crops only the user-chosen box and runs on-device OCR on it,
 *  3. taps the user-chosen point (via TapService) the moment the number meets the condition.
 * It also owns the three floating windows: control panel, green box, red tap marker.
 */
class CaptureService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "capture"
        private const val TAP_DURATION_MS = 10L

        @Volatile
        var running = false
            private set

        private val NUM_TOKEN = Regex("""\d[\d.,]*""")
        private val THOUSANDS = Regex("""^\d{1,3}(,\d{3})+$""")

        /** Extracts the first number from OCR text. Handles "2.35x", "1,250", "3,5". */
        fun parseNumber(raw: String): Double? {
            val cleaned = raw.replace(" ", "")
                .replace('O', '0').replace('o', '0')
                .replace('l', '1').replace('I', '1')
            var tok = NUM_TOKEN.find(cleaned)?.value?.trimEnd('.', ',') ?: return null
            tok = when {
                tok.contains('.') && tok.contains(',') -> tok.replace(",", "")
                THOUSANDS.matches(tok) -> tok.replace(",", "")
                else -> tok.replace(',', '.')
            }
            return tok.toDoubleOrNull()
        }
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private lateinit var workThread: HandlerThread
    private lateinit var work: Handler
    private lateinit var workExecutor: Executor

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    // ---- detection state (touched from the worker thread) ----
    @Volatile private var active = false
    @Volatile private var busy = false
    @Volatile private var armed = true
    @Volatile private var target = 0.0
    @Volatile private var mode = 0 // 0: ≥   1: =   2: ≤
    @Volatile private var cropRect = Rect()
    @Volatile private var tapX = 0f
    @Volatile private var tapY = 0f

    private var cropBytes = ByteArray(0)
    private var cropBitmap: Bitmap? = null

    // ---- overlay views ----
    private lateinit var panel: LinearLayout
    private lateinit var panelParams: WindowManager.LayoutParams
    private lateinit var region: RegionView
    private lateinit var regionParams: WindowManager.LayoutParams
    private lateinit var marker: MarkerView
    private lateinit var markerParams: WindowManager.LayoutParams
    private lateinit var targetInput: EditText
    private lateinit var modeBtn: Button
    private lateinit var startBtn: Button
    private lateinit var readout: TextView

    private val dp get() = resources.displayMetrics.density

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running || intent == null) return START_NOT_STICKY
        running = true

        startAsForeground()

        wm = getSystemService(WindowManager::class.java)
        workThread = HandlerThread("ocr").also { it.start() }
        work = Handler(workThread.looper)
        workExecutor = Executor { work.post(it) }

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)

        if (data == null) { stopSelf(); return START_NOT_STICKY }

        startCapture(code, data)
        buildOverlays()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "قراءة الشاشة", NotificationManager.IMPORTANCE_LOW)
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
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ onFrame(it) }, work)
        reader = r
        virtualDisplay = mp.createVirtualDisplay(
            "numbertap", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
        )
    }

    /** Called on the worker thread for every new screen frame. */
    private fun onFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        if (!active || busy) { img.close(); return }

        val frameTimeNs = img.timestamp
        val c = Rect(cropRect)
        if (!c.intersect(0, 0, img.width, img.height) || c.width() < 4 || c.height() < 4) {
            img.close(); return
        }

        // Copy only the cropped rows out of the frame (much cheaper than the whole screen).
        val plane = img.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val rowBytes = c.width() * 4
        val total = rowBytes * c.height()
        if (cropBytes.size != total) cropBytes = ByteArray(total)
        for (y in 0 until c.height()) {
            buf.position((c.top + y) * rowStride + c.left * pixelStride)
            buf.get(cropBytes, y * rowBytes, rowBytes)
        }
        img.close()

        var bmp = cropBitmap
        if (bmp == null || bmp.width != c.width() || bmp.height != c.height()) {
            bmp = Bitmap.createBitmap(c.width(), c.height(), Bitmap.Config.ARGB_8888)
            cropBitmap = bmp
        }
        bmp!!.copyPixelsFromBuffer(ByteBuffer.wrap(cropBytes))

        busy = true
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener(workExecutor) { text -> onText(text.text, frameTimeNs) }
            .addOnCompleteListener(workExecutor) { busy = false }
    }

    private fun onText(text: String, frameTimeNs: Long) {
        val v = parseNumber(text)
        if (v == null) {
            main.post { if (active) readout.text = "القراءة: —" }
            return
        }
        val hit = when (mode) {
            0 -> v >= target
            1 -> abs(v - target) < 1e-9
            else -> v <= target
        }
        if (hit && armed) {
            armed = false
            val ok = TapService.instance?.tap(tapX, tapY, TAP_DURATION_MS) ?: false
            val ms = (System.nanoTime() - frameTimeNs) / 1_000_000
            main.post {
                readout.text = if (ok) "✔ ضغط عند $v  (${ms} ms من ظهور الإطار)"
                else "✖ الرقم $v لكن خدمة الضغط غير مفعلة"
            }
            return
        }
        if (!hit) armed = true
        val ms = (System.nanoTime() - frameTimeNs) / 1_000_000
        main.post { if (active) readout.text = "القراءة: $v   (${ms} ms)" }
    }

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

        // Green box, centered on screen by default.
        region = RegionView(this)
        regionParams = overlayParams((220 * dp).toInt(), (90 * dp).toInt()).apply {
            x = (sw - width) / 2
            y = (sh - height) / 2
            alpha = 0.7f // ≤0.8 so Android 12+ lets touches pass through it
        }
        wm.addView(region, regionParams)
        makeDraggable(region, regionParams, resizable = true) { updateGeometry() }

        // Red tap marker.
        marker = MarkerView(this)
        val ms = (56 * dp).toInt()
        markerParams = overlayParams(ms, ms).apply {
            x = (sw - ms) / 2
            y = (sh * 0.75f).toInt()
            alpha = 0.7f
        }
        wm.addView(marker, markerParams)
        makeDraggable(marker, markerParams, resizable = false) { updateGeometry() }

        buildPanel()
        main.postDelayed({ updateGeometry() }, 300)
    }

    @SuppressLint("SetTextI18n", "ClickableViewAccessibility")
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

        val title = TextView(this).apply {
            text = "⠿  قارئ الأرقام  (اسحب من هنا)"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(p, p / 2, p, p)
        }
        panel.addView(title)

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        modeBtn = Button(this).apply {
            text = "≥"
            textSize = 18f
            setOnClickListener {
                mode = (mode + 1) % 3
                text = arrayOf("≥", "=", "≤")[mode]
                armed = true
            }
        }
        targetInput = EditText(this).apply {
            hint = "الرقم المطلوب"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            imeOptions = EditorInfo.IME_ACTION_DONE
            minWidth = (120 * dp).toInt()
            setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_DOWN) setPanelFocusable(true)
                false
            }
            setOnEditorActionListener { _, _, _ -> setPanelFocusable(false); true }
        }
        row1.addView(targetInput)
        row1.addView(modeBtn)
        panel.addView(row1)

        readout = TextView(this).apply {
            text = "القراءة: —"
            setTextColor(Color.rgb(140, 255, 160))
            textSize = 13f
            setPadding(p, p / 2, p, p / 2)
        }
        panel.addView(readout)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        startBtn = Button(this).apply {
            text = "تشغيل"
            setOnClickListener { if (active) stopDetecting() else startDetecting() }
        }
        val closeBtn = Button(this).apply {
            text = "إغلاق ✕"
            setOnClickListener { stopSelf() }
        }
        row2.addView(startBtn)
        row2.addView(closeBtn)
        panel.addView(row2)

        panelParams = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT
        ).apply {
            x = (16 * dp).toInt()
            y = (80 * dp).toInt()
        }
        wm.addView(panel, panelParams)
        makeDraggable(title, panelParams, resizable = false, window = panel) {}
    }

    private fun setPanelFocusable(focusable: Boolean) {
        val imm = getSystemService(InputMethodManager::class.java)
        panelParams.flags = if (focusable)
            panelParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        else
            panelParams.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        wm.updateViewLayout(panel, panelParams)
        if (focusable) {
            targetInput.requestFocus()
            main.postDelayed({ imm.showSoftInput(targetInput, 0) }, 100)
        } else {
            imm.hideSoftInputFromWindow(targetInput.windowToken, 0)
            targetInput.clearFocus()
        }
    }

    private fun startDetecting() {
        val t = CaptureService.parseNumber(targetInput.text.toString())
        if (t == null) { toast("اكتب الرقم المطلوب أولاً"); return }
        if (TapService.instance == null) { toast("فعّل خدمة الضغط من الإعدادات"); return }
        setPanelFocusable(false)
        updateGeometry()
        target = t
        armed = true
        setTouchable(false)
        active = true
        startBtn.text = "إيقاف"
        readout.text = "جارٍ القراءة…"
    }

    private fun stopDetecting() {
        active = false
        setTouchable(true)
        startBtn.text = "تشغيل"
    }

    /** While running, box and marker must not swallow touches (including our own tap). */
    private fun setTouchable(touchable: Boolean) {
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        for ((v, lp) in listOf(region to regionParams, marker to markerParams)) {
            lp.flags = if (touchable) lp.flags and f.inv() else lp.flags or f
            lp.alpha = if (touchable) 0.7f else 0.35f
            wm.updateViewLayout(v, lp)
        }
    }

    /** Reads actual on-screen positions of the box and marker. */
    private fun updateGeometry() {
        val loc = IntArray(2)
        region.getLocationOnScreen(loc)
        val inset = (RegionView.BORDER_DP * dp + 2 * dp).toInt() // skip our own green border
        cropRect = Rect(
            loc[0] + inset, loc[1] + inset,
            loc[0] + region.width - inset, loc[1] + region.height - inset
        )
        marker.getLocationOnScreen(loc)
        tapX = loc[0] + marker.width / 2f
        tapY = loc[1] + marker.height / 2f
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
        val corner = 36 * dp
        val minSize = (40 * dp).toInt()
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
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    window.post { onDone() }
                }
            }
            true
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        active = false
        running = false
        for (v in listOf<View?>(
            if (::panel.isInitialized) panel else null,
            if (::region.isInitialized) region else null,
            if (::marker.isInitialized) marker else null
        )) {
            try { if (v != null) wm.removeView(v) } catch (_: Exception) {}
        }
        virtualDisplay?.release()
        reader?.close()
        try { projection?.stop() } catch (_: Exception) {}
        recognizer.close()
        if (::workThread.isInitialized) workThread.quitSafely()
        super.onDestroy()
    }
}

/** Green box drawn around the OCR area, with a resize handle in the bottom corner. */
class RegionView(ctx: Context) : View(ctx) {
    companion object { const val BORDER_DP = 3f }
    private val d = ctx.resources.displayMetrics.density
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = BORDER_DP * d; color = Color.rgb(0, 230, 90)
    }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 230, 90) }

    override fun onDraw(c: Canvas) {
        val h = border.strokeWidth / 2
        c.drawRect(h, h, width - h, height - h, border)
        val s = 18 * d
        c.drawRect(width - s, height - s, width.toFloat(), height.toFloat(), handle)
    }
}

/** Red crosshair showing where the tap will land (its center). */
class MarkerView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3 * d; color = Color.RED
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        c.drawCircle(cx, cy, width / 2f - 3 * d, ring)
        c.drawLine(cx, 4 * d, cx, height - 4 * d, ring)
        c.drawLine(4 * d, cy, width - 4 * d, cy, ring)
        c.drawCircle(cx, cy, 3 * d, dot)
    }
}
