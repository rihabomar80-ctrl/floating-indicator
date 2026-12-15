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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class OverlayService : Service() {

    // مناطق الخانات كنسب من الشاشة: يسار، فوق، يمين، تحت
    // عدّلها حسب شاشة اللعبة عندك
    private val regions = mapOf(
        "peach" to floatArrayOf(0.10f, 0.80f, 0.30f, 0.85f),
        "777" to floatArrayOf(0.40f, 0.80f, 0.60f, 0.85f),
        "watermelon" to floatArrayOf(0.70f, 0.80f, 0.90f, 0.85f)
    )
    private val multipliers = mapOf("peach" to 2.0, "777" to 8.0, "watermelon" to 2.0)
    private val colors = mapOf(
        "peach" to "#f59e0b",
        "777" to "#ef4444",
        "watermelon" to "#10b981",
        "waiting" to "#374151"
    )

    private lateinit var wm: WindowManager
    private lateinit var bubble: View
    private lateinit var shape: GradientDrawable
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    @Volatile private var running = false
    private val ui = Handler(Looper.getMainLooper())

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
        addBubble()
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
            .setContentText("المؤشر شغّال (اضغط مطولًا على الدايرة للإيقاف)")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

      private fun addBubble() {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val size = (70 * resources.displayMetrics.density).toInt()
        val waitingColor = android.graphics.Color.parseColor("#374151")
        shape = GradientDrawable()
        shape.shape = GradientDrawable.OVAL
        shape.setColor(waitingColor)
        bubble = View(this).apply {
            background = shape
            alpha = 0.5f
        }  
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 200
        }
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0
        var downTime = 0L; var moved = false
        bubble.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y
                    downTime = System.currentTimeMillis(); moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - sx).toInt(); val dy = (e.rawY - sy).toInt()
                    if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true
                    lp.x = ox + dx; lp.y = oy + dy
                    wm.updateViewLayout(bubble, lp)
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && System.currentTimeMillis() - downTime > 800) stopSelf()
                }
            }
            true
        }
        wm.addView(bubble, lp)
    }

    private fun startCapture(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mpm.getMediaProjection(code, data)
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, ui)

        val dm = resources.displayMetrics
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
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val full = Bitmap.createBitmap(
                        rowStride / pixelStride, h, Bitmap.Config.ARGB_8888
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
                    val slot = pickLowest(values)
                    if (slot == cand) hits++ else { cand = slot; hits = 1 }
                    if (hits >= 2) {
                        val c = Color.parseColor(colors[slot] ?: colors["waiting"])
                        ui.post { shape.setColor(c) }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            Thread.sleep(700)
        }
    }

    private fun parseAmount(text: String): Double? {
        val t = text.replace(",", "").replace(" ", "")
        val m = Regex("([0-9]+(?:\\.[0-9]+)?)([KkMm])?").find(t) ?: return null
        var v = m.groupValues[1].toDoubleOrNull() ?: return null
        when (m.groupValues[2].uppercase()) {
            "K" -> v *= 1_000
            "M" -> v *= 1_000_000
        }
        return v
    }

    private fun pickLowest(values: Map<String, Double?>): String {
        var best = "waiting"
        var bestScore = Double.MAX_VALUE
        for (slot in listOf("peach", "777", "watermelon")) {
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
        if (::bubble.isInitialized) wm.removeView(bubble)
        super.onDestroy()
    }
}
