package com.example.fischmacro

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

// ====================================================================== settings

class Frame(val w: Int, val h: Int, val px: IntArray)

object Cfg {
    var shakeColor = 0
    var barColor = 0
    var fishColor = 0
    var tol = 40
    var areaL = 0.25f
    var areaT = 0.80f
    var areaR = 0.75f
    var areaB = 0.95f
    var areaSet = false
    var castX = 0.5f
    var castY = 0.5f
    var castHoldMs = 700

    fun ready() = shakeColor != 0 && barColor != 0 && fishColor != 0 && areaSet

    fun load(c: Context) {
        val p = c.getSharedPreferences("fisch", Context.MODE_PRIVATE)
        shakeColor = p.getInt("shake", 0)
        barColor = p.getInt("bar", 0)
        fishColor = p.getInt("fish", 0)
        tol = p.getInt("tol", 40)
        areaL = p.getFloat("aL", 0.25f)
        areaT = p.getFloat("aT", 0.80f)
        areaR = p.getFloat("aR", 0.75f)
        areaB = p.getFloat("aB", 0.95f)
        areaSet = p.getBoolean("areaSet", false)
        castX = p.getFloat("castX", 0.5f)
        castY = p.getFloat("castY", 0.5f)
        castHoldMs = p.getInt("castHold", 700)
    }

    fun save(c: Context) {
        c.getSharedPreferences("fisch", Context.MODE_PRIVATE).edit()
            .putInt("shake", shakeColor)
            .putInt("bar", barColor)
            .putInt("fish", fishColor)
            .putInt("tol", tol)
            .putFloat("aL", areaL)
            .putFloat("aT", areaT)
            .putFloat("aR", areaR)
            .putFloat("aB", areaB)
            .putBoolean("areaSet", areaSet)
            .putFloat("castX", castX)
            .putFloat("castY", castY)
            .putInt("castHold", castHoldMs)
            .apply()
    }
}

// ====================================================================== screen capture

class CaptureService : Service() {

    companion object {
        @Volatile var frame: Frame? = null
        @Volatile var snapshot: Frame? = null
        @Volatile var active = false
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "stop"
        private const val DIV = 3
        private const val CHANNEL = "capture"
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var lastFrameAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            shutdown()
            stopSelf()
            return START_NOT_STICKY
        }
        startAsForeground()

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        shutdown()
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data)
        projection = proj

        val ht = HandlerThread("capture").also { it.start() }
        thread = ht
        val handler = Handler(ht.looper)

        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                shutdown()
                stopSelf()
            }
        }, handler)

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        val w = maxOf(dm.widthPixels / DIV, 16)
        val h = maxOf(dm.heightPixels / DIV, 16)

        val ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = ir
        ir.setOnImageAvailableListener({ r -> onImage(r, w, h) }, handler)

        display = proj.createVirtualDisplay(
            "fisch", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            ir.surface, null, handler
        )
        active = true
        return START_NOT_STICKY
    }

    private fun onImage(r: ImageReader, w: Int, h: Int) {
        val img = r.acquireLatestImage() ?: return
        try {
            val now = SystemClock.uptimeMillis()
            if (now - lastFrameAt < 80) return
            lastFrameAt = now

            val plane = img.planes[0]
            val buf = plane.buffer
            val rs = plane.rowStride
            val ps = plane.pixelStride
            val px = IntArray(w * h)
            for (y in 0 until h) {
                var o = y * rs
                val row = y * w
                for (x in 0 until w) {
                    val rr = buf.get(o).toInt() and 0xFF
                    val gg = buf.get(o + 1).toInt() and 0xFF
                    val bb = buf.get(o + 2).toInt() and 0xFF
                    px[row + x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                    o += ps
                }
            }
            frame = Frame(w, h, px)
        } finally {
            img.close()
        }
    }

    private fun shutdown() {
        active = false
        frame = null
        MacroEngine.stop()
        try { display?.release() } catch (_: Exception) {}
        display = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        thread?.quitSafely()
        thread = null
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Screen capture", NotificationManager.IMPORTANCE_LOW)
        )
        val n: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Fisch Macro")
            .setContentText("Screen capture running")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }
}

// ====================================================================== taps, holds, floating bar

class MacroAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: MacroAccessibilityService? = null
        private const val CHUNK_MS = 300L
    }


    var screenW = 0
    var screenH = 0

    private val main = Handler(Looper.getMainLooper())
    private var overlay: LinearLayout? = null
    private var toggleBtn: TextView? = null

    private var holding = false
    private var holdStroke: GestureDescription.StrokeDescription? = null
    private var hx = 0f
    private var hy = 0f

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onServiceConnected() {
        instance = this
        Cfg.load(this)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        addOverlay()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        MacroEngine.stop()
        removeOverlay()
        instance = null
        return super.onUnbind(intent)
    }

    fun tap(x: Float, y: Float) {
        main.post {
            val p = Path().apply { moveTo(x, y) }
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0, 50))
                .build()
            dispatchGesture(g, null, null)
        }
    }

    fun startHold(x: Float, y: Float) {
        main.post {
            if (holding) return@post
            holding = true
            hx = x
            hy = y
            val s = GestureDescription.StrokeDescription(pathAt(), 0, CHUNK_MS, true)
            holdStroke = s
            dispatch(s)
        }
    }

    fun endHold() {
        main.post {
            if (!holding) return@post
            holding = false
            val prev = holdStroke
            holdStroke = null
            if (prev != null) {
                try {
                    dispatch(prev.continueStroke(pathAt(), 0, 1, false))
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun pathAt() = Path().apply { moveTo(hx, hy) }

    private fun dispatch(s: GestureDescription.StrokeDescription) {
        val g = GestureDescription.Builder().addStroke(s).build()
        dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (holding && holdStroke === s) {
                    val next = s.continueStroke(pathAt(), 0, CHUNK_MS, true)
                    holdStroke = next
                    dispatch(next)
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (holding && holdStroke === s) {
                    val fresh = GestureDescription.StrokeDescription(pathAt(), 0, CHUNK_MS, true)
                    holdStroke = fresh
                    dispatch(fresh)
                }
            }
        }, null)
    }

    private fun addOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(170, 0, 0, 0))
        }
        val toggle = TextView(this).apply {
            text = "START"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(28, 18, 28, 18)
            setOnClickListener { toggleMacro() }
        }
        val snap = TextView(this).apply {
            text = "SNAP"
            setTextColor(Color.YELLOW)
            textSize = 15f
            setPadding(28, 18, 28, 18)
            setOnClickListener {
                val f = CaptureService.frame
                if (f == null) toast("Start screen capture in the app first")
                else {
                    CaptureService.snapshot = f
                    toast("Snapshot saved - open the app and press Calibrate")
                }
            }
        }
        box.addView(toggle)
        box.addView(snap)
        toggleBtn = toggle

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 8
        lp.y = 8
        wm.addView(box, lp)
        overlay = box
    }

    private fun removeOverlay() {
        try {
            overlay?.let { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) }
        } catch (_: Exception) {
        }
        overlay = null
    }

    private fun toggleMacro() {
        if (MacroEngine.running) {
            MacroEngine.stop()
            return
        }
        Cfg.load(this)
        when {
            CaptureService.frame == null -> toast("Start screen capture in the app first")
            !Cfg.ready() -> toast("Calibrate first (open the app)")
            else -> {
                MacroEngine.start()
                refreshLabel()
            }
        }
    }

    fun refreshLabel() {
        main.post { toggleBtn?.text = if (MacroEngine.running) "STOP" else "START" }
    }

    private fun toast(msg: String) {
        main.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }
}

// ====================================================================== the fishing loop

object MacroEngine {
    @Volatile var running = false
        private set
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread {
            try {
                while (running) cycle()
            } finally {
                running = false
                MacroAccessibilityService.instance?.endHold()
                MacroAccessibilityService.instance?.refreshLabel()
            }
        }.also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
        MacroAccessibilityService.instance?.endHold()
        MacroAccessibilityService.instance?.refreshLabel()
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    private fun cycle() {
        val svc = MacroAccessibilityService.instance ?: run { running = false; return }
        val castX = Cfg.castX * svc.screenW
        val castY = Cfg.castY * svc.screenH

        // 1. cast
        svc.startHold(castX, castY)
        sleep(Cfg.castHoldMs.toLong())
        svc.endHold()
        sleep(900)

        // 2. shake until the reel bar shows up
        val t0 = System.currentTimeMillis()
        var reeling = false
        while (running && System.currentTimeMillis() - t0 < 20000) {
            val f = CaptureService.frame
            if (f == null) { sleep(50); continue }
            if (barRange(f) != null) { reeling = true; break }
            val p = findShake(f)
            if (p != null) {
                val k = svc.screenW.toFloat() / f.w
                svc.tap(p.first * k, p.second * k)
                sleep(140)
            } else {
                sleep(60)
            }
        }
        if (!running) return

        // 3. reel
        if (reeling) reel(svc, castX, castY)

        // 4. let the catch animation finish
        sleep(1800)
    }

    private fun reel(svc: MacroAccessibilityService, holdX: Float, holdY: Float) {
        val t0 = System.currentTimeMillis()
        var miss = 0
        while (running && System.currentTimeMillis() - t0 < 45000) {
            val f = CaptureService.frame
            if (f == null) { sleep(40); continue }
            val bar = barRange(f)
            val fish = fishX(f)

            if (bar == null && fish < 0f) {
                miss++
                if (miss > 20) break
                sleep(40)
                continue
            }
            miss = 0
            if (bar != null && fish >= 0f) {
                val center = (bar.first + bar.second) / 2f
                val dead = 2f
                if (fish > center + dead) svc.startHold(holdX, holdY)
                else if (fish < center - dead) svc.endHold()
            }
            sleep(30)
        }
        svc.endHold()
    }

