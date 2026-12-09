package com.poolpredictor2

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PixelFormat as GfxPixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.poolpredictor2.geometry.ShotGeometry
import com.poolpredictor2.geometry.ShotPlanner
import com.poolpredictor2.ui.MenuStatus
import com.poolpredictor2.ui.OverlayMenu
import com.poolpredictor2.ui.AutoPlayBubbleView
import com.poolpredictor2.ui.OverlaySettings
import com.poolpredictor2.vision.AimRefiner
import com.poolpredictor2.vision.AimSmoother
import com.poolpredictor2.vision.CueBallDetector
import com.poolpredictor2.vision.CueBallState
import com.poolpredictor2.vision.StickDetector
import com.poolpredictor2.vision.StickState
import com.poolpredictor2.vision.TableDetector
import com.poolpredictor2.vision.TableRegion
import com.poolpredictor2.vision.TargetBallAppearance
import com.poolpredictor2.vision.TargetBallColor
import com.poolpredictor2.vision.TargetBallDetector
import com.poolpredictor2.vision.TargetBallPattern
import com.poolpredictor2.vision.TargetBallResult
import com.poolpredictor2.vision.TargetBallTracker
import com.poolpredictor2.vision.TargetStubDetector
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Android Overlay Service untuk 8ball-android-overlay-v2.
 *
 * LOCKED SPECIFICATIONS:
 * - Khusus Android (WindowManager overlay), terpisah dari Project 1 (PC).
 * - Hanya menggambar 2 garis:
 *   1. Cue Ball -> Ghost Ball (Putih)
 *   2. Target Ball -> Pocket (Warna sesuai bola LIVE dari TargetBallDetector, termasuk efek strip)
 * - No Auto Play (tidak ada injeksi sentuhan otomatis).
 * - Panjang garis dinamis mengikuti Cue Power (OverlaySettings.cuePower).
 * - Garis ter-clip ketat di dalam area meja.
 * - LIVE memakai TargetBallDetector + TargetBallTracker, tanpa bola MOCK dan tanpa fallback manual angle.
 */
class PredictorService : Service() {

    /** Satu keputusan hanya boleh memakai data yang diturunkan dari frame capture identik. */
    private data class DecisionSnapshot(
        val frameId: Long,
        val cue: CueBallState,
        val target: TargetBallResult,
        val aim: StickState,
        val plan: ShotPlanner.Candidate?,
        val geometry: ShotGeometry.ShotPredictionResult,
        val capturedAtMs: Long
    )

    private fun isTargetWorkerBusy(): Boolean = synchronized(trackerLock) {
        targetBusyToken != null
    }

    private lateinit var windowManager: WindowManager
    private lateinit var themeManager: ThemeManager
    private lateinit var overlayCanvasView: TrajectoryOverlayView
    private lateinit var themePrefs: SharedPreferences
    private var menu: OverlayMenu? = null
    private var autoPlayBubble: AutoPlayBubbleView? = null
    @Volatile private var isAutoPlayEnabled: Boolean = false
    // Satu tembakan per sesi ON; perlu Pause lalu Play lagi untuk meng-arm tembakan berikutnya.
    private val autoPlayShotDispatched = AtomicBoolean(false)

    // Bar power 8 Ball Pool = strip vertikal di sisi kiri layar (landscape); power diatur dengan menarik
    // stik di bar itu ke bawah lalu melepasnya. Posisi bar (OverlaySettings.powerBarX / StartY / FullY)
    // dalam pecahan ukuran layar penuh, bisa disetel lewat menu tab Power & Spin.
    private val autoPlayPullMs = 450L        // lama tarikan dari atas ke titik power
    private val autoPlayAimStableDeg = 0.6f  // sudut dianggap diam kalau bergeser kurang dari ini
    private val autoPlayAimStableMs = 400L   // sudut harus diam selama ini sebelum menembak
    private val autoPlayGeomStableMs = 400L  // prediksi ShotGeometry harus valid selama ini
    @Volatile private var autoPlayLastAim = Float.NaN
    @Volatile private var autoPlayAimChangedMs = 0L
    // Sejak kapan prediksi ShotGeometry valid terus-menerus (0 = sedang tidak valid).
    @Volatile private var geomValidSinceMs = 0L
    // Timestamp hasil deteksi aktual; data yang hanya di-hold tidak boleh dipakai untuk Auto Play.
    @Volatile private var autoPlayCueFreshAtMs = 0L
    @Volatile private var autoPlayTargetFreshAtMs = 0L
    @Volatile private var autoPlayAimFreshAtMs = 0L
    @Volatile private var autoPlayGeometryFreshAtMs = 0L

    // Planner (Best Shot Solver) + aturan; koordinat layar (px). Dihitung di thread capture.
    @Volatile private var plannerBest: ShotPlanner.Candidate? = null
    @Volatile private var plannerUpdatedMs = 0L
    @Volatile private var plannerStableSinceMs = 0L
    @Volatile private var plannerLegal: Set<Int> = emptySet()
    @Volatile private var plannerNote = "-"
    @Volatile private var plannerStableAngleDeg = 0f   // sudut rencana saat timer kestabilan dimulai
    // Keputusan tembakan yang DIKUNCI: target, poket, sudut, dan power tidak berubah-ubah sampai
    // tembakan selesai atau meja berubah. plannerBest = rencana terkunci (atau calon yang belum stabil).
    @Volatile private var lockedShot: ShotPlanner.Candidate? = null
    private var lockedMissingSinceMs = 0L
    private var eightOnlySinceMs = 0L                  // sejak kapan HANYA bola 8 yang tampak legal
    @Volatile private var predTargetNumber: Int? = null   // bola yang kena menurut bidikan SAAT INI

    // Auto Aim: memutar bidikan lewat swipe di meja, loop tertutup (dipelajari saat jalan).
    private val aimController = AimController()
    private var aimPending: AimController.Move? = null
    private var aimBeforeDeg = 0f
    private var aimIdleSinceMs = 0L

    // Bacaan sudut MENTAH (sebelum deadband/aimSpeed/smoother) untuk loop Auto Aim. Filter tampilan itu
    // menelan koreksi kecil (stik-saja: 1,6 derajat), sehingga loop tidak pernah melihat hasil swipe-nya.
    private val rawAimAngle = FloatArray(RAW_AIM_BUF)
    private val rawAimTime = LongArray(RAW_AIM_BUF)
    private val rawAimLine = BooleanArray(RAW_AIM_BUF)
    private var rawAimCount = 0
    private var rawAimHead = 0
    // Sejak kapan bidikan SAAT INI diprediksi masuk poket dan sah menurut aturan (0 = tidak).
    @Volatile private var pocketValidSinceMs = 0L

    // Debug Auto Play: alasan terakhir tembakan tertahan (tampil di layar dan Logcat tag "AutoPlay").
    @Volatile private var autoPlayStatus = "-"
    private var autoPlayLastLogKey = ""
    private var autoPlayLastLogMs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isRunning = false

