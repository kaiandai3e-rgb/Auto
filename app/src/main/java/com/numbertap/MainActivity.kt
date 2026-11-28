package com.numbertap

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
                val i = Intent(this, CaptureService::class.java)
                    .putExtra(CaptureService.EXTRA_CODE, res.resultCode)
                    .putExtra(CaptureService.EXTRA_DATA, res.data)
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
                • المربع الأخضر: اسحبه فوق الرقم، واسحب زاويته السفلية لتغيير الحجم. اجعله يحيط بالرقم فقط.
                • الدائرة الحمراء: ضعها فوق المكان الذي تريد الضغط عليه.
                • في اللوحة: اكتب الرقم المطلوب، واختر الشرط (≥ أو = أو ≤)، ثم اضغط «تشغيل».
                • الشرط «≥» أفضل من «=» لأن الرقم قد يقفز بين قراءتين.
                • بعد الضغط لا يضغط مرة أخرى حتى يختفي الشرط ثم يتحقق من جديد (جولة جديدة).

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
        if (CaptureService.running) {
            Toast.makeText(this, "اللوحة تعمل بالفعل", Toast.LENGTH_SHORT).show(); return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        captureLauncher.launch(mpm.createScreenCaptureIntent())
    }
}