    private fun near(c: Int, t: Int, tol: Int): Boolean {
        val d = abs(((c shr 16) and 255) - ((t shr 16) and 255)) +
                abs(((c shr 8) and 255) - ((t shr 8) and 255)) +
                abs((c and 255) - (t and 255))
        return d <= tol * 3
    }

    private fun barRange(f: Frame): Pair<Int, Int>? {
        val l = (Cfg.areaL * f.w).toInt().coerceIn(0, f.w - 1)
        val r = (Cfg.areaR * f.w).toInt().coerceIn(l + 1, f.w)
        val t = (Cfg.areaT * f.h).toInt().coerceIn(0, f.h - 1)
        val b = (Cfg.areaB * f.h).toInt().coerceIn(t + 1, f.h)
        var minX = Int.MAX_VALUE
        var maxX = -1
        var n = 0
        for (y in t until b) {
            val row = y * f.w
            for (x in l until r) {
                if (near(f.px[row + x], Cfg.barColor, Cfg.tol)) {
                    n++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                }
            }
        }
        return if (n >= 8) Pair(minX, maxX) else null
    }

    private fun fishX(f: Frame): Float {
        val l = (Cfg.areaL * f.w).toInt().coerceIn(0, f.w - 1)
        val r = (Cfg.areaR * f.w).toInt().coerceIn(l + 1, f.w)
        val t = (Cfg.areaT * f.h).toInt().coerceIn(0, f.h - 1)
        val b = (Cfg.areaB * f.h).toInt().coerceIn(t + 1, f.h)
        var sum = 0L
        var n = 0
        for (y in t until b) {
            val row = y * f.w
            for (x in l until r) {
                if (near(f.px[row + x], Cfg.fishColor, Cfg.tol)) {
                    sum += x
                    n++
                }
            }
        }
        return if (n >= 2) sum.toFloat() / n else -1f
    }

    private fun findShake(f: Frame): Pair<Float, Float>? {
        val cell = 6
        val gw = (f.w + cell - 1) / cell
        val gh = (f.h + cell - 1) / cell
        val counts = IntArray(gw * gh)
        for (y in 0 until f.h) {
            val row = y * f.w
            for (x in 0 until f.w) {
                if (near(f.px[row + x], Cfg.shakeColor, Cfg.tol)) {
                    counts[(y / cell) * gw + (x / cell)]++
                }
            }
        }
        var best = 0
        var bestN = 0
        for (i in counts.indices) {
            if (counts[i] > bestN) { bestN = counts[i]; best = i }
        }
        if (bestN < 4) return null

        val bx = best % gw
        val by = best / gw
        val y0 = ((by - 1) * cell).coerceAtLeast(0)
        val y1 = ((by + 2) * cell).coerceAtMost(f.h)
        val x0 = ((bx - 1) * cell).coerceAtLeast(0)
        val x1 = ((bx + 2) * cell).coerceAtMost(f.w)
        var sx = 0L
        var sy = 0L
        var n = 0
        for (y in y0 until y1) {
            val row = y * f.w
            for (x in x0 until x1) {
                if (near(f.px[row + x], Cfg.shakeColor, Cfg.tol)) {
                    sx += x; sy += y; n++
                }
            }
        }
        return if (n == 0) null else Pair(sx.toFloat() / n, sy.toFloat() / n)
    }
}

// ====================================================================== calibration screen

class CalibrateActivity : Activity() {

    private enum class Mode { SHAKE, BAR, FISH, AREA, CAST }

    private var mode = Mode.SHAKE
    private var corner: Pair<Int, Int>? = null
    private lateinit var info: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.load(this)

