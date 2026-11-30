package com.numbertap.trader

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {

    private lateinit var status: TextView

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                val i = Intent(this, TraderService::class.java)
                    .putExtra(TraderService.EXTRA_CODE, res.resultCode)
                    .putExtra(TraderService.EXTRA_DATA, res.data)
                startForegroundService(i)
                moveTaskToBack(true)
            } else {
                Toast.makeText(this, "لم يتم السماح بتسجيل الشاشة", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            layoutDirection = LinearLayout.LAYOUT_DIRECTION_RTL
        }

        status = TextView(this).apply {
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, pad)
        }
        root.addView(status)

        fun btn(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
            root.addView(this)
        }

        btn("١) السماح بالظهور فوق التطبيقات") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        btn("٢) تفعيل خدمة الضغط (إمكانية الوصول)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        btn("٣) تشغيل اللوحة العائمة") { start() }

        root.addView(TextView(this).apply {
            setPadding(0, pad, 0, 0)
            textSize = 14f
            gravity = Gravity.START
            text = """
                طريقة الاستعمال:
                • المربع الأصفر: اجعله يغطي منطقة الشموع فقط. لا تُدخل فيه أزرار الشراء والبيع، ولا شريط الأسعار على اليمين.
                • حرّك المربع من مقبض «تحريك» أعلاه، وكبّره أو صغّره من المقبض في زاويته السفلية. داخل المربع تستطيع استعمال الشارت عادياً.
                • زر «تصغير» يحوّل اللوحة إلى دائرة صغيرة 📈. اضغط الدائرة لفتح اللوحة من جديد، أو اسحبها لتحريكها.
                • الدائرة الخضراء «شراء»: ضعها فوق زر الشراء في المنصة.
                • الدائرة الحمراء «بيع»: ضعها فوق زر البيع في المنصة.
                • اختر في اللوحة الفريم نفسه الظاهر في الشارت (مثلاً 1 دقيقة).
                • يقرأ التطبيق الشارت قبل إغلاق كل شمعة بثانية، ويحسب المؤشرات بنفسه (بولنجر و RSI و ADX)، فلا داعي لإضافتها للشارت.
                • «ضغط تلقائي»: يضغط على شراء أو بيع عند الإشارة، سواء كان حسابك في المنصة تجريبياً أو حقيقياً، ويتوقف بعد عدد الصفقات الذي تحدده.
                • «تنبيه فقط»: صوت وكتابة الإشارة بدون ضغط.
                • مستوى الصرامة: «صارم» إشارات قليلة، «متوسط» أكثر، «نشط» أكثر بكثير لكن جودتها أقل.
                • لا تضع اللوحة السوداء فوق الشموع.

                لقراءة صحيحة:
                • شموع ممتلئة خضراء وحمراء، مع فراغ صغير بين كل شمعة وأخرى (كبّر الشارت قليلاً).
                • يجب أن تظهر 30 شمعة على الأقل داخل المربع، والأفضل 40 أو أكثر.
                • احذف المؤشرات الملونة بالأخضر أو الأحمر من الشارت حتى لا تختلط بالشموع.
                • اترك الشارت على آخر شمعة (لا تسحبه إلى الماضي).

                ملاحظة لأندرويد 13 وما بعده: إذا كان زر الخدمة رمادياً، افتح
                معلومات التطبيق ← ⋮ ← «السماح بالإعدادات المقيدة» ثم فعّلها.
            """.trimIndent()
        })

        setContentView(ScrollView(this).apply { addView(root) })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        val overlay = Settings.canDrawOverlays(this)
        val acc = TapService.instance != null
        status.text = buildString {
            append(if (overlay) "✅" else "❌").append(" الظهور فوق التطبيقات\n")
            append(if (acc) "✅" else "❌").append(" خدمة الضغط")
        }
    }

    private fun start() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "اسمح بالظهور فوق التطبيقات أولاً", Toast.LENGTH_SHORT).show(); return
        }
        if (TapService.instance == null) {
            Toast.makeText(this, "فعّل خدمة الضغط أولاً", Toast.LENGTH_SHORT).show(); return
        }
        if (TraderService.running) {
            Toast.makeText(this, "اللوحة تعمل بالفعل", Toast.LENGTH_SHORT).show(); return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        captureLauncher.launch(mpm.createScreenCaptureIntent())
    }
}