    private val themePrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key != Config.KEY_THEME_ID || !isRunning) return@OnSharedPreferenceChangeListener
        val selected = prefs.getString(Config.KEY_THEME_ID, Config.DEFAULT_THEME_ID)
            ?: Config.DEFAULT_THEME_ID
        mainHandler.post {
            if (!isRunning) return@post
            if (themeManager.switchTheme(selected)) {
                menu?.destroy()
                setupMenu()
                if (autoPlayBubble != null) menu?.setMenuVisible(false)
            }
        }
    }

    // ---- Screen capture (MediaProjection) ----
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var frameCount = 0
    private var lastFpsTime = 0L
    @Volatile private var lastFps = 0f

    // Ukuran frame capture saat ini (px) dan ukuran layar nyata (px), keduanya sesuai rotasi aktif
    @Volatile private var capW = 0
    @Volatile private var capH = 0
    @Volatile private var realW = 0
    @Volatile private var realH = 0
    private var lastRotation = -1

    // ---- Deteksi meja ----
    @Volatile private var tableRegion: TableRegion? = null
    @Volatile private var resetDetectionRequested = false
    private var pendingRegion: TableRegion? = null   // hanya diakses dari thread capture
    private var missCount = 0                         // hanya diakses dari thread capture
    private var lastDetectTime = 0L                   // hanya diakses dari thread capture

    // ---- Deteksi bola putih ----
    @Volatile private var detectedCue: CueBallState? = null
    private var cueMissCount = 0          // hanya diakses dari thread capture
    private var lastCueTime = 0L          // hanya diakses dari thread capture
    private var lastCueSeenTime = 0L      // terakhir bola putih benar-benar terlihat (thread capture)

    // ---- Deteksi bola target (LIVE + Tracker) ----
    @Volatile private var detectedTargets: TargetBallResult? = null
    private val targetBallTracker = TargetBallTracker()
    private var lastTargetTime = 0L       // hanya diakses dari thread capture
    private var targetMissCount = 0       // thread worker target (direset dari thread capture)

    // Deteksi bola target jalan di thread worker sendiri supaya tidak memblokir bola putih & stik.
    // Frame disalin (snapshot) dulu karena Image ditutup setelah onFrame selesai.
    // Worker deteksi berjalan di pool background Kotlin, tidak pernah di Main Thread.
    private var targetScope: CoroutineScope? = null
    // Token kepemilikan worker; seluruh akses dilindungi trackerLock.
    private var targetBusyToken: Long? = null
    private var nextTargetToken = 1L
    @Volatile private var detectedTargetsFrameId = -1L
    @Volatile private var captureFrameId = 0L
    private var targetSnapshot: ByteBuffer? = null    // hanya disentuh thread capture saat worker tidak sibuk
    private val trackerLock = Any()
    @Volatile private var targetGeneration = 0        // naik saat deteksi direset; hasil lama dibuang
    @Volatile private var targetWorkNs = 0L           // lama deteksi bola target terakhir
    @Volatile private var lastOverlayDrawMs = 0L

    // ---- Simpan frame debug ----
    @Volatile private var saveFrameRequested = false

    // true kalau sudut bidik terakhir diperhalus dari garis putih panduan game (AimRefiner)
    @Volatile private var aimFromLine = false
    // Sumber sudut yang BENAR-BENAR dipakai matematika: "garis" (AimRefiner, mentah), "garis-kunci" (garis
    // terakhir yang dikunci karena garis sedang tertutup) atau "stik" (cadangan dari StickDetector).
    @Volatile private var aimSource = "stik"
    // Ujung garis putih game (jarak dari pusat bola putih, dinormalisasi lebar frame) dan kapan terbaca.
    @Volatile private var gameLineLenNorm = 0f
    @Volatile private var gameLineMs = 0L

    // alasan terakhir garis target ada/tidak ada (untuk Mode Diagnostik)
    @Volatile private var lastGeomNote = ""

    // ---- Diagnostik stik vs bola putih (hanya log + frame debug, tidak mengubah deteksi) ----
    // jarak ujung stik terdeteksi ke tengah bola putih (px frame); NaN = ujung stik tak tersedia
    @Volatile private var dbgStickDistPx = Float.NaN
    // selisih tegak lurus: tengah bola putih terhadap sumbu stik (garis lewat ujung stik searah sudut bidik)
    @Volatile private var dbgStickOffsetPx = Float.NaN
    private var lastAimLogMs = 0L         // hanya diakses dari thread capture

    // ---- Arah bola target dari garis putih pendek bawaan game (lebih akurat dari hitungan ghost) ----
    // Diisi di thread capture, dibaca saat menggambar. Koordinat bola NORMALIZED (0..1) terhadap frame.
    @Volatile private var stubAngleDeg = Float.NaN
    @Volatile private var stubBallNormX = 0f
    @Volatile private var stubBallNormY = 0f
    @Volatile private var stubUpdatedMs = 0L
    // Terakhir kali garis game BENAR-BENAR terbaca detektor (bukan sekadar dikunci). Hanya untuk diagnostik.
    @Volatile private var stubDetectedMs = 0L
    // Kunci hasil garis putih: aim dan bola yang sama = garis game yang sama, jadi hasil dipertahankan
    // (tidak kedaluwarsa 300 ms) dan selisih kecil diabaikan supaya garis target tidak bergoyang.
    @Volatile private var stubKeyAimDeg = Float.NaN
    @Volatile private var dbgStubNote = "garis game: belum dicek"
    private var lastStubLogMs = 0L        // hanya diakses dari thread capture

    // ---- Pengunci garis: jangan bergoyang kalau pemain tidak menyentuh apa-apa ----
    private var lastLineMs = 0L                    // kapan sudut terakhir terbaca dari garis putih game
    private val aimDeadbandLineDeg = 0.4f          // selisih sudut (garis putih) di bawah ini = diam
    private val aimDeadbandStickDeg = 1.6f         // selisih sudut (hanya stik, kurang akurat) di bawah ini = diam
    private val aimStickOnlyIgnoreDeg = 3.0f       // hanya-stik diabaikan kalau garis putih baru terbaca
    private val aimLineHoldMs = 1500L
    // Stik gagal terbaca beberapa frame berturut-turut (sering sebentar saja, sudut kembali sama) jangan
    // langsung membuang sudut bidik, karena overlay jadi kedip. Sudut terakhir ditahan selama ini (waktu HP).
    private val stickHoldMs = 1000L
    private var lastStickOkMs = 0L                 // kapan stik/garis terakhir terbaca (thread capture)

    // Kunci sudut garis putih game. Begitu garis overlay pas dengan garis game, overlay menutupi garis putih
    // itu sehingga AimRefiner tidak bisa membacanya; tanpa kunci, sudut pindah ke sudut stik (kurang akurat),
    // garis game terbuka lagi, sudut loncat balik, tertutup lagi, dst (overlay "gerak-gerak"). Selama sudut
    // stik masih searah (< aimStickOnlyIgnoreDeg) dan bola putih tidak pindah, sudut garis terakhir dipertahankan.
    private var lastLineAngle = Float.NaN
    // Perataan sudut bidik: rata-rata 5 frame terakhir + deadzone 0,5 derajat (hanya thread capture)
    private val aimSmoother = AimSmoother(windowSize = 5, deadzoneDeg = 0.5f, snapJumpDeg = 3.0f)
    private var lockCueX = Float.NaN
    private var lockCueY = Float.NaN
    private val aimLockCueMovePx = 4f
    private val cueDeadbandPx = 1.5f               // geser bola putih di bawah ini (px capture) = diam

    // ---- Stik / sudut bidik asli ----
    @Volatile private var detectedAim: StickState? = null
    private var stickMissCount = 0        // hanya diakses dari thread capture

    // ---- Render on-demand ----
    @Volatile private var overlayDirty = true
    private var lastDrawTime = 0L

    private val renderLoop = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val now = SystemClock.uptimeMillis()
            if (overlayDirty || now - lastDrawTime >= Config.OVERLAY_HEARTBEAT_MS) {
                overlayDirty = false
                lastDrawTime = now
                overlayCanvasView.invalidate()
            }
            mainHandler.postDelayed(this, Config.FRAME_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        themeManager = ThemeManager(this)
        themePrefs = getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)
        themePrefs.registerOnSharedPreferenceChangeListener(themePrefsListener)
        applySavedThemeFromPrefs()

        setupTrajectoryOverlay()
        setupMenu()

        isRunning = true
        mainHandler.post(renderLoop)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        applySavedThemeFromPrefs()
        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (data == null || code == 0) {
            setCaptureStatus("Capture: tidak ada izin")
            return START_NOT_STICKY
        }
        // Wajib dipanggil sebelum getMediaProjection()
        startAsForeground()
        startCapture(code, data)
        return START_NOT_STICKY
    }

    private fun applySavedThemeFromPrefs() {
        val prefs = getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)
        val savedTheme = prefs.getString(Config.KEY_THEME_ID, Config.DEFAULT_THEME_ID)
            ?: Config.DEFAULT_THEME_ID
        themeManager.switchTheme(savedTheme)
    }

    private fun startAsForeground() {
        val channelId = "pp2_capture"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, "PoolPredictor2", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setContentTitle("PoolPredictor2")
            .setContentText("Overlay & tangkap layar aktif")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notif)
        }
    }

    @Suppress("DEPRECATION")
    private fun readDisplayInfo(): DisplayMetrics {
        val dm = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(dm)
        return dm
    }

    @Suppress("DEPRECATION")
    private fun currentRotation(): Int = windowManager.defaultDisplay.rotation

    private fun scaledEven(v: Int): Int {
        val s = (v * Config.CAPTURE_SCALE).toInt()
        return ((s / 2) * 2).coerceAtLeast(2)
    }

    private fun createReader(w: Int, h: Int, handler: Handler): ImageReader {
        val reader = ImageReader.newInstance(w, h, GfxPixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r -> onFrame(r) }, handler)
        return reader
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        stopCapture()
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, data)
            projection = mp

            // Android 14+ wajib mendaftarkan callback sebelum membuat VirtualDisplay
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post { setCaptureStatus("Capture: dihentikan sistem") }
                }
            }, mainHandler)

            val dm = readDisplayInfo()
            realW = dm.widthPixels
            realH = dm.heightPixels
            lastRotation = currentRotation()
            capW = scaledEven(realW)
            capH = scaledEven(realH)
            logCaptureCoordinates()

            val thread = HandlerThread("pp2-capture").also { it.start() }
            captureThread = thread
            val handler = Handler(thread.looper)
            captureHandler = handler

            synchronized(trackerLock) {
                targetGeneration++
                targetBusyToken = null
                targetBallTracker.reset()
            }
            targetScope?.cancel()
            targetScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

            lastFpsTime = System.currentTimeMillis()
            frameCount = 0

            val reader = createReader(capW, capH, handler)
            imageReader = reader

            virtualDisplay = mp.createVirtualDisplay(
                "pp2-capture", capW, capH, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, handler
            )

            val dispMgr = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            displayManager = dispMgr
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY) onDisplayMaybeChanged()
                }
            }
            displayListener = listener
            dispMgr.registerDisplayListener(listener, mainHandler)

            refreshStatus()
        } catch (e: Exception) {
            stopCapture()
            setCaptureStatus("Capture gagal: ${e.javaClass.simpleName}")
        }
    }

    private fun onDisplayMaybeChanged() {
        val vd = virtualDisplay ?: return
        val handler = captureHandler ?: return
        val dm = readDisplayInfo()
        val rot = currentRotation()
        val newW = scaledEven(dm.widthPixels)
        val newH = scaledEven(dm.heightPixels)

        val oldRealW = realW
        val oldRealH = realH
        realW = dm.widthPixels
        realH = dm.heightPixels

        val rotationChanged = rot != lastRotation
        val sizeChanged = newW != capW || newH != capH
        val realSizeChanged = realW != oldRealW || realH != oldRealH
        lastRotation = rot
        if (!rotationChanged && !sizeChanged) {
            overlayDirty = true
            return
        }

        if (sizeChanged) {
            val newReader = createReader(newW, newH, handler)
            val oldReader = imageReader
            try {
                vd.resize(newW, newH, dm.densityDpi)
                vd.surface = newReader.surface
            } catch (e: Exception) {
                newReader.close()
                setCaptureStatus("Capture gagal resize: ${e.javaClass.simpleName}")
                return
            }
            imageReader = newReader
            capW = newW
            capH = newH
            oldReader?.close()
        }

        if (sizeChanged || realSizeChanged) {
            logCaptureCoordinates()
        }

        tableRegion = null
        detectedCue = null
        detectedTargets = null
        detectedAim = null
        resetDetectionRequested = true
        overlayDirty = true
        refreshStatus()
    }

    private fun logCaptureCoordinates() {
        if (!Config.LOG_COORDINATES) return
        Log.d(
            COORD_LOG_TAG,
            "CAPTURE realW=$realW realH=$realH capW=$capW capH=$capH scale=${Config.CAPTURE_SCALE}"
        )
        Log.d(
            COORD_LOG_TAG,
            "MAPPING displayW=$realW displayH=$realH captureW=$capW captureH=$capH " +
                "overlayW=${if (::overlayCanvasView.isInitialized) overlayCanvasView.width else 0} " +
                "overlayH=${if (::overlayCanvasView.isInitialized) overlayCanvasView.height else 0} " +
                "overlayX=${if (::overlayCanvasView.isInitialized) overlayCanvasView.lastLoggedX else 0} " +
                "overlayY=${if (::overlayCanvasView.isInitialized) overlayCanvasView.lastLoggedY else 0}"
        )
    }

    private fun logPerf(
        tableNs: Long,
        cueNs: Long,
        targetNs: Long,
        stickNs: Long,
        geomNs: Long,
        targetCount: Int,
        stickVotes: Int
    ) {
        val tMs = tableNs / 1_000_000L
        val cMs = cueNs / 1_000_000L
        val tgMs = targetNs / 1_000_000L
        val sMs = stickNs / 1_000_000L
        val gMs = geomNs / 1_000_000L
        val heaviest = listOf("TargetBallDetector" to tgMs, "ShotGeometry" to gMs, "TableDetector" to tMs, "CueBallDetector" to cMs, "Stick/Aim" to sMs)
            .maxByOrNull { it.second }
        Log.d(
            Config.TAG_PERF,
            "Table=${tMs}ms Cue=${cMs}ms TargetBallDetector=${tgMs}ms Stick/Aim=${sMs}ms ShotGeometry=${gMs}ms | TERBERAT=${heaviest?.first}:${heaviest?.second}ms"
        )
        Log.d(
            Config.TAG_PERF,
            "TargetCount=$targetCount StickVotes=$stickVotes OverlayView=${lastOverlayDrawMs}ms"
        )
    }

    private fun logMiss(reason: String) {
        Log.d(Config.TAG_MISS, reason)
    }

    /** Dipanggil di thread capture untuk setiap frame. */
    private fun onFrame(reader: ImageReader) {
        try {
            val img = reader.acquireLatestImage() ?: return
            try {
                frameCount++
                val frameId = ++captureFrameId
                val now = System.currentTimeMillis()
                if (now - lastFpsTime >= 1000) {
                    lastFps = frameCount * 1000f / (now - lastFpsTime)
                    frameCount = 0
                    lastFpsTime = now
                    mainHandler.post { refreshStatus() }
                }

                if (resetDetectionRequested) {
                    resetDetectionRequested = false
                    pendingRegion = null
                    missCount = 0
                    lastDetectTime = 0L
                    cueMissCount = 0
                    lastCueTime = 0L
                    lastCueSeenTime = 0L
                    lastTargetTime = 0L
                    targetMissCount = 0
                    synchronized(trackerLock) {
                        targetGeneration++
                        targetBusyToken = null
                        targetBallTracker.reset()
                    }
                    detectedTargetsFrameId = -1L
                    detectedTargets = null
                    stickMissCount = 0
                }

                if (img.width != capW || img.height != capH) return

                if (saveFrameRequested) {
                    saveFrameRequested = false
                    val p0 = img.planes[0]
                    saveDebugFrame(p0.buffer, img.width, img.height, p0.rowStride, p0.pixelStride)
                }

                val interval = if (tableRegion == null) {
                    Config.TABLE_DETECT_SEARCH_INTERVAL_MS
                } else {
                    Config.TABLE_DETECT_LOCKED_INTERVAL_MS
                }
                val uptime = SystemClock.uptimeMillis()
                val tableDue = uptime - lastDetectTime >= interval
                val cueDue = tableRegion != null &&
                    uptime - lastCueTime >= Config.CUE_DETECT_INTERVAL_MS
                if (!tableDue && !cueDue) return

                val plane = img.planes[0]
                var tableNs = 0L
                var cueNs = 0L
                var stickNs = 0L
                var geomNs = 0L

                if (tableDue) {
                    lastDetectTime = uptime
                    val tStart = SystemClock.elapsedRealtimeNanos()
                    val region = TableDetector.detect(
                        plane.buffer, img.width, img.height, plane.rowStride, plane.pixelStride
                    )
                    handleDetection(region)
                    tableNs = SystemClock.elapsedRealtimeNanos() - tStart
                }

                val table = tableRegion
                if (cueDue && table != null) {
                    lastCueTime = uptime
                    val tl = (table.left * img.width).toInt()
                    val tt = (table.top * img.height).toInt()
                    val tr = (table.right * img.width).toInt()
                    val tb = (table.bottom * img.height).toInt()
                    val lastCue = detectedCue
                    var cue: CueBallState? = null
                    var cueFresh = false

                    val cStart = SystemClock.elapsedRealtimeNanos()
                    if (lastCue != null) {
                        val tracked = CueBallDetector.track(
                            plane.buffer, img.width, img.height,
                            plane.rowStride, plane.pixelStride,
                            lastCue, tl, tr, tt, tb
                        )
                        if (tracked.state != null) {
                            cue = tracked.state
                            cueFresh = tracked.isFresh
                            if (tracked.isFresh) {
                                lastCueSeenTime = uptime
                                autoPlayCueFreshAtMs = uptime
                            }
                        } else if (tracked.occupied &&
                            uptime - lastCueSeenTime < Config.CUE_HOLD_MS
                        ) {
                            cue = lastCue
                        }
                    }
                    if (cue == null) {
                        cue = CueBallDetector.acquire(
                            plane.buffer, img.width, img.height,
                            plane.rowStride, plane.pixelStride,
                            tl, tt, tr, tb
                        )
                        if (cue != null) {
                            cueFresh = true // acquire() selalu observasi langsung pada frame ini
                            lastCueSeenTime = uptime
                            autoPlayCueFreshAtMs = uptime
                        }
                    }
                    handleCue(cue)
                    // Auto Play dievaluasi setelah aim, planner, dan geometri frame ini selesai.
                    cueNs = SystemClock.elapsedRealtimeNanos() - cStart

                    if (cue != null) {
                        val sStart = SystemClock.elapsedRealtimeNanos()
                        val stick = StickDetector.detect(
                            plane.buffer, img.width, img.height,
                            plane.rowStride, plane.pixelStride,
                            cue.x * img.width,
                            cue.y * img.height,
                            (table.left * img.width).toInt(),
                            (table.top * img.height).toInt(),
                            (table.right * img.width).toInt(),
                            (table.bottom * img.height).toInt()
                        )
                        // Sudut stik meleset +-1,5 derajat; perhalus pakai garis putih panduan game.
                        val refined = AimRefiner.refineDetailed(
                            plane.buffer, img.width, img.height,
                            plane.rowStride, plane.pixelStride,
                            cue.x * img.width,
                            cue.y * img.height,
                            cue.radius * img.width,
                            stick?.aimAngleDeg
                        )
                        val refinedAngle = refined?.angleDeg
                        if (refined != null) {
                            gameLineLenNorm = refined.lengthPx / img.width
                            gameLineMs = SystemClock.uptimeMillis()
                        }
                        aimFromLine = refinedAngle != null
                        val finalStick: StickState? = if (refinedAngle != null) {
                            stick?.copy(aimAngleDeg = refinedAngle) ?: StickState(refinedAngle, 0)
                        } else {
                            stick
                        }
                        updateStickCueDiag(finalStick, cue.x * img.width, cue.y * img.height)
                        handleStick(finalStick, refinedAngle != null, cue.x * img.width, cue.y * img.height)
                        stickNs = SystemClock.elapsedRealtimeNanos() - sStart
                        if (!Config.USE_MOCK_DATA) {
                            updatePlanner(cue, detectedTargets, table.left, table.top, table.right, table.bottom)
                        }

                        // Submit setelah aim/planner frame ini diperbarui; worker membawa konteks sumbernya.
                        val targetInterval = if (OverlaySettings.houghDetector && lockedShot != null) {
                            TARGET_DETECT_INTERVAL_LOCKED_MS
                        } else {
                            TARGET_DETECT_INTERVAL_MS
                        }
                        val frameAim = detectedAim
                        if (uptime - lastTargetTime >= targetInterval && !isTargetWorkerBusy()) {
                            lastTargetTime = uptime
                            submitTargetDetection(
                                plane.buffer, img.width, img.height,
                                plane.rowStride, plane.pixelStride,
                                table, cue, frameAim, uptime, frameId
                            )
                        }

                        val aim = detectedAim
                        val targets = detectedTargets
                        if (!Config.USE_MOCK_DATA && aim != null && targets != null && targets.balls.isNotEmpty()) {
                            val gStart = SystemClock.elapsedRealtimeNanos()
                            val rw = realW
                            val rh = realH
                            if (rw > 0 && rh > 0) {
                                val bounds = ShotGeometry.TableBounds(
                                    left = table.left * rw,
                                    top = table.top * rh,
                                    right = table.right * rw,
                                    bottom = table.bottom * rh
                                )
                                val ballRadius = TargetBallDetector.BALL_TABLE_FRACTION * bounds.width
                                val midX = (bounds.left + bounds.right) * 0.5f
                                val pockets = listOf(
                                    ShotGeometry.Vec2(bounds.left, bounds.top),
                                    ShotGeometry.Vec2(midX, bounds.top),
                                    ShotGeometry.Vec2(bounds.right, bounds.top),
                                    ShotGeometry.Vec2(bounds.left, bounds.bottom),
                                    ShotGeometry.Vec2(midX, bounds.bottom),
                                    ShotGeometry.Vec2(bounds.right, bounds.bottom)
                                )
                                val cueBall = ShotGeometry.BallState(
                                    number = 0,
                                    position = ShotGeometry.Vec2(cue.x * rw, cue.y * rh)
                                )
                                val objBalls = targets.balls.map { b ->
                                    ShotGeometry.BallState(
                                        number = b.number,
                                        position = ShotGeometry.Vec2(b.position.x * rw, b.position.y * rh),
                                        isPocketed = b.isPocketed
                                    )
                                }
                                val angleRad = (aim.aimAngleDeg * PI / 180.0).toFloat()
                                val pred = ShotGeometry.calculateShot(
                                    cueBall = cueBall,
                                    objectBalls = objBalls,
                                    pockets = pockets,
                                    tableBounds = bounds,
                                    ballRadius = ballRadius,
                                    aimAngleRad = angleRad,
                                    cuePower = OverlaySettings.cuePower,
                                    // Ujung garis putih game = titik tabrakan pertama menurut game (wasit bola yang dikenai).
                                    gameLineLength = if (gameLineFresh()) gameLineLenNorm * rw else null
                                )
                                updateTargetStub(
                                    plane.buffer, img.width, img.height,
                                    plane.rowStride, plane.pixelStride,
                                    pred, targets, table
                                )
                                val geometryNow = SystemClock.uptimeMillis()
                                predTargetNumber = pred.targetBallNumber
                                // Aturan: bola pertama yang disentuh harus bola yang legal (kalau pola bola terbaca).
                                val legalNow = plannerLegal
                                val firstHit = pred.targetBallNumber
                                val ruleOk = legalNow.isNotEmpty() && firstHit != null && legalNow.contains(firstHit)
                                // Hanya tembakan LANGSUNG ke poket (tanpa pantulan bantalan) yang boleh jadi jalan pintas.
                                pocketValidSinceMs = if (pred.targetBallNumber != null && ruleOk &&
                                    pred.targetLine.size == 1 &&
                                    pred.targetPathStatus == ShotGeometry.TargetPathStatus.VALID_POCKET
                                ) {
                                    if (pocketValidSinceMs == 0L) SystemClock.uptimeMillis() else pocketValidSinceMs
                                } else {
                                    0L
                                }
                                val predictsPocket = pred.targetBallNumber != null &&
                                    ruleOk &&
                                    pred.targetLine.isNotEmpty() &&
                                    (!OverlaySettings.autoPlayPocketOnly ||
                                        pred.targetPathStatus == ShotGeometry.TargetPathStatus.VALID_POCKET)
                                autoPlayGeometryFreshAtMs = geometryNow
                                geomValidSinceMs = if (predictsPocket) {
                                    if (geomValidSinceMs == 0L) geometryNow else geomValidSinceMs
                                } else {
                                    0L
                                }
                                if (pred.targetBallNumber == null) {
                                    lastGeomNote = "tak kena bola"
                                    logMiss("TARGET_MISS")
                                } else if (!ruleOk) {
                                    lastGeomNote = "bola pertama salah (aturan)"
                                } else if (pred.targetLine.isEmpty()) {
                                    val maxEnergyDist = bounds.diagonal * 1.35f *
                                        (OverlaySettings.cuePower.coerceIn(0.05f, 1.0f).let { p ->
                                            p * p * 0.85f + p * 0.15f
                                        })
                                    val hitBall = objBalls.firstOrNull { it.number == pred.targetBallNumber }
                                    val hitDist = if (hitBall != null) {
                                        hypot(
                                            (hitBall.position.x - cueBall.position.x).toDouble(),
                                            (hitBall.position.y - cueBall.position.y).toDouble()
                                        ).toFloat()
                                    } else {
                                        Float.MAX_VALUE
                                    }
                                    if (maxEnergyDist <= hitDist) {
                                        lastGeomNote = "power kurang"
                                        logMiss("POWER_SHORT")
                                    } else {
                                        lastGeomNote = "tak ada lubang"
                                        logMiss("NO_POCKET")
                                    }
                                } else {
                                    lastGeomNote = "ok"
                                }
                            }
                            geomNs = SystemClock.elapsedRealtimeNanos() - gStart
                        } else if (!Config.USE_MOCK_DATA) {
                            geomValidSinceMs = 0L
                            autoPlayGeometryFreshAtMs = 0L
                            lastGeomNote = if (aim == null) "arah bidik tak terbaca" else "bola target tak terbaca"
                            if (aim == null) logMiss("STICK_MISS")
                            if (targets == null || targets.balls.isEmpty()) logMiss("TARGET_MISS")
                        }
                    } else {
                        handleTargets(null)
                        handleStick(null)
                        geomValidSinceMs = 0L
                        autoPlayGeometryFreshAtMs = 0L
                        lastGeomNote = "bola putih tak terbaca"
                        if (!Config.USE_MOCK_DATA) logMiss("CUE_MISS")
                    }
                }

                // Auto Play dipicu saat worker mengembalikan target untuk frame sumber yang sama.

                if (tableDue || cueDue) {
                    val tCount = detectedTargets?.balls?.size ?: 0
                    val sVotes = detectedAim?.votes ?: 0
                    logPerf(tableNs, cueNs, targetWorkNs, stickNs, geomNs, tCount, sVotes)
                }
            } finally {
                img.close()
            }
        } catch (_: Exception) {
            // Reader bisa sudah ditutup saat resize; abaikan
        }
    }

    /**
     * Salin frame lalu jalankan TargetBallDetector + tracker di thread worker.
     * Dipanggil dari thread capture hanya saat worker tidak sibuk.
     */
    private fun submitTargetDetection(
        src: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        table: TableRegion,
        cue: CueBallState,
        aim: StickState?,
        uptime: Long,
        frameId: Long
    ) {
        val scope = targetScope ?: return
        val session: Long
        val generation: Int
        val buffer: ByteBuffer
        val aimHint: Float? = aim?.aimAngleDeg

        // Pendaftaran token, salin buffer, dan generation dilakukan atomik.
        synchronized(trackerLock) {
            if (targetBusyToken != null) return
            generation = targetGeneration
            session = nextTargetToken++
            targetBusyToken = session

            val dup = src.duplicate()
            dup.rewind()
            val need = dup.limit()
            // Buffer unik per session: worker lama yang dibatalkan tidak berbagi memori
            // dengan worker baru meskipun generation berubah saat deteksi masih berjalan.
            val snap = ByteBuffer.allocate(need)
            targetSnapshot = snap
            snap.clear()
            snap.put(dup)
            snap.flip()
            buffer = snap
        }

        scope.launch {
            val t0 = SystemClock.elapsedRealtimeNanos()
            try {
                val raw = try {
                    if (OverlaySettings.houghDetector) {
                        TargetBallDetector.detectHough(buffer, width, height, rowStride, pixelStride, table, cue)
                    } else {
                        TargetBallDetector.detectHalfResolution(
                            buffer, width, height, rowStride, pixelStride, table, cue, aimHint
                        )
                    }
                } catch (_: Exception) {
                    null
                }

                val result = synchronized(trackerLock) {
                    // Validasi sebelum tracker.update(): worker usang tidak boleh menyentuh state tracker.
                    if (targetBusyToken != session || targetGeneration != generation) {
                        null
                    } else {
                        val tracked = targetBallTracker.update(raw, width, height, uptime)
                        if (tracked.balls.isNotEmpty()) tracked else null
                    }
                }
                val sessionStillCurrent = synchronized(trackerLock) {
                    targetBusyToken == session && targetGeneration == generation
                }
                if (sessionStillCurrent && result == null) {
                    detectedTargetsFrameId = frameId
                    captureHandler?.post {
                        if (targetGeneration == generation && detectedTargetsFrameId == frameId) {
                            handleTargets(null)
                            updatePlanner(cue, null, table.left, table.top, table.right, table.bottom)
                        }
                    }
                }
                if (result != null && aim == null && sessionStillCurrent) {
                    detectedTargetsFrameId = frameId
                    captureHandler?.post {
                        if (targetGeneration == generation && detectedTargetsFrameId == frameId) {
                            handleTargets(result)
                            updatePlanner(cue, result, table.left, table.top, table.right, table.bottom)
                        }
                    }
                }
                if (result != null && aim != null && sessionStillCurrent) {
                    val rw = realW
                    val rh = realH
                    if (rw > 0 && rh > 0) {
                        val bounds = ShotGeometry.TableBounds(
                            left = table.left * rw, top = table.top * rh,
                            right = table.right * rw, bottom = table.bottom * rh
                        )
                        val radius = TargetBallDetector.BALL_TABLE_FRACTION * bounds.width
                        val midX = (bounds.left + bounds.right) * 0.5f
                        val pockets = listOf(
                            ShotGeometry.Vec2(bounds.left, bounds.top),
                            ShotGeometry.Vec2(midX, bounds.top),
                            ShotGeometry.Vec2(bounds.right, bounds.top),
                            ShotGeometry.Vec2(bounds.left, bounds.bottom),
                            ShotGeometry.Vec2(midX, bounds.bottom),
                            ShotGeometry.Vec2(bounds.right, bounds.bottom)
                        )
                        val cueBall = ShotGeometry.BallState(0, ShotGeometry.Vec2(cue.x * rw, cue.y * rh))
                        val objectBalls = result.balls.map { ball ->
                            ShotGeometry.BallState(
                                number = ball.number,
                                position = ShotGeometry.Vec2(ball.position.x * rw, ball.position.y * rh),
                                isPocketed = ball.isPocketed
                            )
                        }
                        // Masukan SAMA dengan yang dipakai overlay saat menggambar (arah garis putih game
                        // dari bola target + panjang garis bidik game), supaya Auto Play memutuskan
                        // berdasarkan lintasan yang sama dengan yang dilihat pemain di layar.
                        val stubDirAp = stubDirForDraw()
                        val stubAtAp = ShotGeometry.Vec2(stubBallNormX * rw, stubBallNormY * rh)
                        val prediction = ShotGeometry.calculateShot(
                            cueBall = cueBall, objectBalls = objectBalls, pockets = pockets,
                            tableBounds = bounds, ballRadius = radius,
                            aimAngleRad = (aim.aimAngleDeg * PI / 180.0).toFloat(),
                            cuePower = OverlaySettings.cuePower,
                            targetDirOverride = stubDirAp,
                            targetDirOverrideAt = stubAtAp,
                            gameLineLength = if (gameLineFresh()) gameLineLenNorm * rw else null
                        )
                        val firstHit = prediction.targetBallNumber
                        val pocketOk = !OverlaySettings.autoPlayPocketOnly ||
                            prediction.targetPathStatus == ShotGeometry.TargetPathStatus.VALID_POCKET
                        detectedTargetsFrameId = frameId
                        captureHandler?.post {
                            if (targetGeneration != generation || detectedTargetsFrameId != frameId) return@post
                            handleTargets(result)
                            // Planner dan legal target dihitung ulang dari target hasil frame yang sama.
                            updatePlanner(cue, result, table.left, table.top, table.right, table.bottom)
                            val legalNow = plannerLegal
                            val legalHit = legalNow.isNotEmpty() && firstHit != null && legalNow.contains(firstHit)
                            if (legalHit && prediction.targetLine.isNotEmpty() && pocketOk) {
                                val directPocket = prediction.targetLine.size == 1 &&
                                    prediction.targetPathStatus == ShotGeometry.TargetPathStatus.VALID_POCKET
                                pocketValidSinceMs = if (directPocket) {
                                    if (pocketValidSinceMs == 0L) SystemClock.uptimeMillis() else pocketValidSinceMs
                                } else {
                                    0L
                                }
                                val snapshot = DecisionSnapshot(
                                    frameId = frameId, cue = cue, target = result, aim = aim,
                                    plan = lockedShot ?: plannerBest, geometry = prediction, capturedAtMs = uptime
                                )
                                autoPlayGeometryFreshAtMs = SystemClock.uptimeMillis()
                                geomValidSinceMs = if (geomValidSinceMs == 0L) autoPlayGeometryFreshAtMs else geomValidSinceMs
                                maybeExecuteAutoPlay(snapshot)
                            } else {
                                autoPlayGeometryFreshAtMs = 0L
                                geomValidSinceMs = 0L
                                if (legalNow.isEmpty()) apReport("legal target tidak diketahui; tembakan ditolak")
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Worker gagal; tidak mengubah state worker/tracker milik session lain.
            } finally {
                targetWorkNs = SystemClock.elapsedRealtimeNanos() - t0
                synchronized(trackerLock) {
                    if (targetBusyToken == session) targetBusyToken = null
                }
            }
        }
    }

    // ---- Simpan frame debug (mentah + anotasi) ke Galeri ----

    /** Dipanggil dari menu. Menunggu 1 detik supaya menu sempat menutup dan tidak ikut tertangkap. */
    private fun requestFrameSave() {
        if (virtualDisplay == null) {
            Toast.makeText(applicationContext, "Capture belum jalan", Toast.LENGTH_SHORT).show()
            return
        }
        mainHandler.postDelayed({ saveFrameRequested = true }, 1000L)
    }

    /** Dipanggil di thread capture. Frame mentah = persis yang dibaca detektor. */
    private fun saveDebugFrame(buf: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int) {
        try {
            val pixels = IntArray(width * height)
            var o = 0
            for (y in 0 until height) {
                var idx = y * rowStride
                for (x in 0 until width) {
                    val r = buf.get(idx).toInt() and 0xFF
                    val g = buf.get(idx + 1).toInt() and 0xFF
                    val b = buf.get(idx + 2).toInt() and 0xFF
                    pixels[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    idx += pixelStride
                }
            }
            val raw = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            val dbg = raw.copy(Bitmap.Config.ARGB_8888, true)

            // Pemindaian diagnostik: jalankan deteksi bola yang sama pada frame ini hanya untuk
            // digambar (kandidat ditolak + alasannya). Hasilnya tidak masuk ke pipeline deteksi.
            val scanTable = tableRegion
            val scanCue = detectedCue
            var debugScan: TargetBallDetector.DebugScan? = null
            var scanNote: String? = null
            if (scanTable == null) {
                scanNote = "scan bola: meja belum terkunci"
            } else if (scanCue == null) {
                scanNote = "scan bola: bola putih tak terbaca, deteksi bola tidak jalan"
            } else {
                try {
                    debugScan = TargetBallDetector.debugScan(
                        buf, width, height, rowStride, pixelStride, scanTable, scanCue,
                        detectedAim?.aimAngleDeg
                    )
                } catch (e: Exception) {
                    scanNote = "scan bola gagal: ${e.javaClass.simpleName}"
                }
            }
            var houghRes: TargetBallResult? = null
            if (scanTable != null && scanCue != null) {
                try {
                    houghRes = TargetBallDetector.detectHough(buf, width, height, rowStride, pixelStride, scanTable, scanCue)
                } catch (_: Exception) {
                    // abaikan; frame debug tetap disimpan tanpa lingkaran Hough
                }
            }
            drawDebugAnnotations(Canvas(dbg), width, height, debugScan, scanNote, houghRes)

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val okRaw = saveBitmapToGallery(raw, "pp2_${stamp}_raw.png")
            val okDbg = saveBitmapToGallery(dbg, "pp2_${stamp}_dbg.png")
            val msg = if (okRaw && okDbg) {
                "Frame tersimpan di Galeri (Pictures/PoolPredictor2)"
            } else {
                "Gagal menyimpan frame"
            }
            mainHandler.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
        } catch (e: Exception) {
            Log.w(Config.TAG_MISS, "SAVE_FRAME_FAIL ${e.javaClass.simpleName}")
            mainHandler.post {
                Toast.makeText(applicationContext, "Gagal menyimpan frame", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun drawDebugAnnotations(
        canvas: Canvas,
        width: Int,
        height: Int,
        scan: TargetBallDetector.DebugScan? = null,
        scanNote: String? = null,
        hough: TargetBallResult? = null
    ) {
        val tablePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.rgb(0, 229, 255)
        }
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.rgb(255, 235, 59)
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(255, 23, 68)
        }
        val cuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.rgb(0, 230, 118)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (height * 0.035f).coerceAtLeast(14f)
            setShadowLayer(3f, 1f, 1f, Color.BLACK)
        }

        val table = tableRegion
        if (table != null) {
            canvas.drawRect(
                table.left * width, table.top * height,
                table.right * width, table.bottom * height, tablePaint
            )
        }
        val cue = detectedCue
        if (cue != null) {
            canvas.drawCircle(cue.x * width, cue.y * height, cue.radius * width, cuePaint)
        }
        val targets = detectedTargets
        val count = targets?.balls?.size ?: 0
        if (targets != null) {
            val rPx = targets.ballRadius * width
            for (b in targets.balls) {
                val cx = b.position.x * width
                val cy = b.position.y * height
                canvas.drawCircle(cx, cy, rPx, ringPaint)
                canvas.drawCircle(cx, cy, 2.5f, dotPaint)
            }
        }
        // Hasil detektor Hough (magenta) untuk dibandingkan dengan detektor lama (kuning = tracker).
        if (hough != null) {
            val houghPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 3f
                color = Color.rgb(255, 64, 255)
            }
            val hr = hough.ballRadius * width
            for (b in hough.balls) {
                canvas.drawCircle(b.position.x * width, b.position.y * height, hr, houghPaint)
            }
        }
        val aim = detectedAim
        val aimText = if (aim != null) {
            "sudut %.1f".format(aim.aimAngleDeg) + " ($aimSource)"
        } else {
            "sudut: tidak terbaca"
        }
        val ms = targetWorkNs / 1_000_000L
        canvas.drawText(
            "bola=$count | $aimText | garis: $lastGeomNote | deteksi bola ${ms}ms | ${"%.0f".format(lastFps)} fps | ${width}x${height}",
            8f, textPaint.textSize + 4f, textPaint
        )

        // ---- Diagnostik deteksi bola (hanya gambar, tidak mengubah hasil deteksi) ----
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = (height * 0.03f).coerceAtLeast(12f)
            color = Color.WHITE
            setShadowLayer(3f, 1f, 1f, Color.BLACK)
        }
        val bottomLines = ArrayList<String>()
        bottomLines.add("merah=ditolak (alasan di label) abu=dilewati hijau=diterima scan kuning=tracker magenta=Hough")
        if (hough != null) bottomLines.add("hough: ${hough.balls.size} bola | ${TargetBallDetector.lastHoughSummary}")
        bottomLines.add(stickCueDiagText())
        bottomLines.add(dbgStubNote)
        if (scanNote != null) bottomLines.add(scanNote)
        if (scan != null) {
            val rejPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = Color.rgb(255, 82, 82)
            }
            val skipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.5f
                color = Color.rgb(158, 158, 158)
            }
            val okPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.rgb(105, 240, 174)
            }
            val r = scan.ballRadiusPx
            for (pt in scan.accepted) {
                canvas.drawCircle(pt.first, pt.second, 3.5f, okPaint)
            }
            var n = 0
            for (rj in scan.rejects) {
                val skipped = rj.reason == "lewat-dekat-ditolak"
                canvas.drawCircle(rj.x, rj.y, r, if (skipped) skipPaint else rejPaint)
                labelPaint.color = if (skipped) Color.LTGRAY else Color.rgb(255, 138, 128)
                val dy = if (n % 2 == 0) -r - 3f else r + labelPaint.textSize
                canvas.drawText(rj.label, rj.x + r * 0.6f, rj.y + dy, labelPaint)
                n++
            }
            labelPaint.color = Color.WHITE
            bottomLines.addAll(scan.summaryLines)
        }
        val lineH = labelPaint.textSize + 3f
        var ty = height - 8f - lineH * (bottomLines.size - 1)
        for (line in bottomLines) {
            canvas.drawText(line, 8f, ty, labelPaint)
            ty += lineH
        }
    }

    private fun saveBitmapToGallery(bmp: Bitmap, displayName: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PoolPredictor2")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                val out = contentResolver.openOutputStream(uri) ?: return false
                out.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                true
            } else {
                val dir = File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "PoolPredictor2")
                dir.mkdirs()
                FileOutputStream(File(dir, displayName)).use {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                true
            }
        } catch (e: Exception) {
            Log.w(Config.TAG_MISS, "SAVE_FRAME_FAIL ${e.javaClass.simpleName}")
            false
        }
    }

    private fun closeTo(a: TableRegion, b: TableRegion): Boolean {
        val tol = Config.TABLE_LOCK_TOLERANCE
        return kotlin.math.abs(a.left - b.left) <= tol &&
            kotlin.math.abs(a.top - b.top) <= tol &&
            kotlin.math.abs(a.right - b.right) <= tol &&
            kotlin.math.abs(a.bottom - b.bottom) <= tol
    }

    private fun handleDetection(region: TableRegion?) {
        if (region == null) {
            pendingRegion = null
            missCount++
            if (missCount >= Config.TABLE_MISS_LIMIT && tableRegion != null) {
                tableRegion = null
                overlayDirty = true
                mainHandler.post { refreshStatus() }
            }
            return
        }
        missCount = 0

        val current = tableRegion
        if (current != null && closeTo(current, region)) {
            pendingRegion = null
            return
        }

        val pending = pendingRegion
        if (pending != null && closeTo(pending, region)) {
            tableRegion = region
            pendingRegion = null
            overlayDirty = true
            mainHandler.post { refreshStatus() }
        } else {
            pendingRegion = region
        }
    }

    private fun handleCue(cue: CueBallState?) {
        if (cue != null) {
            cueMissCount = 0
            val prevCue = detectedCue
            val w = capW.coerceAtLeast(1)
            val h = capH.coerceAtLeast(1)
            val still = prevCue != null &&
                kotlin.math.hypot(
                    ((cue.x - prevCue.x) * w).toDouble(),
                    ((cue.y - prevCue.y) * h).toDouble()
                ) < cueDeadbandPx
            detectedCue = if (still && prevCue != null) prevCue else cue
            overlayDirty = true
            mainHandler.post { refreshStatus() }
        } else {
            cueMissCount++
            if (cueMissCount >= Config.CUE_MISS_LIMIT && detectedCue != null) {
                detectedCue = null
                overlayDirty = true
                mainHandler.post { refreshStatus() }
            }
        }
    }

    /**
     * Diagnostik stik vs bola putih. Garis bidik SELALU mulai dari tengah bola putih yang diterima;
     * fungsi ini hanya mengukur seberapa jauh sumbu stik meleset dari tengah bola putih itu.
     * Selisih > STICK_MISMATCH_PX dicatat sebagai "mismatch stik vs cue ball". Tidak mengubah deteksi.
     */
    private fun updateStickCueDiag(stick: StickState?, cueX: Float, cueY: Float) {
        if (stick == null || (stick.tipX == 0f && stick.tipY == 0f)) {
            dbgStickDistPx = Float.NaN
            dbgStickOffsetPx = Float.NaN
            return
        }
        val rad = Math.toRadians(stick.aimAngleDeg.toDouble())
        val dirX = cos(rad).toFloat()
        val dirY = sin(rad).toFloat()
        val vx = cueX - stick.tipX
        val vy = cueY - stick.tipY
        val dist = hypot(vx, vy)
        val offset = kotlin.math.abs(vx * dirY - vy * dirX)
        dbgStickDistPx = dist
        dbgStickOffsetPx = offset

        val now = SystemClock.uptimeMillis()
        if (now - lastAimLogMs >= 1000L) {
            lastAimLogMs = now
            val mismatch = offset > STICK_MISMATCH_PX
            Log.d(
                AIM_LOG_TAG,
                "jarak stik ke cue ball=${"%.0f".format(dist)}px offset-sumbu=${"%.1f".format(offset)}px " +
                    "voteMin=${TargetBallDetector.lastVoteMin} (frac=${"%.2f".format(TargetBallDetector.lastVoteMinFraction)})" +
                    (if (mismatch) " | mismatch stik vs cue ball (selisih ${"%.1f".format(offset)}px > ${STICK_MISMATCH_PX.toInt()}px)" else "")
            )
        }
    }

    /**
     * Baca garis putih pendek bawaan game dari bola target yang kena sinar bidik, lalu simpan sudutnya.
     * Arah perkiraan = arah garis target hasil hitungan ghost (jendela cari +-30 derajat).
     * Tidak yakin / tidak terbaca -> hasil lama dipertahankan sebentar (STUB_MAX_AGE_MS), lalu kembali
     * ke hitungan ghost. Tidak mengubah apa pun selain menyimpan sudut.
     */
    private fun updateTargetStub(
        buf: ByteBuffer,
        w: Int,
        h: Int,
        rowStride: Int,
        pixelStride: Int,
        pred: ShotGeometry.ShotPredictionResult,
        targets: TargetBallResult,
        table: TableRegion
    ) {
        val num = pred.targetBallNumber
        val seg = pred.targetLine.firstOrNull()
        val ball = if (num != null) targets.balls.firstOrNull { it.number == num } else null
        if (num == null || seg == null || ball == null) {
            stubAngleDeg = Float.NaN
            dbgStubNote = "garis game: tak ada bola target"
            return
        }
        val computedDeg = Math.toDegrees(
            kotlin.math.atan2(
                (seg.end.y - seg.start.y).toDouble(),
                (seg.end.x - seg.start.x).toDouble()
            )
        ).toFloat()
        val ballR = TargetBallDetector.BALL_TABLE_FRACTION * (table.right - table.left) * w
        val stub = TargetStubDetector.detect(
            buf, w, h, rowStride, pixelStride,
            ball.position.x * w, ball.position.y * h, ballR, computedDeg
        )
        val now = SystemClock.uptimeMillis()
        val aimNow = detectedAim?.aimAngleDeg ?: Float.NaN
        var keySame = false
        if (stubAngleDeg.isFinite() && !stubKeyAimDeg.isNaN() && !aimNow.isNaN()) {
            var da = aimNow - stubKeyAimDeg
            while (da > 180f) da -= 360f
            while (da < -180f) da += 360f
            val keyAimTol = if (aimSource == "garis") STUB_KEY_AIM_LINE_DEG else STUB_KEY_AIM_DEG
            keySame = kotlin.math.abs(da) < keyAimTol &&
                kotlin.math.abs(ball.position.x - stubBallNormX) < STUB_KEY_BALL_NORM &&
                kotlin.math.abs(ball.position.y - stubBallNormY) < STUB_KEY_BALL_NORM
        }
        if (stub != null) {
            var angleNow = stub.angleDeg
            if (keySame) {
                var dd = stub.angleDeg - stubAngleDeg
                while (dd > 180f) dd -= 360f
                while (dd < -180f) dd += 360f
                // Aim dan bola sama: selisih kecil = derau pembacaan, pertahankan hasil lama.
                if (kotlin.math.abs(dd) < STUB_DEADBAND_DEG) angleNow = stubAngleDeg
            }
            stubAngleDeg = angleNow
            stubKeyAimDeg = aimNow
            stubBallNormX = ball.position.x
            stubBallNormY = ball.position.y
            stubUpdatedMs = now
            stubDetectedMs = now
            var diff = stub.angleDeg - computedDeg
            while (diff > 180f) diff -= 360f
            while (diff < -180f) diff += 360f
            dbgStubNote = "garis game: ${"%.1f".format(stub.angleDeg)} derajat dipakai " +
                "(hitungan ${"%.1f".format(computedDeg)}, selisih ${"%.1f".format(diff)}) " +
                "panjang=${"%.0f".format(stub.lengthPx)}px rms=${"%.2f".format(stub.rmsPx)}"
            if (now - lastStubLogMs >= 1000L) {
                lastStubLogMs = now
                Log.d(AIM_LOG_TAG, dbgStubNote)
            }
        } else if (keySame) {
            // Aim dan bola tidak berubah: garis game juga tidak berubah. Pertahankan hasil terakhir.
            stubUpdatedMs = now
            dbgStubNote = "garis game: tak terbaca frame ini, dikunci (aim dan bola sama) " +
                "(${"%.1f".format(stubAngleDeg)}) terakhir terbaca ${now - stubDetectedMs}ms lalu"
        } else {
            val fresh = now - stubUpdatedMs <= STUB_MAX_AGE_MS && stubAngleDeg.isFinite()
            if (!fresh) stubAngleDeg = Float.NaN
            dbgStubNote = if (fresh) {
                "garis game: tak terbaca frame ini, pakai hasil terakhir (${"%.1f".format(stubAngleDeg)})"
            } else {
                "garis game: tak terbaca, pakai hitungan ghost (${"%.1f".format(computedDeg)})"
            }
        }
    }

    /** Vektor arah dari garis putih game untuk gambar; null kalau hasilnya tidak ada / sudah basi. */
    private fun stubDirForDraw(): ShotGeometry.Vec2? {
        val deg = stubAngleDeg
        if (!deg.isFinite()) return null
        if (SystemClock.uptimeMillis() - stubUpdatedMs > STUB_MAX_AGE_MS) return null
        val rad = Math.toRadians(deg.toDouble())
        return ShotGeometry.Vec2(cos(rad).toFloat(), sin(rad).toFloat())
    }

    /** Teks diagnostik stik vs bola putih + voteMin yang dipakai, untuk baris bawah frame debug. */
    private fun stickCueDiagText(): String {
        val vm = "voteMin dipakai=${TargetBallDetector.lastVoteMin} (frac=${"%.2f".format(TargetBallDetector.lastVoteMinFraction)})"
        val dist = dbgStickDistPx
        val off = dbgStickOffsetPx
        if (dist.isNaN() || off.isNaN()) {
            return "stik: ujung tak tersedia (tak ada stik / sudut dari garis game) | $vm"
        }
        val mm = if (off > STICK_MISMATCH_PX) " | MISMATCH stik vs cue ball" else ""
        return "jarak stik ke cue ball=${"%.0f".format(dist)}px offset-sumbu=${"%.1f".format(off)}px$mm | $vm"
    }

    private fun handleTargets(result: TargetBallResult?) {
        if (result != null && result.balls.isNotEmpty()) {
            targetMissCount = 0
            detectedTargets = result
            if (result.observations.any { it.observedThisFrame }) {
                autoPlayTargetFreshAtMs = SystemClock.uptimeMillis()
            }
            overlayDirty = true
        } else {
            targetMissCount++
            if (targetMissCount >= Config.TARGET_MISS_LIMIT && detectedTargets != null) {
                detectedTargets = null
                autoPlayTargetFreshAtMs = 0L
                geomValidSinceMs = 0L
                autoPlayGeometryFreshAtMs = 0L
                overlayDirty = true
            }
        }
    }

    private fun handleStick(
        stick: StickState?,
        fromLine: Boolean = false,
        cueX: Float = Float.NaN,
        cueY: Float = Float.NaN
    ) {
        if (stick != null) {
            stickMissCount = 0
            val now = SystemClock.uptimeMillis()
            lastStickOkMs = now
            if (fromLine) lastLineMs = now
            val prev = detectedAim
            val measured = stick.aimAngleDeg
            pushRawAim(measured, fromLine, now)
            // Bola putih pindah (giliran baru / bola digeser): lepas kunci sudut.
            if (!lockCueX.isNaN() && !cueX.isNaN() &&
                kotlin.math.hypot(cueX - lockCueX, cueY - lockCueY) > aimLockCueMovePx
            ) {
                lastLineAngle = Float.NaN
                aimSmoother.reset()
            }
            if (fromLine) {
                lastLineAngle = measured
                lockCueX = cueX
                lockCueY = cueY
            }
            val lockDelta: Float = if (lastLineAngle.isNaN()) Float.MAX_VALUE else {
                var d = measured - lastLineAngle
                while (d > 180f) d -= 360f
                while (d < -180f) d += 360f
                kotlin.math.abs(d)
            }
            var source = if (fromLine) "garis" else "stik"
            val rawAngle: Float = if (fromLine || prev == null) {
                // Garis putih game adalah sumber kebenaran: dipakai apa adanya (tanpa deadband/rata-rata).
                measured
            } else {
                var delta = measured - prev.aimAngleDeg
                while (delta > 180f) delta -= 360f
                while (delta < -180f) delta += 360f
                val absDelta = kotlin.math.abs(delta)
                val lineIsFresh = now - lastLineMs < aimLineHoldMs
                when {
                    // Garis putih tidak terbaca (biasanya tertutup overlay karena sudah pas) tapi sudut stik masih
                    // searah dengan sudut garis terakhir: kunci sudut garis, jangan bergeser ke sudut stik.
                    !fromLine && lockDelta < aimStickOnlyIgnoreDeg -> {
                        source = "garis-kunci"
                        lastLineAngle
                    }
                    // Hanya stik (kurang akurat) padahal garis putih baru saja terbaca: abaikan selisih kecil
                    !fromLine && lineIsFresh && absDelta < aimStickOnlyIgnoreDeg -> prev.aimAngleDeg
                    // Tidak ada gerakan berarti: kunci sudut supaya garis tidak bergoyang
                    absDelta < (if (fromLine) aimDeadbandLineDeg else aimDeadbandStickDeg) -> prev.aimAngleDeg
                    // Garis putih akurat: langsung ikuti
                    fromLine -> measured
                    absDelta < 15f -> {
                        var a = prev.aimAngleDeg + OverlaySettings.aimSpeed * delta
                        while (a > 180f) a -= 360f
                        while (a <= -180f) a += 360f
                        a
                    }
                    else -> measured
                }
            }
            // Perhalus: rata-rata beberapa frame terakhir + deadzone, supaya getaran kecil tidak
            // dikalikan panjang garis pantul.
            val angle = if (fromLine) {
                // Selaraskan smoother ke sudut garis supaya cadangan (stik) mulai dari nilai yang sama.
                aimSmoother.reset()
                aimSmoother.push(measured)
            } else {
                aimSmoother.push(rawAngle)
            }
            aimSource = source
            detectedAim = StickState(angle, stick.votes)
            autoPlayAimFreshAtMs = now
            overlayDirty = true
            mainHandler.post { refreshStatus() }
        } else {
            stickMissCount++
            val heldLongEnough = SystemClock.uptimeMillis() - lastStickOkMs > stickHoldMs
            if (stickMissCount >= Config.STICK_MISS_LIMIT && heldLongEnough && detectedAim != null) {
                lastLineAngle = Float.NaN
                aimSmoother.reset()
                detectedAim = null
                autoPlayAimFreshAtMs = 0L
                geomValidSinceMs = 0L
                autoPlayGeometryFreshAtMs = 0L
                overlayDirty = true
                mainHandler.post { refreshStatus() }
            }
        }
    }

    private fun stopCapture() {
        displayListener?.let { displayManager?.unregisterDisplayListener(it) }
        displayListener = null
        displayManager = null
        virtualDisplay?.release(); virtualDisplay = null
        imageReader?.close(); imageReader = null
        projection?.stop(); projection = null
        captureThread?.quitSafely(); captureThread = null
        captureHandler = null
        targetScope?.cancel(); targetScope = null
        targetSnapshot = null
        synchronized(trackerLock) {
            targetGeneration++
            targetBusyToken = null
            targetBallTracker.reset()
        }
        detectedTargetsFrameId = -1L
        tableRegion = null
        detectedCue = null
        detectedTargets = null
        detectedAim = null
        autoPlayCueFreshAtMs = 0L
        autoPlayTargetFreshAtMs = 0L
        autoPlayAimFreshAtMs = 0L
        autoPlayGeometryFreshAtMs = 0L
        geomValidSinceMs = 0L
    }

    private fun setCaptureStatus(text: String) {
        menu?.setCaptureMessage(text)
    }

    private fun refreshStatus() {
        val capturing = virtualDisplay != null
        val table = tableRegion
        val cue = detectedCue
        val aim = detectedAim

        val fpsText = if (capturing) "%.0f".format(lastFps) else "-"
        val tableText = when {
            !capturing -> "-"
            table == null -> "mencari..."
            else -> {
                val w = ((table.right - table.left) * realW).toInt()
                val h = ((table.bottom - table.top) * realH).toInt()
                "✓ ${w}x${h}"
            }
        }
        val cueText = when {
            !capturing || table == null -> "-"
            cue == null -> "mencari..."
            else -> "✓ (${(cue.x * realW).toInt()}, ${(cue.y * realH).toInt()})"
        }
        val angleText = when {
            capturing && cue != null && aim != null ->
                "%.1f° (%s)".format(aim.aimAngleDeg, aimSource)
            capturing && cue != null -> "stik?"
            else -> "-"
        }

        menu?.updateStatus(
            MenuStatus(
                fpsText = fpsText,
                tableText = tableText,
                cueText = cueText,
                angleText = angleText,
                tableOk = capturing && table != null,
                cueOk = capturing && table != null && cue != null
            )
        )
        if (capturing) {
            menu?.setCaptureMessage("Capture: ${capW}x${capH} | rot ${lastRotation * 90}° | Mode: Offline")
        }
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacks(renderLoop)
        stopCapture()
        if (::overlayCanvasView.isInitialized) {
            try { windowManager.removeView(overlayCanvasView) } catch (_: Exception) {}
        }
        menu?.destroy()
        menu = null
        autoPlayBubble?.destroy()
        autoPlayBubble = null
        isAutoPlayEnabled = false
        GestureExecutor.cancelFromApp()
        autoPlayShotDispatched.set(false)
        if (::themePrefs.isInitialized) {
            themePrefs.unregisterOnSharedPreferenceChangeListener(themePrefsListener)
        }
        super.onDestroy()
    }

    private fun getOverlayLayoutType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun setupTrajectoryOverlay() {
        overlayCanvasView = TrajectoryOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            getOverlayLayoutType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = 0.8f
        }
        windowManager.addView(overlayCanvasView, params)
    }

    private fun setAutoPlayEnabled(enabled: Boolean) {
        isAutoPlayEnabled = enabled
        if (enabled) {
            autoPlayShotDispatched.set(false)
            autoPlayLastAim = Float.NaN
            aimController.startNewAim()
            aimPending = null
            aimIdleSinceMs = 0L
            lockedShot = null
        } else {
            aimPending = null
            GestureExecutor.cancelFromApp()
        }
        autoPlayBubble?.setPlaying(enabled)
        if (enabled) {
            menu?.setMenuVisible(false)
            if (autoPlayBubble == null) {
                autoPlayBubble = AutoPlayBubbleView(
                    context = this,
                    windowManager = windowManager,
                    layoutType = getOverlayLayoutType(),
                    onPlayPause = { playing -> setAutoPlayEnabled(playing) },
                    onStop = { stopAutoPlayAndRestoreMenu() },
                    onTest = { runAutoPlayTest() }
                ).also { it.show() }
            }
        } else {
            // Pause: bubble tetap tampil; hanya status Auto Play yang dimatikan.
            menu?.setMenuVisible(false)
        }
    }

    private fun stopAutoPlayAndRestoreMenu() {
        isAutoPlayEnabled = false
        GestureExecutor.cancelFromApp()
        autoPlayShotDispatched.set(false)
        autoPlayBubble?.destroy()
        autoPlayBubble = null
        menu?.setMenuVisible(true)
    }

    private fun angleDeltaDeg(a: Float, b: Float): Float {
        var d = a - b
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        return kotlin.math.abs(d)
    }

    /**
     * Hitung rencana tembakan terbaik (Best Shot Solver) + himpunan bola legal menurut aturan.
     * Dipanggil dari thread capture setiap frame yang ada bola putih dan meja.
     */
    private fun updatePlanner(
        cue: CueBallState,
        targets: TargetBallResult?,
        tableLeft: Float,
        tableTop: Float,
        tableRight: Float,
        tableBottom: Float
    ) {
        TargetBallDetector.relaxEverywhere = OverlaySettings.relaxBallDetection
        val rw = realW
        val rh = realH
        if (targets == null || targets.balls.isEmpty() || rw <= 0 || rh <= 0) {
            // Target hilang (tracker sudah menahan beberapa saat): keputusan lama tidak boleh dipakai lagi.
            if (lockedShot != null) Log.i(TAG_AP, "keputusan terkunci dilepas: bola target hilang")
            lockedShot = null
            lockedMissingSinceMs = 0L
            plannerBest = null
            plannerStableSinceMs = 0L
            plannerLegal = emptySet()
            plannerNote = "bola target belum terbaca"
            return
        }
        val bounds = ShotGeometry.TableBounds(tableLeft * rw, tableTop * rh, tableRight * rw, tableBottom * rh)
        val ballRadius = TargetBallDetector.BALL_TABLE_FRACTION * bounds.width
        val midX = (bounds.left + bounds.right) * 0.5f
        val pockets = listOf(
            ShotGeometry.Vec2(bounds.left, bounds.top),
            ShotGeometry.Vec2(midX, bounds.top),
            ShotGeometry.Vec2(bounds.right, bounds.top),
            ShotGeometry.Vec2(bounds.left, bounds.bottom),
            ShotGeometry.Vec2(midX, bounds.bottom),
            ShotGeometry.Vec2(bounds.right, bounds.bottom)
        )
        val balls = targets.balls.map { b ->
            ShotGeometry.BallState(b.number, ShotGeometry.Vec2(b.position.x * rw, b.position.y * rh), b.isPocketed)
        }
        val group = ShotPlanner.Group.values()[OverlaySettings.playerGroup.coerceIn(0, 2)]
        val legalRaw = ShotPlanner.legalTargets(balls, targets.appearances, group)
        // Bola 8 baru dianggap legal kalau "kelompok habis" itu bertahan beberapa saat (bola yang
        // tertutup/misdeteksi bisa membuat kelompok tampak habis sesaat).
        val onlyEight = legalRaw.isNotEmpty() &&
            legalRaw.all { targets.appearances[it]?.color == TargetBallColor.BLACK }
        val nowLegal = SystemClock.uptimeMillis()
        if (onlyEight) {
            if (eightOnlySinceMs == 0L) eightOnlySinceMs = nowLegal
        } else {
            eightOnlySinceMs = 0L
        }
        val eightWait = onlyEight && nowLegal - eightOnlySinceMs < EIGHT_CONFIRM_MS
        val legal = if (eightWait) emptySet() else legalRaw
        plannerLegal = legal

        if (!OverlaySettings.bestShot && !OverlaySettings.autoAim) {
            plannerBest = null
            plannerStableSinceMs = 0L
            return
        }

        val plans = ShotPlanner.plan(ShotGeometry.Vec2(cue.x * rw, cue.y * rh), balls, legal, pockets, bounds, ballRadius)
        val now = SystemClock.uptimeMillis()
        val tolPx = ballRadius * 1.5f

        // 1) Sudah ada keputusan terkunci: pertahankan selama meja belum berubah (bola putih, bola target, poket
        //    yang sama). ID bola dari tracker bisa berganti antar-frame, jadi dicocokkan lewat posisi.
        val locked = lockedShot
        if (locked != null) {
            val still = plans.firstOrNull {
                it.pocketIndex == locked.pocketIndex &&
                    hypot((it.target.x - locked.target.x).toDouble(), (it.target.y - locked.target.y).toDouble()) < tolPx &&
                    hypot((it.cue.x - locked.cue.x).toDouble(), (it.cue.y - locked.cue.y).toDouble()) < tolPx
            }
            if (still != null) {
                lockedMissingSinceMs = 0L
                plannerBest = locked
                plannerUpdatedMs = now
                plannerNote = "terkunci: bola ${locked.targetNumber} ke poket ${locked.pocketIndex}, potongan ${locked.cutDeg.toInt()} derajat"
                return
            }
            if (lockedMissingSinceMs == 0L) lockedMissingSinceMs = now
            if (now - lockedMissingSinceMs < LOCK_LOSS_MS) return   // hilang sebentar (deteksi berkedip): tahan dulu
            Log.i(TAG_AP, "keputusan terkunci dilepas: meja berubah")
            lockedShot = null
            lockedMissingSinceMs = 0L
            plannerBest = null
            plannerStableSinceMs = 0L
        }

        // 2) Belum terkunci: pilih calon terbaik (dengan histeresis); kunci setelah stabil.
        val top = plans.firstOrNull()
        if (top == null) {
            plannerBest = null
            plannerStableSinceMs = 0L
            plannerNote = when {
                eightWait -> "menunggu konfirmasi bola 8 (hanya bola 8 yang terbaca legal)"
                legal.isEmpty() -> "tak ada bola legal terbaca (pola solid/stripe?)"
                else -> "tak ada tembakan bersih ke poket"
            }
            return
        }
        val prev = plannerBest
        val keep = if (prev != null) {
            plans.firstOrNull {
                it.pocketIndex == prev.pocketIndex &&
                    hypot((it.target.x - prev.target.x).toDouble(), (it.target.y - prev.target.y).toDouble()) < tolPx
            }
        } else {
            null
        }
        val chosen = if (keep != null && keep.score >= top.score - 8f) keep else top
        val samePlan = prev != null && prev.pocketIndex == chosen.pocketIndex &&
            hypot((prev.target.x - chosen.target.x).toDouble(), (prev.target.y - chosen.target.y).toDouble()) < tolPx
        val angleDrift = kotlin.math.abs(wrapDeg(chosen.aimAngleDeg - plannerStableAngleDeg))
        if (!samePlan || angleDrift > PLAN_ANGLE_DRIFT_DEG) {
            plannerStableSinceMs = now
            plannerStableAngleDeg = chosen.aimAngleDeg
        }
        plannerBest = chosen
        plannerUpdatedMs = now
        plannerNote = "bola ${chosen.targetNumber} ke poket ${chosen.pocketIndex}, potongan ${chosen.cutDeg.toInt()} derajat"
        if (now - plannerStableSinceMs >= AUTO_AIM_PLAN_STABLE_MS) {
            lockedShot = chosen
            aimController.startNewAim()
            Log.i(TAG_AP, "keputusan dikunci: $plannerNote aim=${"%.1f".format(chosen.aimAngleDeg)} power~${(ShotPlanner.powerFor(chosen, OverlaySettings.powerScale) * 100).toInt()}% jarak bola putih=${chosen.cueToGhost.toInt()}px bola target=${chosen.targetToPocket.toInt()}px")
        }
    }

    private fun pushRawAim(angle: Float, fromLine: Boolean, now: Long) {
        rawAimAngle[rawAimHead] = angle
        rawAimTime[rawAimHead] = now
        rawAimLine[rawAimHead] = fromLine
        rawAimHead = (rawAimHead + 1) % RAW_AIM_BUF
        if (rawAimCount < RAW_AIM_BUF) rawAimCount++
    }

    /**
     * Median melingkar bacaan sudut mentah sejak [sinceMs]. null kalau sampel kurang dari [minSamples].
     * Pair.second = true kalau sebagian besar sampel berasal dari garis putih (lebih akurat dari stik).
     */
    private fun rawAimMedianSince(sinceMs: Long, minSamples: Int = 3): Pair<Float, Boolean>? {
        val vals = ArrayList<Float>()
        var fromLine = 0
        for (i in 0 until rawAimCount) {
            if (rawAimTime[i] >= sinceMs) {
                vals.add(rawAimAngle[i])
                if (rawAimLine[i]) fromLine++
            }
        }
        if (vals.size < minSamples) return null
        val ref = vals[0]
        val offsets = vals.map { wrapDeg(it - ref) }.sorted()
        val mid = offsets.size / 2
        val med = if (offsets.size % 2 == 1) offsets[mid] else (offsets[mid - 1] + offsets[mid]) * 0.5f
        return Pair(wrapDeg(ref + med), fromLine * 2 >= vals.size)
    }

    /** True kalau garis putih game dibaca di frame-frame terakhir dan sudut yang dipakai memang dari garis itu. */
    private fun gameLineFresh(): Boolean =
        aimSource == "garis" && SystemClock.uptimeMillis() - gameLineMs <= GAME_LINE_FRESH_MS

    private fun wrapDeg(d: Float): Float {
        var x = d
        while (x > 180f) x -= 360f
        while (x < -180f) x += 360f
        return x
    }

    /** Rencana satu swipe pemutar bidikan: titik awal, arah singgung (satuan), jarak ke bola putih, dan jangkauan. */
    private class AimSwipePlan(
        val sx: Float, val sy: Float, val tx: Float, val ty: Float,
        val radius: Float, val reach: Float
    )

    /**
     * Swipe pemutar bidikan dibuat SINGGUNG pada jarak tertentu dari bola putih (bidikan berputar mengikuti jari
     * yang melingkari bola putih). Zona KASAR memakai jarak dekat (satu swipe pendek = putaran besar), zona HALUS
     * jarak jauh (putaran per px kecil). Titik awal dipilih di arah yang paling lega dari bola lain, dengan seluruh
     * jalur swipe (kedua arah) tetap di dalam meja.
     */
    private fun planAimSwipe(screenW: Int, screenH: Int, zone: AimController.Zone): AimSwipePlan? {
        val table = tableRegion ?: return null
        val cue = detectedCue ?: return null
        val cx = cue.x * screenW
        val cy = cue.y * screenH
        val tl = table.left * screenW
        val tt = table.top * screenH
        val tr = table.right * screenW
        val tb = table.bottom * screenH
        val tableW = tr - tl
        val margin = tableW * 0.03f
        val reach = if (zone == AimController.Zone.COARSE) AIM_SWIPE_REACH_COARSE_PX else AIM_SWIPE_REACH_FINE_PX
        val frac = if (zone == AimController.Zone.COARSE) AIM_SWIPE_RADIUS_COARSE_FRAC else AIM_SWIPE_RADIUS_FINE_FRAC
        val balls = detectedTargets?.balls.orEmpty()
        for (radiusScale in floatArrayOf(1f, 0.7f, 0.5f)) {
            val r = (tableW * frac * radiusScale).coerceAtLeast(90f)
            var best: AimSwipePlan? = null
            var bestD = -1f
            for (k in 0 until 16) {
                val phi = Math.toRadians(k * 22.5)
                val ux = kotlin.math.cos(phi).toFloat()
                val uy = kotlin.math.sin(phi).toFloat()
                val sx = cx + ux * r
                val sy = cy + uy * r
                val tx = -uy
                val ty = ux
                var inside = true
                for (sgn in floatArrayOf(-1f, 0f, 1f)) {
                    val px = sx + tx * reach * sgn
                    val py = sy + ty * reach * sgn
                    if (px < tl + margin || px > tr - margin || py < tt + margin || py > tb - margin) inside = false
                }
                if (!inside) continue
                var minD = Float.MAX_VALUE
                for (b in balls) {
                    minD = kotlin.math.min(minD, hypot((sx - b.position.x * screenW).toDouble(), (sy - b.position.y * screenH).toDouble()).toFloat())
                }
                if (minD > bestD) {
                    bestD = minD
                    best = AimSwipePlan(sx, sy, tx, ty, r, reach)
                }
            }
            if (best != null) return best
        }
        return null
    }

    /** Satu langkah Auto Aim: swipe singgung di meja untuk mengurangi error sudut menuju rencana. */
    private fun stepAim(aim: Float, err: Float, screenW: Int, screenH: Int) {
        if (aimController.gaveUp) {
            apReport("auto aim menyerah", "swipe tidak mengubah sudut; matikan Auto Aim atau putar bidikan manual")
            return
        }
        // Error besar: zona kasar (jari dekat bola putih). Error kecil: zona halus (jari jauh).
        val zone = if (kotlin.math.abs(err) > AUTO_AIM_COARSE_ABOVE_DEG) AimController.Zone.COARSE else AimController.Zone.FINE
        val swipe = planAimSwipe(screenW, screenH, zone)
        if (swipe == null) {
            apReport("auto aim: tak ada titik swipe aman di meja", "bola putih terlalu dekat tepi?")
            return
        }
        val move = aimController.nextMove(err, swipe.radius, zone)
        if (move == null) {
            apReport("auto aim tak konvergen", "sisa error ${"%.1f".format(err)} derajat setelah ${aimController.attemptsUsed}x")
            return
        }
        val px = move.px.coerceIn(-swipe.reach, swipe.reach)
        val ex = swipe.sx + swipe.tx * px
        val ey = swipe.sy + swipe.ty * px
        val duration = if (zone == AimController.Zone.COARSE) 220L else 300L
        if (GestureExecutor.swipeFromApp(swipe.sx, swipe.sy, ex, ey, duration)) {
            aimPending = AimController.Move(px, swipe.radius, zone)
            aimBeforeDeg = aim
            aimIdleSinceMs = 0L
            val gainTxt = if (aimController.gain.isNaN()) "belajar" else "gain ${aimController.gain.toInt()}"
            val zoneTxt = if (zone == AimController.Zone.COARSE) "kasar" else "halus"
            apReport(
                "menggeser bidikan ($zoneTxt)",
                "error ${"%.1f".format(err)} derajat, ${px.toInt()}px pada jarak ${swipe.radius.toInt()}px, $gainTxt, percobaan ${aimController.attemptsUsed}"
            )
        } else {
            aimController.refundAttempt()   // swipe ditolak sistem: jangan habiskan jatah percobaan
            apReport("swipe bidikan DITOLAK sistem", "lihat Logcat tag GestureExecutor")
        }
    }

    /** Catat alasan Auto Play tertahan: tampil di layar dan di Logcat (tag "AutoPlay"), tanpa spam. */
    private fun apReport(key: String, detail: String = "") {
        autoPlayStatus = if (detail.isEmpty()) key else "$key ($detail)"
        val now = SystemClock.uptimeMillis()
        if (key != autoPlayLastLogKey || now - autoPlayLastLogMs > 1500L) {
            autoPlayLastLogKey = key
            autoPlayLastLogMs = now
            Log.i(TAG_AP, "tertahan: $autoPlayStatus")
        }
    }

    /**
     * Tembak dengan menarik stik di bar power (kiri layar) ke bawah sesuai Cue Power, lalu lepas.
     * Hanya menembak kalau: layanan aksesibilitas hidup, tidak ada gesture lain, bola putih/target/sudut/
     * geometri semuanya segar, sudut diam, dan prediksi ShotGeometry valid. Setiap penolakan dicatat
     * lewat apReport() supaya kelihatan berhenti di pengecekan yang mana.
     */
    private fun maybeExecuteAutoPlay(snapshot: DecisionSnapshot) {
        val cue = snapshot.cue
        if (!isAutoPlayEnabled) return
        if (autoPlayShotDispatched.get()) {
            apReport("sudah menembak (Pause lalu Play untuk menembak lagi)")
            return
        }
        if (!GestureExecutor.isConnected()) {
            apReport("SERVICE AKSESIBILITAS MATI", "aktifkan di Pengaturan > Aksesibilitas")
            return
        }
        if (GestureExecutor.isBusy()) {
            apReport("gesture lain masih berjalan")
            return
        }
        val aim = snapshot.aim.aimAngleDeg
        if (!aim.isFinite()) {
            apReport("sudut bidik belum terbaca")
            return
        }
        val screenW = realW
        val screenH = realH
        if (screenW <= 0 || screenH <= 0) {
            apReport("ukuran layar belum diketahui")
            return
        }
        // Koordinat bar power untuk layar landscape; di portrait jangan menembak.
        if (screenW <= screenH) {
            apReport("layar bukan landscape")
            return
        }
        if (cue.x !in 0f..1f || cue.y !in 0f..1f) {
            apReport("posisi bola putih di luar layar")
            return
        }

        val now = SystemClock.uptimeMillis()
        if (snapshot.frameId != detectedTargetsFrameId || snapshot.target.balls.isEmpty()) {
            apReport("target bukan dari frame keputusan")
            return
        }
        if (now - snapshot.capturedAtMs > AUTO_PLAY_GEOMETRY_MAX_AGE_MS ||
            snapshot.geometry.targetBallNumber == null
        ) {
            apReport("snapshot geometri tidak valid/basi")
            return
        }
        // Semua sumber wajib berasal dari hasil aktual yang masih segar (bukan posisi/sudut hold).
        val cueAge = now - autoPlayCueFreshAtMs
        if (cueAge > AUTO_PLAY_CUE_MAX_AGE_MS) {
            apReport("bola putih basi", "${cueAge}ms > ${AUTO_PLAY_CUE_MAX_AGE_MS}ms")
            return
        }
        val targetAge = now - autoPlayTargetFreshAtMs
        if (targetAge > AUTO_PLAY_TARGET_MAX_AGE_MS) {
            apReport("bola target basi/tak terbaca", "${targetAge}ms > ${AUTO_PLAY_TARGET_MAX_AGE_MS}ms")
            return
        }
        val aimAge = now - autoPlayAimFreshAtMs
        if (aimAge > AUTO_PLAY_AIM_MAX_AGE_MS) {
            apReport("sudut stik basi", "${aimAge}ms > ${AUTO_PLAY_AIM_MAX_AGE_MS}ms")
            return
        }
        val geomAge = now - autoPlayGeometryFreshAtMs
        if (geomAge > AUTO_PLAY_GEOMETRY_MAX_AGE_MS) {
            apReport("geometri basi", "${geomAge}ms > ${AUTO_PLAY_GEOMETRY_MAX_AGE_MS}ms; garis: $lastGeomNote")
            return
        }

        // Auto Aim: putar bidikan ke rencana planner (loop tertutup) sebelum boleh menembak.
        var plan: ShotPlanner.Candidate? = null
        if (OverlaySettings.autoAim) {
            // Hasil swipe sebelumnya dinilai dari bacaan MENTAH setelah gesture selesai dan sudut settle.
            val pending = aimPending
            if (pending != null) {
                if (aimIdleSinceMs == 0L) aimIdleSinceMs = now
                if (now - aimIdleSinceMs < AUTO_AIM_SETTLE_MS) {
                    apReport("menunggu sudut settle setelah geser")
                    return
                }
                val after = rawAimMedianSince(aimIdleSinceMs + AUTO_AIM_SETTLE_MS - 150L)
                if (after == null && now - aimIdleSinceMs < AUTO_AIM_MEASURE_TIMEOUT_MS) {
                    apReport("mengukur sudut setelah geser")
                    return
                }
                aimController.onResult(pending, if (after != null) wrapDeg(after.first - aimBeforeDeg) else 0f)
                aimPending = null
                aimIdleSinceMs = 0L
            }

            // Planner punya prioritas. Jalan pintas "bidikan sekarang sudah masuk poket" hanya dipakai kalau
            // planner sama sekali tidak punya rencana, dan hanya untuk tembakan langsung (tanpa pantulan).
            val pocketSince = pocketValidSinceMs
            val noPlanner = snapshot.plan == null
            val directPocketNow = snapshot.geometry.targetLine.size == 1 &&
                snapshot.geometry.targetPathStatus == ShotGeometry.TargetPathStatus.VALID_POCKET
            val alreadyGood = noPlanner && directPocketNow && pocketSince != 0L &&
                now - pocketSince >= AUTO_AIM_PLAN_STABLE_MS
            if (alreadyGood) {
                apReport("planner kosong; bidikan sekarang langsung masuk poket")
            } else {
                plan = snapshot.plan
                if (plan == null) {
                    if (plannerBest == null || now - plannerUpdatedMs > AUTO_AIM_PLAN_MAX_AGE_MS) {
                        apReport("planner belum punya rencana", plannerNote)
                    } else {
                        apReport("mengunci rencana", "${now - plannerStableSinceMs}/${AUTO_AIM_PLAN_STABLE_MS}ms; $plannerNote")
                    }
                    return
                }
                if (now - plannerUpdatedMs > AUTO_AIM_PLAN_MAX_AGE_MS) {
                    apReport("rencana terkunci basi (bola tidak terlihat)", plannerNote)
                    return
                }
                val control = rawAimMedianSince(now - 300L)
                val controlAim = control?.first ?: aim
                val tol = if (control != null && control.second) AUTO_AIM_TOL_LINE_DEG else AUTO_AIM_TOL_STICK_DEG
                val err = wrapDeg(plan.aimAngleDeg - controlAim)
                if (kotlin.math.abs(err) > tol) {
                    stepAim(controlAim, err, screenW, screenH)
                    return
                }
            }
        }

        // Sudut harus diam dulu: jangan menembak saat stik masih digeser.
        if (!autoPlayLastAim.isFinite() || angleDeltaDeg(aim, autoPlayLastAim) > autoPlayAimStableDeg) {
            autoPlayLastAim = aim
            autoPlayAimChangedMs = now
            apReport("sudut masih bergerak")
            return
        }
        val stableFor = now - autoPlayAimChangedMs
        val needStable = if (plan != null) AUTO_AIM_FINAL_STABLE_MS else autoPlayAimStableMs
        if (stableFor < needStable) {
            apReport("menunggu sudut diam", "${stableFor}/${needStable}ms")
            return
        }

        // Tanpa rencana planner (mode manual, atau bidikan sekarang sudah masuk poket): prediksi ShotGeometry
        // harus valid beberapa saat berturut-turut. Dengan rencana planner, keputusan sudah dari planner
        // dan sudutnya diukur dari bacaan mentah, jadi garis tampilan yang difilter tidak dipakai menahan tembakan.
        if (plan == null) {
            val validSince = geomValidSinceMs
            if (validSince == 0L) {
                val need = if (OverlaySettings.autoPlayPocketOnly) "masuk poket" else "kena bola"
                apReport("prediksi belum valid ($need)", "garis: $lastGeomNote")
                return
            }
            val geomStable = now - validSince
            if (geomStable < autoPlayGeomStableMs) {
                apReport("menunggu geometri stabil", "${geomStable}/${autoPlayGeomStableMs}ms")
                return
            }
        }

        if (!OverlaySettings.isPowerBarConfigValid()) {
            apReport("konfigurasi power bar tidak valid", "powerBarFullY harus lebih besar dari powerBarStartY")
            return
        }

        val power = if (plan != null && OverlaySettings.autoPower) {
            ShotPlanner.powerFor(plan, OverlaySettings.powerScale).coerceIn(0.05f, 1.0f)
        } else {
            OverlaySettings.cuePower.coerceIn(0.05f, 1.0f)
        }
        val barX = screenW * OverlaySettings.powerBarX
        val startY = screenH * OverlaySettings.powerBarStartY
        val fullY = screenH * OverlaySettings.powerBarFullY
        val endY = startY + (fullY - startY) * power
        if (barX !in 1f..(screenW - 2).toFloat() ||
            startY !in 1f..(screenH - 2).toFloat() ||
            endY !in 1f..(screenH - 2).toFloat() ||
            kotlin.math.abs(endY - startY) < 4f
        ) {
            apReport("koordinat bar power tidak valid", "x=${barX.toInt()} y=${startY.toInt()}->${endY.toInt()}")
            return
        }

        if (GestureExecutor.swipeFromApp(barX, startY, barX, endY, autoPlayPullMs)) {
            autoPlayShotDispatched.set(true)
            autoPlayLastAim = Float.NaN
            lockedShot = null   // keputusan ini sudah dipakai; tembakan berikutnya dianalisis ulang
            apReport("SWIPE DIKIRIM", "x=${barX.toInt()} y=${startY.toInt()}->${endY.toInt()} power=${(power * 100).toInt()}%")
            Log.i(Config.TAG_PERF, "AutoPlay pull bar=(${barX.toInt()},${startY.toInt()})->(${barX.toInt()},${endY.toInt()}) power=$power aim=$aim")
        } else {
            apReport("swipe DITOLAK sistem", "lihat Logcat tag GestureExecutor")
        }
    }

    /** Tombol "T" di bubble: swipe kecil di tengah layar untuk memastikan Accessibility Service hidup. */
    private fun runAutoPlayTest() {
        val dm = resources.displayMetrics
        val w = if (realW > 0) realW else dm.widthPixels
        val h = if (realH > 0) realH else dm.heightPixels
        val msg = when {
            !GestureExecutor.isConnected() ->
                "Test swipe GAGAL: service aksesibilitas belum aktif/terhubung"
            GestureExecutor.isBusy() ->
                "Test swipe: gesture lain masih berjalan, coba lagi sebentar"
            GestureExecutor.swipeFromApp(w * 0.45f, h * 0.5f, w * 0.55f, h * 0.5f, 400L) ->
                "Test swipe dikirim di tengah layar (cek apakah garis bidik bergeser)"
            else ->
                "Test swipe DITOLAK sistem (lihat Logcat tag GestureExecutor)"
        }
        Log.i(TAG_AP, msg)
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun setupMenu() {
        val m = OverlayMenu(
            context = this,
            windowManager = windowManager,
            layoutType = getOverlayLayoutType(),
            theme = themeManager.currentTheme,
            onRedraw = { overlayDirty = true },
            onClose = { stopSelf() },
            onSaveFrame = { requestFrameSave() },
            onAutoPlayChanged = { enabled -> setAutoPlayEnabled(enabled) }
        )
        menu = m
        m.show()
    }

    private inner class TrajectoryOverlayView(context: Context) : FrameLayout(context) {

        private val locOnScreen = IntArray(2)

        // Magnet poket (histeresis): poket yang menarik ujung Garis 2 di frame terakhir + bola targetnya.
        private var lastSnappedPocket: ShotGeometry.Vec2? = null
        private var lastSnappedTarget: Int? = null

        private val cueMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.rgb(0, 230, 118)
        }

        // BUKAN putih: overlay ikut tertangkap capture, dan AimRefiner mencari garis putih bawaan game.
        // BUKAN biru muda: hue-nya sama dengan kain (~200 derajat), sehingga piksel bola yang dilewati
        // garis dianggap kain oleh TargetBallDetector dan bola itu tidak terdeteksi. Magenta (~313 derajat)
        // jauh dari hue kain dan dari stik (cokelat).
        private val cueLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            strokeCap = Paint.Cap.ROUND
            color = Color.rgb(255, 64, 200)
        }

        private val targetSolidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.ROUND
        }

        private val targetStripeOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.BUTT
            color = Color.WHITE
            pathEffect = DashPathEffect(floatArrayOf(18f, 18f), 0f)
        }

        private val targetDarkOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 9f
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }

        private val targetEndpointFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private val targetEndpointOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }

        private val ghostBallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.WHITE
        }

        private val mockBallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private val mockLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.YELLOW
            textSize = 30f
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT,
                android.graphics.Typeface.BOLD
            )
            setShadowLayer(4f, 1f, 1f, Color.BLACK)
        }

        var lastLoggedX: Int = Int.MIN_VALUE
            private set
        var lastLoggedY: Int = Int.MIN_VALUE
            private set
        private var lastLoggedWidth: Int = -1
        private var lastLoggedHeight: Int = -1

        init {
            setWillNotDraw(false)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            logOverlayCoordinates()
        }

        override fun onLayout(
            changed: Boolean,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int
        ) {
            super.onLayout(changed, left, top, right, bottom)
            logOverlayCoordinates()
        }

        private fun logOverlayCoordinates() {
            if (!Config.LOG_COORDINATES || !isAttachedToWindow) return

            getLocationOnScreen(locOnScreen)
            val currentX = locOnScreen[0]
            val currentY = locOnScreen[1]
            val currentW = width
            val currentH = height

            if (currentX == lastLoggedX &&
                currentY == lastLoggedY &&
                currentW == lastLoggedWidth &&
                currentH == lastLoggedHeight
            ) {
                return
            }

            lastLoggedX = currentX
            lastLoggedY = currentY
            lastLoggedWidth = currentW
            lastLoggedHeight = currentH

            Log.d(
                COORD_LOG_TAG,
                "OVERLAY viewW=$currentW viewH=$currentH locX=$currentX locY=$currentY"
            )
            Log.d(
                COORD_LOG_TAG,
                "MAPPING displayW=$realW displayH=$realH captureW=$capW captureH=$capH " +
                    "overlayW=$currentW overlayH=$currentH overlayX=$currentX overlayY=$currentY"
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val drawStartMs = System.currentTimeMillis()
            try {
                drawOverlay(canvas)
            } finally {
                val drawMs = System.currentTimeMillis() - drawStartMs
                lastOverlayDrawMs = drawMs
                if (drawMs >= 8L) Log.d(Config.TAG_PERF, "OverlayView.onDraw=${drawMs}ms")
            }
        }

        private fun drawOverlay(canvas: Canvas) {
            if (OverlaySettings.overlayHidden) return

            val mockMode = Config.USE_MOCK_DATA
            val currentPower = OverlaySettings.cuePower.coerceIn(0.05f, 1.0f)

            val region = tableRegion
            val rw = realW
            val rh = realH
            val detectedTable = !mockMode &&
                region != null &&
                rw > 0 &&
                rh > 0 &&
                region.isLandscape == (rw >= rh)

            if (!mockMode && !detectedTable) {
                return
            }

            val tableBounds = if (mockMode) {
                val marginX = width * 0.12f
                val marginY = height * 0.16f
                ShotGeometry.TableBounds(
                    left = marginX,
                    top = marginY,
                    right = width - marginX,
                    bottom = height - marginY
                )
            } else {
                getLocationOnScreen(locOnScreen)
                val liveRegion = region ?: return
                ShotGeometry.TableBounds(
                    left = liveRegion.left * rw - locOnScreen[0],
                    top = liveRegion.top * rh - locOnScreen[1],
                    right = liveRegion.right * rw - locOnScreen[0],
                    bottom = liveRegion.bottom * rh - locOnScreen[1]
                )
            }

            val ballRadius = TargetBallDetector.BALL_TABLE_FRACTION * tableBounds.width
            val midX = (tableBounds.left + tableBounds.right) * 0.5f
            val pockets = listOf(
                ShotGeometry.Vec2(tableBounds.left, tableBounds.top),
                ShotGeometry.Vec2(midX, tableBounds.top),
                ShotGeometry.Vec2(tableBounds.right, tableBounds.top),
                ShotGeometry.Vec2(tableBounds.left, tableBounds.bottom),
                ShotGeometry.Vec2(midX, tableBounds.bottom),
                ShotGeometry.Vec2(tableBounds.right, tableBounds.bottom)
            )

            if (mockMode) {
                val mockCueBall = ShotGeometry.BallState(
                    number = 0,
                    position = ShotGeometry.Vec2(
                        tableBounds.left + tableBounds.width * 0.28f,
                        tableBounds.top + tableBounds.height * 0.58f
                    )
                )
                val mockObjectBalls = listOf(
                    ShotGeometry.BallState(
                        number = 1,
                        position = ShotGeometry.Vec2(
                            tableBounds.left + tableBounds.width * 0.62f,
                            tableBounds.top + tableBounds.height * 0.36f
                        )
                    ),
                    ShotGeometry.BallState(
                        number = 11,
                        position = ShotGeometry.Vec2(
                            tableBounds.left + tableBounds.width * 0.72f,
                            tableBounds.top + tableBounds.height * 0.64f
                        )
                    ),
                    ShotGeometry.BallState(
                        number = 8,
                        position = ShotGeometry.Vec2(
                            tableBounds.left + tableBounds.width * 0.52f,
                            tableBounds.top + tableBounds.height * 0.74f
                        )
                    )
                )

                drawMockBall(canvas, mockCueBall, ballRadius)
                mockObjectBalls.forEach { drawMockBall(canvas, it, ballRadius) }
                canvas.drawText("MOCK", 24f, 42f, mockLabelPaint)

                val angleRad = (OverlaySettings.manualAngleDeg * PI / 180.0).toFloat()
                val prediction = ShotGeometry.calculateShot(
                    cueBall = mockCueBall,
                    objectBalls = mockObjectBalls,
                    pockets = pockets,
                    tableBounds = tableBounds,
                    ballRadius = ballRadius,
                    aimAngleRad = angleRad,
                    cuePower = currentPower
                )

                drawPrediction(canvas, tableBounds, prediction, null)
                return
            }

            if (OverlaySettings.diagnostics) {
                drawDiagnostics(canvas, tableBounds)
            }
            if (isAutoPlayEnabled) drawAutoPlayStatus(canvas, tableBounds)
            if (OverlaySettings.bestShot) drawBestShot(canvas)
            if (OverlaySettings.showPowerBarMarkers) drawPowerBarMarkers(canvas, rw.toFloat(), rh.toFloat())

            // LIVE: cue marker hanya boleh muncul jika meja dan cue benar-benar terdeteksi.
            val cueState = detectedCue ?: return
            getLocationOnScreen(locOnScreen)
            val liveCueBall = ShotGeometry.BallState(
                number = 0,
                position = ShotGeometry.Vec2(
                    cueState.x * rw - locOnScreen[0],
                    cueState.y * rh - locOnScreen[1]
                )
            )
            canvas.drawCircle(
                liveCueBall.position.x,
                liveCueBall.position.y,
                ballRadius + 4f,
                cueMarkerPaint
            )

            // LIVE: tidak ada fallback ke manual angle atau MOCK. Jika tidak ada target, hanya ring hijau cue.
            val effectiveAngleDeg = detectedAim?.aimAngleDeg ?: return
            if (!effectiveAngleDeg.isFinite()) return
            val targetResult = detectedTargets ?: return
            if (targetResult.balls.isEmpty()) return

            val liveObjectBalls = targetResult.balls.map { b ->
                ShotGeometry.BallState(
                    number = b.number,
                    position = ShotGeometry.Vec2(
                        b.position.x * rw - locOnScreen[0],
                        b.position.y * rh - locOnScreen[1]
                    ),
                    isPocketed = b.isPocketed
                )
            }
            val angleRad = (effectiveAngleDeg * PI / 180.0).toFloat()
            val gameLenNow = if (gameLineFresh()) gameLineLenNorm * rw else null
            val stubDirNow = stubDirForDraw()
            val stubAtNow = ShotGeometry.Vec2(
                stubBallNormX * rw - locOnScreen[0],
                stubBallNormY * rh - locOnScreen[1]
            )
            fun predict(hold: ShotGeometry.Vec2?) = ShotGeometry.calculateShot(
                cueBall = liveCueBall,
                objectBalls = liveObjectBalls,
                pockets = pockets,
                tableBounds = tableBounds,
                ballRadius = ballRadius,
                aimAngleRad = angleRad,
                cuePower = currentPower,
                targetDirOverride = stubDirNow,
                targetDirOverrideAt = stubAtNow,
                snapHoldPocket = hold,
                gameLineLength = gameLenNow
            )
            // Magnet poket dengan histeresis: poket yang frame lalu menarik garis dilepas lebih sulit.
            // Ganti bola target = lepas kunci.
            val geometryStartMs = System.currentTimeMillis()
            var prediction = predict(lastSnappedPocket)
            if (lastSnappedPocket != null && prediction.targetBallNumber != lastSnappedTarget) {
                prediction = predict(null)
            }
            val geometryDrawMs = System.currentTimeMillis() - geometryStartMs
            if (geometryDrawMs >= 4L) Log.d(Config.TAG_PERF, "ShotGeometry.onDraw=${geometryDrawMs}ms")
            lastSnappedPocket = prediction.snappedPocket
            lastSnappedTarget = prediction.targetBallNumber

            // Pastikan kalau power kecil (maxEnergyDistance <= closestHitDist), tetap tampil garis pendek
            val maxEnergyDistance = tableBounds.diagonal * 1.35f *
                (currentPower * currentPower * 0.85f + currentPower * 0.15f)
            val aimDir = ShotGeometry.Vec2(cos(angleRad), sin(angleRad)).normalized()
            val shortEnd = ShotGeometry.Vec2(
                liveCueBall.position.x + aimDir.x * maxEnergyDistance,
                liveCueBall.position.y + aimDir.y * maxEnergyDistance
            )
            val fallbackShortCue = ShotGeometry.clipLineToBounds(liveCueBall.position, shortEnd, tableBounds)
            val effectivePrediction = if (prediction.cueLine != null) {
                prediction
            } else {
                prediction.copy(cueLine = fallbackShortCue)
            }

            drawPrediction(canvas, tableBounds, effectivePrediction, targetResult.appearances)
        }

        private val diagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            setShadowLayer(4f, 1f, 1f, Color.BLACK)
        }

        /**
         * Hanya teks, digambar DI ATAS meja (di luar area deteksi) supaya tidak ikut terbaca
         * detektor, karena overlay ikut tertangkap oleh capture layar.
         */
        private fun drawDiagnostics(canvas: Canvas, tableBounds: ShotGeometry.TableBounds) {
            val count = detectedTargets?.balls?.size ?: 0
            val aim = detectedAim
            val aimText = if (aim != null) {
                "sudut %.1f".format(aim.aimAngleDeg) + " ($aimSource)"
            } else {
                "sudut ✗"
            }
            val ms = targetWorkNs / 1_000_000L
            canvas.drawText(
                "bola=$count | $aimText | garis: $lastGeomNote | deteksi bola ${ms}ms | ${"%.0f".format(lastFps)} fps" +
                    if (OverlaySettings.houghDetector) " | ${TargetBallDetector.lastHoughSummary}" else "",
                tableBounds.left + 8f, tableBounds.top - 14f, diagTextPaint
            )
        }

        private val bestShotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.argb(210, 255, 193, 7)
            pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
        }
        private val bestShotTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 214, 79)
            textSize = 24f
            setShadowLayer(4f, 1f, 1f, Color.BLACK)
        }

        /** Rekomendasi planner: bola putih -> ghost ball, bola target -> poket (garis putus-putus emas). */
        private fun drawBestShot(canvas: Canvas) {
            // Hanya keputusan yang sudah TERKUNCI yang digambar (bukan calon yang masih berganti-ganti).
            val plan = lockedShot ?: return
            if (SystemClock.uptimeMillis() - plannerUpdatedMs > 800L) return
            getLocationOnScreen(locOnScreen)
            val ox = locOnScreen[0]
            val oy = locOnScreen[1]
            canvas.drawLine(plan.cue.x - ox, plan.cue.y - oy, plan.ghost.x - ox, plan.ghost.y - oy, bestShotPaint)
            run {
                val tx = plan.target.x - ox
                val ty = plan.target.y - oy
                val px = plan.pocket.x - ox
                val py = plan.pocket.y - oy
                val len = kotlin.math.hypot((px - tx).toDouble(), (py - ty).toDouble()).toFloat()
                val gap = STUB_GAP_BALL_R * plan.ballRadius
                if (len > gap) {
                    canvas.drawLine(tx + (px - tx) / len * gap, ty + (py - ty) / len * gap, px, py, bestShotPaint)
                }
            }
            if (OverlaySettings.ghostCircle) {
                canvas.drawCircle(plan.ghost.x - ox, plan.ghost.y - oy, plan.ballRadius, bestShotPaint)
            }
            val label = (if (plan === lockedShot) "KUNCI " else "") + "${plan.cutDeg.toInt()}°" +
                if (plan.scratchRisk) " scratch?" else ""
            canvas.drawText(label, plan.ghost.x - ox + plan.ballRadius + 8f, plan.ghost.y - oy - plan.ballRadius, bestShotTextPaint)
        }

        /** Alasan Auto Play tertahan, di atas meja (di luar area deteksi). */
        private fun drawAutoPlayStatus(canvas: Canvas, tableBounds: ShotGeometry.TableBounds) {
            val y = tableBounds.top - 14f - if (OverlaySettings.diagnostics) 34f else 0f
            canvas.drawText("AP: $autoPlayStatus", tableBounds.left + 8f, y, diagTextPaint)
        }

        private val markerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = Color.rgb(255, 214, 0)
        }
        private val markerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(255, 214, 0)
        }
        private val markerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            setShadowLayer(4f, 1f, 1f, Color.BLACK)
        }

        /** Penanda titik swipe Auto Play di bar power: 0% (awal), power saat ini, dan 100% (penuh). */
        private fun drawPowerBarMarkers(canvas: Canvas, rw: Float, rh: Float) {
            getLocationOnScreen(locOnScreen)
            val x = rw * OverlaySettings.powerBarX - locOnScreen[0]
            val y0 = rh * OverlaySettings.powerBarStartY - locOnScreen[1]
            val y1 = rh * OverlaySettings.powerBarFullY - locOnScreen[1]
            val yp = y0 + (y1 - y0) * OverlaySettings.cuePower.coerceIn(0.05f, 1.0f)
            canvas.drawLine(x, y0, x, y1, markerLinePaint)
            canvas.drawCircle(x, y0, 14f, markerLinePaint)
            canvas.drawCircle(x, y1, 14f, markerLinePaint)
            canvas.drawCircle(x, yp, 9f, markerFillPaint)
            canvas.drawText("awal", x + 24f, y0 + 9f, markerTextPaint)
            canvas.drawText("100%", x + 24f, y1 + 9f, markerTextPaint)
            canvas.drawText("${(OverlaySettings.cuePower * 100).toInt()}%", x + 24f, yp + 9f, markerTextPaint)
        }

        private fun drawPrediction(
            canvas: Canvas,
            tableBounds: ShotGeometry.TableBounds,
            prediction: ShotGeometry.ShotPredictionResult,
            appearances: Map<Int, TargetBallAppearance>? = null
        ) {
            canvas.save()
            canvas.clipRect(
                tableBounds.left,
                tableBounds.top,
                tableBounds.right,
                tableBounds.bottom
            )

            // Garis cue: Cue Ball -> Ghost Ball. Kalau garis putih game terbaca, garis game sudah menunjukkan
            // jalur bola putih, jadi overlay hanya menggambar mulai dari UJUNG garis game (jalur bola target).
            // Garis pink ini hanya jadi cadangan saat garis game tidak terbaca (jangan sampai garis hilang).
            if (!gameLineFresh()) prediction.cueLine?.let { cueLine ->
                canvas.drawLine(
                    cueLine.start.x,
                    cueLine.start.y,
                    cueLine.end.x,
                    cueLine.end.y,
                    cueLinePaint
                )
            }

            if (OverlaySettings.ghostBall && OverlaySettings.ghostCircle) {
                prediction.ghostBallCenter?.let { ghost ->
                    canvas.drawCircle(
                        ghost.x,
                        ghost.y,
                        TargetBallDetector.BALL_TABLE_FRACTION * tableBounds.width,
                        ghostBallPaint
                    )
                }
            }

            val targetNum = prediction.targetBallNumber
            val targetLines = prediction.targetLine
            if (OverlaySettings.ghostBall && targetNum != null && targetLines.isNotEmpty()) {
                val appearance = appearances?.get(targetNum)
                val targetColor = appearance?.colorArgb
                    ?: Color.parseColor(Config.getBallVisualStyle(targetNum).colorHex)
                val r = Color.red(targetColor)
                val g = Color.green(targetColor)
                val b = Color.blue(targetColor)
                val isDark = (r + g + b) < 120

                targetSolidPaint.color = targetColor
                val stubGap = STUB_GAP_BALL_R * TargetBallDetector.BALL_TABLE_FRACTION * tableBounds.width
                for ((segIdx, segment) in targetLines.withIndex()) {
                    var sx = segment.start.x
                    var sy = segment.start.y
                    val ex = segment.end.x
                    val ey = segment.end.y
                    if (segIdx == 0) {
                        // Segmen pertama dimulai di pusat bola target, tempat game menggambar garis putih
                        // pendeknya. Jangan menimpanya; lanjutkan dari ujung garis game.
                        val segLen = kotlin.math.hypot((ex - sx).toDouble(), (ey - sy).toDouble()).toFloat()
                        if (segLen <= stubGap) continue
                        sx += (ex - sx) / segLen * stubGap
                        sy += (ey - sy) / segLen * stubGap
                    }
                    if (isDark) {
                        canvas.drawLine(sx, sy, ex, ey, targetDarkOutlinePaint)
                    }
                    canvas.drawLine(sx, sy, ex, ey, targetSolidPaint)
                    if (appearance?.pattern == TargetBallPattern.STRIPE) {
                        canvas.drawLine(sx, sy, ex, ey, targetStripeOverlayPaint)
                    }
                }

                // Marker hanya untuk ujung Garis 2; diameternya sama dengan bola (2R).
                prediction.targetEndpoint?.let { endpoint ->
                    val markerRadius = TargetBallDetector.BALL_TABLE_FRACTION * tableBounds.width
                    targetEndpointFillPaint.color = targetColor
                    targetEndpointOutlinePaint.color = if (
                        prediction.targetPathStatus == ShotGeometry.TargetPathStatus.VALID_POCKET
                    ) Color.rgb(0, 230, 118) else Color.RED
                    canvas.drawCircle(endpoint.x, endpoint.y, markerRadius, targetEndpointFillPaint)
                    canvas.drawCircle(endpoint.x, endpoint.y, markerRadius, targetEndpointOutlinePaint)
                }
            }

            canvas.restore()
        }

        private fun drawMockBall(canvas: Canvas, ball: ShotGeometry.BallState, radius: Float) {
            val style = Config.getBallVisualStyle(ball.number)
            mockBallPaint.color = Color.parseColor(style.colorHex)
            canvas.drawCircle(ball.position.x, ball.position.y, radius, mockBallPaint)

            if (style.isStripe) {
                mockBallPaint.color = Color.WHITE
                canvas.drawCircle(ball.position.x, ball.position.y, radius * 0.55f, mockBallPaint)
            }
        }
    }

    companion object {
        private const val COORD_LOG_TAG = "PP2_COORD"
        private const val TARGET_DETECT_INTERVAL_MS = 120L
        private const val TARGET_DETECT_INTERVAL_LOCKED_MS = 360L
        // Umur maksimum data "segar" (ms). Longgar dulu; kalau Logcat/status layar menunjukkan data
        // masih sering dianggap basi, naikkan lagi, kalau tembakan terlalu cepat atau basi, turunkan.
        private const val AUTO_PLAY_CUE_MAX_AGE_MS = 500L
        private const val AUTO_PLAY_TARGET_MAX_AGE_MS = 800L
        private const val AUTO_PLAY_AIM_MAX_AGE_MS = 600L
        private const val AUTO_PLAY_GEOMETRY_MAX_AGE_MS = 500L
        private const val TAG_AP = "AutoPlay"
        private const val GAME_LINE_FRESH_MS = 400L
        // Auto Aim
        private const val AUTO_AIM_TOL_LINE_DEG = 0.5f      // toleransi error sudut kalau sudut dibaca dari garis putih
        private const val AUTO_AIM_TOL_STICK_DEG = 1.0f     // toleransi kalau hanya dari stik (kurang akurat)
        private const val AUTO_AIM_MEASURE_TIMEOUT_MS = 1200L
        private const val AIM_SWIPE_RADIUS_COARSE_FRAC = 0.10f  // zona kasar: jari dekat bola putih (pecahan lebar meja)
        private const val AIM_SWIPE_RADIUS_FINE_FRAC = 0.28f    // zona halus: jari jauh dari bola putih
        private const val AIM_SWIPE_REACH_COARSE_PX = 110f      // panjang swipe maksimum ke tiap arah (px layar)
        private const val AIM_SWIPE_REACH_FINE_PX = 90f
        private const val AUTO_AIM_COARSE_ABOVE_DEG = 6f        // error di atas ini memakai zona kasar
        private const val PLAN_ANGLE_DRIFT_DEG = 0.6f       // rencana dianggap berubah kalau sudutnya bergeser sebesar ini
        private const val LOCK_LOSS_MS = 700L               // keputusan terkunci dilepas kalau rencananya hilang selama ini
        private const val EIGHT_CONFIRM_MS = 1500L          // bola 8 baru legal kalau kelompok habis bertahan selama ini
        private const val RAW_AIM_BUF = 12
        private const val AUTO_AIM_SETTLE_MS = 250L         // tunggu sudut settle setelah swipe pemutar
        private const val AUTO_AIM_PLAN_MAX_AGE_MS = 600L
        private const val AUTO_AIM_PLAN_STABLE_MS = 200L
        private const val AUTO_AIM_FINAL_STABLE_MS = 150L  // sudut diam sebelum menembak kalau memakai rencana terkunci
        private const val STUB_MAX_AGE_MS = 300L    // hasil garis putih game dianggap basi setelah ini
        private const val STUB_KEY_AIM_DEG = 0.6f   // aim berubah kurang dari ini = garis game yang sama
        // Kalau sudut bidik dibaca dari garis putih game (akurat ~0,1 derajat), kunci jauh lebih ketat:
        // pada tembakan hampir lurus, selisih 0,5 derajat saja menggeser arah bola target belasan derajat.
        private const val STUB_KEY_AIM_LINE_DEG = 0.25f
        // Garis target overlay baru mulai sejauh ini (kelipatan radius bola) dari pusat bola target, supaya
        // tidak menutupi garis putih pendek bawaan game (panjang sekitar 3-4,5 radius). Overlay yang menutupi
        // garis itu membuat detektor gagal membacanya, lalu arah kembali ke hitungan ghost yang meleset.
        private const val STUB_GAP_BALL_R = 4.6f
        private const val STUB_KEY_BALL_NORM = 0.003f   // bola bergeser kurang dari ini (normalized) = sama
        private const val STUB_DEADBAND_DEG = 1.2f  // selisih pembacaan lebih kecil dari ini (kunci sama) diabaikan
        private const val AIM_LOG_TAG = "PP2_AIM"
        private const val STICK_MISMATCH_PX = 10f   // selisih sumbu stik vs tengah bola putih yang dianggap mismatch

        const val EXTRA_RESULT_CODE = "capture_result_code"
        const val EXTRA_RESULT_DATA = "capture_result_data"
    }
}