        val f = CaptureService.snapshot
        if (f == null) {
            Toast.makeText(this, "No snapshot yet. Press SNAP on the floating bar while in Roblox.", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val bmp = Bitmap.createBitmap(f.px, f.w, f.h, Bitmap.Config.ARGB_8888)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun b(label: String, m: Mode, hint: String) = Button(this).apply {
            text = label
            textSize = 11f
            setOnClickListener { mode = m; corner = null; info.text = hint }
            bar.addView(this, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        b("Shake btn", Mode.SHAKE, "Tap the SHAKE button's colour")
        b("Bar", Mode.BAR, "Tap the PLAYER BAR's colour (use a snapshot taken mid-reel)")
        b("Fish", Mode.FISH, "Tap the FISH icon's colour")
        b("Reel area", Mode.AREA, "Tap two opposite corners of the reel bar strip")
        b("Cast pt", Mode.CAST, "Tap where to hold for casting/reeling (any empty spot)")

        info = TextView(this).apply {
            text = "Pick a mode above, then tap the screenshot."
            setPadding(16, 8, 16, 8)
        }
        val done = Button(this).apply {
            text = "Done"
            setOnClickListener { Cfg.save(this@CalibrateActivity); finish() }
        }

        val iv = ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            setOnTouchListener { v: View, e: MotionEvent ->
                if (e.action == MotionEvent.ACTION_DOWN) {
                    val inv = Matrix()
                    (v as ImageView).imageMatrix.invert(inv)
                    val pt = floatArrayOf(e.x, e.y)
                    inv.mapPoints(pt)
                    val x = pt[0].toInt()
                    val y = pt[1].toInt()
                    if (x in 0 until f.w && y in 0 until f.h) handle(f, x, y)
                }
                true
            }
        }

        root.addView(bar)
        root.addView(info)
        root.addView(iv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(done)
        setContentView(root)
    }

    private fun handle(f: Frame, x: Int, y: Int) {
        val c = f.px[y * f.w + x]
        when (mode) {
            Mode.SHAKE -> { Cfg.shakeColor = c; msg("Shake colour set") }
            Mode.BAR -> { Cfg.barColor = c; msg("Bar colour set") }
            Mode.FISH -> { Cfg.fishColor = c; msg("Fish colour set") }
            Mode.CAST -> {
                Cfg.castX = x.toFloat() / f.w
                Cfg.castY = y.toFloat() / f.h
                msg("Cast/hold point set")
            }
            Mode.AREA -> {
                val first = corner
                if (first == null) {
                    corner = Pair(x, y)
                    msg("Corner 1 set - tap the opposite corner")
                } else {
                    Cfg.areaL = minOf(first.first, x).toFloat() / f.w
                    Cfg.areaR = maxOf(first.first, x).toFloat() / f.w
                    Cfg.areaT = minOf(first.second, y).toFloat() / f.h
                    Cfg.areaB = maxOf(first.second, y).toFloat() / f.h
                    Cfg.areaSet = true
corner = null
                    msg("Reel area set")
                }
            }
        }
        Cfg.save(this)
    }

    private fun msg(s: String) {
        info.text = s
    }
}

// ====================================================================== main screen

class MainActivity : Activity() {

    private val REQ_CAPTURE = 1001
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Cfg.load(this)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, 16, 0, 4) }
        fun button(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t
            setOnClickListener { onClick() }
        }

        status = TextView(this).apply { textSize = 14f }
        col.addView(status)

        col.addView(label("1. Allow the app to tap for you"))
        col.addView(button("Open Accessibility settings (enable Fisch Macro)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })

        col.addView(label("2. Start screen capture (screen recording)"))
        col.addView(button("Start screen capture") {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        })
        col.addView(button("Stop screen capture") {
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
            refresh()
        })

        col.addView(label("3. Open Roblox/Fisch, press SNAP on the floating bar mid-reel, then:"))
        col.addView(button("Calibrate colours from snapshot") {
            startActivity(Intent(this, CalibrateActivity::class.java))
        })

        col.addView(label("Colour tolerance"))
        val tolText = TextView(this)
        val tolBar = SeekBar(this).apply {
            max = 95
            progress = Cfg.tol - 5
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    Cfg.tol = p + 5
                    tolText.text = "Tolerance: ${Cfg.tol}"
                    if (fromUser) Cfg.save(this@MainActivity)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        tolText.text = "Tolerance: ${Cfg.tol}"
        col.addView(tolText)
        col.addView(tolBar)

        col.addView(label("Cast hold time"))
        val castText = TextView(this)
        val castBar = SeekBar(this).apply {
            max = 18
            progress = (Cfg.castHoldMs - 200) / 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    Cfg.castHoldMs = 200 + p * 100
                    castText.text = "Cast hold: ${Cfg.castHoldMs} ms"
                    if (fromUser) Cfg.save(this@MainActivity)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        castText.text = "Cast hold: ${Cfg.castHoldMs} ms"
        col.addView(castText)
        col.addView(castBar)

        col.addView(label(
            "Then switch to Roblox, equip your rod, and press START on the floating bar " +
                    "(top-left of the screen). Press STOP to stop."
        ))

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        Cfg.load(this)
        refresh()
    }

    private fun a11yEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains(packageName)
    }

    private fun refresh() {
        status.text = "Accessibility: " + (if (a11yEnabled()) "ON" else "OFF") +
                "\nScreen capture: " + (if (CaptureService.active) "ON" else "OFF") +
                "\nCalibrated: " + (if (Cfg.ready()) "yes" else "no")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == Activity.RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_CODE, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
            startForegroundService(i)
            status.postDelayed({ refresh() }, 800)
        }
    }
}
