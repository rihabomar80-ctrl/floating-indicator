package com.example.floatingindicator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale

class OverlayService : Service() {

    private val slots = listOf("peach", "777", "watermelon")
    private val labels = mapOf("peach" to "🍑", "777" to "777", "watermelon" to "🍉")

    // مناطق الرقم الثاني (بعد /) في كل خانة، نسب من الشاشة: يسار، فوق، يمين، تحت
    private val regions = mapOf(
        "peach" to floatArrayOf(0.04f, 0.783f, 0.34f, 0.806f),
        "777" to floatArrayOf(0.35f, 0.783f, 0.65f, 0.806f),
        "watermelon" to floatArrayOf(0.66f, 0.783f, 0.96f, 0.806f)
    )
    private val multipliers = mapOf("peach" to 2.0, "777" to 8.0, "watermelon" to 2.0)
    private val onColors = mapOf(
        "peach" to "#f59e0b",
        "777" to "#ef4444",
        "watermelon" to "#10b981"
    )
    private val offColor = "#374151"

    private lateinit var wm: WindowManager
    private var bar: LinearLayout? = null
    private var profitView: TextView? = null
    private val cellShapes = HashMap<String, GradientDrawable>()
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    @Volatile private var running = false
    private val ui = Handler(Looper.getMainLooper())

    // آخر قراءة كاملة للرهانات (قبل ما تتصفّر الأرقام)
    @Volatile private var snapshot: Map<String, Double>? = null
    private var cumulative = 0.0
    private var lastCycle: Double? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        addBar()
        startCapture(code, data)
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("ind", "Indicator", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "ind")
            .setContentTitle("Floating Indicator")
            .setContentText("المؤشر شغّال (ضغطة طويلة عليه للإيقاف)")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                1, n,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(1, n)
        }
    }

    private fun addBar() {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val d = resources.displayMetrics.density

        val container = LinearLayout(this)
        container.orientation = LinearLayout.VERTICAL
        container.alpha = 0.7f

        val pv = TextView(this)
        pv.setTextColor(Color.WHITE)
        pv.textSize = 12f
        pv.gravity = Gravity.CENTER
        pv.setBackgroundColor(Color.parseColor("#99000000"))
        profitView = pv
        container.addView(
            pv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (24 * d).toInt())
        )

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        for (slot in slots) {
            val cellBg = GradientDrawable()
            cellBg.cornerRadius = 12f * d
            cellBg.setColor(Color.parseColor(offColor))
            cellShapes[slot] = cellBg

            val tv = TextView(this)
            tv.text = labels[slot]
            tv.setTextColor(Color.WHITE)
            tv.textSize = 14f
            tv.gravity = Gravity.CENTER
            tv.background = cellBg

            val cp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            val m = (3 * d).toInt()
            cp.setMargins(m, m, m, m)
            row.addView(tv, cp)
        }
        container.addView(
            row,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (52 * d).toInt())
        )

        val lp = WindowManager.LayoutParams(
            (240 * d).toInt(), (76 * d).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 40
        lp.y = 200

        var sx = 0f
        var sy = 0f
        var ox = 0
        var oy = 0
        var downTime = 0L
        var moved = false
        container.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y
                    downTime = System.currentTimeMillis(); moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - sx).toInt()
                    val dy = (e.rawY - sy).toInt()
                    if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true
                    lp.x = ox + dx
                    lp.y = oy + dy
                    wm.updateViewLayout(container, lp)
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val held = System.currentTimeMillis() - downTime
                        if (held > 1200) {
                            stopSelf()
                        } else {
                            val w = container.width.coerceAtLeast(1)
                            val idx = ((e.x / w) * 3).toInt().coerceIn(0, 2)
                            onSlotWon(slots[idx])
                        }
                    }
                }
            }
            true
        }
        bar = container
        wm.addView(container, lp)
        updateProfitText()
    }

    // الخانة اللي ضغطت عليها هي اللي ربحت: نخصم قيمتها من مجموع الرهانات
    private fun onSlotWon(slot: String) {
        val s = snapshot ?: return
        val total = s.values.sum()
        val payout = (s[slot] ?: 0.0) * (multipliers[slot] ?: 1.0)
        cumulative += total - payout
        if (slot == "777") {
            lastCycle = cumulative
            cumulative = 0.0
        }
        snapshot = null
        updateProfitText()
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%+,.0f", v)

    private fun updateProfitText() {
        val last = lastCycle
        val txt = "الحالي: " + fmt(cumulative) +
            (if (last != null) "  |  السابق: " + fmt(last) else "")
        profitView?.text = txt
    }

    private fun light(lit: String) {
        for (slot in slots) {
            val c = if (slot == lit) onColors[slot] ?: offColor else offColor
            cellShapes[slot]?.setColor(Color.parseColor(c))
        }
    }

    private fun startCapture(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mpm.getMediaProjection(code, data)
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, ui)

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val w = dm.widthPixels
        val h = dm.heightPixels
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        display = p.createVirtualDisplay(
            "cap", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, null
        )
        running = true
        Thread { loop(w, h) }.start()
    }

    private fun loop(w: Int, h: Int) {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        var cand: String? = null
        var hits = 0
        while (running) {
            try {
                val img = reader?.acquireLatestImage()
                if (img != null) {
                    val plane = img.planes[0]
                    val full = Bitmap.createBitmap(
                        plane.rowStride / plane.pixelStride, h, Bitmap.Config.ARGB_8888
                    )
                    full.copyPixelsFromBuffer(plane.buffer)
                    img.close()

                    val values = HashMap<String, Double?>()
                    for ((slot, r) in regions) {
                        val l = (r[0] * w).toInt()
                        val t = (r[1] * h).toInt()
                        val rw = ((r[2] - r[0]) * w).toInt().coerceAtLeast(1)
                        val rh = ((r[3] - r[1]) * h).toInt().coerceAtLeast(1)
                        val crop = Bitmap.createBitmap(full, l, t, rw, rh)
                        val text = Tasks.await(
                            recognizer.process(InputImage.fromBitmap(crop, 0))
                        ).text
                        values[slot] = parseAmount(text)
                    }

                    // نحفظ القراءة كان الثلاث أرقام تقراو والمجموع > 0
                    if (slots.all { values[it] != null }) {
                        val snap = HashMap<String, Double>()
                        for (s in slots) snap[s] = values[s] ?: 0.0
                        if (snap.values.sum() > 0) snapshot = snap
                    }

                    val slot = pickLowest(values)
                    if (slot == cand) hits++ else { cand = slot; hits = 1 }
                    if (hits >= 2) ui.post { light(slot) }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            Thread.sleep(700)
        }
    }

    // يقرا الرقم اللي بعد "/" (مثال 0/62270 يعطي 62270)
    private fun parseAmount(text: String): Double? {
        val t = text.replace(",", "").replace(" ", "").replace("\n", "")
        val idx = t.indexOf('/')
        val part = if (idx >= 0) t.substring(idx + 1) else t
        val m = Regex("[0-9]+").find(part) ?: return null
        return m.value.toDoubleOrNull()
    }

    private fun pickLowest(values: Map<String, Double?>): String {
        var best = "waiting"
        var bestScore = Double.MAX_VALUE
        for (slot in slots) {
            val v = values[slot] ?: continue
            if (v <= 0) continue
            val score = v * (multipliers[slot] ?: 1.0)
            if (score < bestScore) { bestScore = score; best = slot }
        }
        return best
    }

    override fun onDestroy() {
        running = false
        display?.release()
        reader?.close()
        projection?.stop()
        bar?.let { wm.removeView(it) }
        super.onDestroy()
    }
}
