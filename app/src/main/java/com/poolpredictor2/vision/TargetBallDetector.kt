package com.poolpredictor2.vision

import android.util.Log
import com.poolpredictor2.geometry.ShotGeometry
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Warna dominan bola hasil deteksi (bukan nomor bola). */
enum class TargetBallColor { RED, ORANGE, YELLOW, GREEN, BLUE, PURPLE, MAROON, BLACK, UNKNOWN }

/** Solid / belang. UNKNOWN jika bukti putihnya tidak jelas. */
enum class TargetBallPattern { SOLID, STRIPE, UNKNOWN }

/**
 * Tampilan sebuah bola yang benar-benar terbaca dari frame.
 * Ini sumber visual mode LIVE (bukan Config.getBallVisualStyle).
 *
 * colorArgb  : warna rata-rata piksel kelas dominan di dalam bola (0xAARRGGBB, alpha 0xFF).
 * whiteRatio : pecahan piksel putih di cincin luar bola (0,5R..0,95R), dasar penentuan Solid/Stripe.
 */
data class TargetBallAppearance(
    val color: TargetBallColor,
    val colorArgb: Int,
    val pattern: TargetBallPattern,
    val whiteRatio: Float,
    val confidence: Float
)

/**
 * Hasil deteksi bola target dalam satu frame.
 *
 * balls       : posisi NORMALIZED 0..1 relatif terhadap frame (x / width, y / height),
 *               sama dengan CueBallState. number = ID internal 100 + index pada hasil
 *               detector mentah (BUKAN nomor bola 1-15). TargetBallTracker mengganti ID
 *               tersebut dengan ID track yang persisten saat masuk ke pipeline LIVE.
 * appearances : kunci = BallState.number (ID internal), isi = warna + Solid/Stripe/UNKNOWN.
 * confidence  : rata-rata keyakinan semua bola (0 jika tidak ada bola).
 * ballRadius  : radius bola relatif terhadap LEBAR frame (konvensi sama dengan CueBallState.radius).
 */
data class TrackObservation(
    val ballNumber: Int,
    /** true jika track ini dicocokkan/dibuat dari deteksi mentah pada frame saat ini. */
    val observedThisFrame: Boolean
)

data class TargetBallResult(
    val balls: List<ShotGeometry.BallState>,
    val appearances: Map<Int, TargetBallAppearance>,
    val confidence: Float,
    val ballRadius: Float,
    /** Metadata per track; bola yang hanya di-hold bernilai observedThisFrame=false. */
    val observations: List<TrackObservation> = emptyList()
)

/**
 * Deteksi bola target (bola selain bola putih) di dalam meja yang sudah terkunci.
 *
 * Alur (semua piksel, tanpa OpenCV / native / thread tambahan):
 * 1. Sampling grid STEP=2 hanya di ROI meja -> HSV (H 0-360, S 0-100, V 0-100).
 * 2. Kain = piksel dengan hue dekat hue kain (modus hue ROI), jadi bayangan gelap di sekitar bola
 *    tetap dianggap kain. Selain kain = foreground (bola, garis game, cincin, lubang pocket).
 * 3. Voting lingkaran dari kontur foreground (mirip Hough dengan radius tetap): setiap titik kontur
 *    memberi suara ke pusat sejauh ~radius bola ke arah dalam. Bola yang sebagian tertutup garis game,
 *    stik, atau bola lain tetap dapat suara dari busur yang terlihat.
 * 4. NMS, lalu verifikasi tiap kandidat: kepadatan dalam, sinar radial (radius + circularity),
 *    filter pocket, zona cue ball, bukti warna (anti glare), kontras tepi (anti bayangan).
 * 5. Klasifikasi warna HSV berbasis distribusi piksel dan Solid/Stripe dari putih di cincin luar bola.
 *
 * Hanya membaca buffer. Tidak mengubah CueBallState / TableRegion. Stateless, aman dipanggil
 * dari thread capture yang sudah ada.
 */
object TargetBallDetector {

    /** ID internal bola target = ID_BASE + index. Bukan nomor bola sungguhan. */
    const val ID_BASE = 100

    // =====================================================================================
    // TOGGLE DEBUG (@Volatile). Tidak ada UI: ubah nilainya di kode lalu build ulang.
    // =====================================================================================

    /** Pecahan voteMin (0,30..0,40). Nilai asli = 0,40 (voteMin=41). Dipaksa masuk rentang saat dipakai. */
    @Volatile var voteMinFraction = 0.34f

    /** false = skip "lewat-dekat" (kandidat dekat kandidat yang sudah ditolak) dimatikan, semua kandidat diverifikasi. */
    @Volatile var skipNearRejectedEnabled = true

    /** false = relaksasi dekat-sinar dimatikan (perilaku filter sama persis dengan versi lama). */
    @Volatile var aimRelaxEnabled = true

    /**
     * Terapkan batas longgar (suara kontur, circ, radius, warna) ke SEMUA bola, bukan hanya yang dekat
     * sinar bidik. Tanpa ini bola yang tertimpa garis game / dekat poket hanya terbaca kalau stik
     * diarahkan ke bola itu. Fill, sinar bebas, filter poket, dan zona bola putih TIDAK dilonggarkan.
     * Risikonya sedikit deteksi palsu tambahan (cincin/garis).
     */
    @Volatile var relaxEverywhere = true

    /**
     * Batas suara KHUSUS sel dekat sinar bidik (pecahan suara lingkaran penuh). Sel yang jauh dari sinar
     * tetap memakai voteMinFraction. Dipaksa 0,10..voteMinFraction. Hanya aktif kalau aimRelaxEnabled.
     */
    @Volatile var aimVoteMinFraction = 0.20f

    /** voteMin (jumlah suara) dan pecahannya yang dipakai pada pemindaian terakhir, untuk log. */
    @Volatile var lastVoteMin = 0
    @Volatile var lastVoteMinFraction = 0f

    // ---- Ukuran ----
    const val BALL_TABLE_FRACTION = 0.0145f            // sumber radius bersama: 1,45% lebar area meja
    private const val MIN_RADIUS_FACTOR = 0.75f
    private const val MAX_RADIUS_FACTOR = 1.30f
    private const val MIN_CIRCULARITY = 0.65f

    // Jarak minimum antar bola. Spesifikasi awal 1,5x diameter akan membuang bola yang bersentuhan
    // (jarak pusat = 1,0 diameter, contoh: bola 10 dan 3 di screenshot LIVE), jadi NMS memakai 0,9x
    // diameter: hanya menghapus duplikat dari bola yang sama.
    private const val MIN_SEPARATION_DIAMETERS = 0.90f

    // ---- Filter ----
    private const val CUE_EXCLUSION_DIAMETERS = 0.85f   // radius zona = 0,85 x 2R = 1,7R; bola yang menempel bola putih (jarak 2R) tetap terbaca
    private const val POCKET_REJECT_RADII = 1.7f         // rentang spesifikasi 1,5 - 1,8x radius bola

    // ---- Sampling ----
    private const val STEP = 2

    // ---- Skala HSV (integer): H 0-359, S 0-100, V 0-100 ----
    private const val CLOTH_HUE_TOL = 11
    private const val CLOTH_SAT_MIN = 35
    private const val CLOTH_VAL_MIN = 15

    private const val BLACK_V_MAX = 22
    private const val WHITE_S_MAX = 25
    private const val WHITE_V_MIN = 72

    // Kelas piksel
    private const val C_CLOTH = 0
    private const val C_RED = 1
    private const val C_ORANGE = 2
    private const val C_YELLOW = 3
    private const val C_GREEN = 4
    private const val C_BLUE = 5
    private const val C_PURPLE = 6
    private const val C_MAROON = 7
    private const val C_BLACK = 8
    private const val C_WHITE = 9
    private const val C_OTHER = 10
    private const val N_CLASSES = 11

    // ---- Voting kontur ----
    private const val VOTE_MIN_FRACTION = 0.40f          // nilai asli (baseline) = batas atas voteMinFraction
    private const val VOTE_MIN_FRACTION_LOW = 0.30f      // batas bawah voteMinFraction (debug)
    private const val AIM_VOTE_MIN_FRACTION_LOW = 0.10f  // batas bawah aimVoteMinFraction (debug)
    private const val MAX_CONTOUR_CELLS = 30000
    private const val MAX_FG_FRACTION = 0.45f
    private const val MAX_CHECKS = 150
    private const val MAX_BALLS = 15
    private val VOTE_RADII = floatArrayOf(0.9f, 1.0f, 1.1f)

    // ---- Verifikasi bentuk ----
    private const val INNER_BOX_HALF = 0.64f             // setengah sisi kotak dalam (kali radius)
    private const val MIN_INNER_FILL = 0.85f            // sebelumnya 0.90 (bola ujung rack lolos di 0.89)
    private const val FILL_CONF_BASE = 0.90f             // dasar normalisasi confidence, sengaja tetap 0.90
    private const val NRAYS = 16
    private const val RAY_MAX_FACTOR = 1.5f
    private const val MIN_FREE_RAYS = 8
    private val RAY_COS = FloatArray(NRAYS) { cos(2.0 * PI * it / NRAYS).toFloat() }
    private val RAY_SIN = FloatArray(NRAYS) { sin(2.0 * PI * it / NRAYS).toFloat() }

    // ---- Relaksasi KHUSUS kandidat dekat sinar bidik ----
    // Bola yang dibidik selalu tertimpa overlay game (cincin ghost + garis pantul putih), jadi circ,
    // radius dan bukti warnanya turun sedikit. Kandidat lain tetap pakai batas asli di atas.
    // fill, free-rays, pocket dan zona cue ball TIDAK dilonggarkan (cincin ghost tetap ditolak).
    private const val AIM_NEAR_PERP_RADII = 2.5f         // jarak tegak lurus maks ke sinar (kali R); tumbukan = 2R + margin sudut
    private const val AIM_MIN_CIRCULARITY = 0.50f        // asli 0.65
    private const val AIM_MIN_RADIUS_FACTOR = 0.65f      // asli 0.75
    private const val AIM_MAX_RADIUS_FACTOR = 1.55f      // asli 1.30
    private const val AIM_COLOR_MIN_FRACTION = 0.08f     // asli 0.15

    // ---- Warna dan pola ----
    private const val BODY_RADIUS = 0.78f                // zona statistik warna (kali radius)
    private const val DISK_RADIUS = 0.95f
    private const val OUTER_INNER_RADIUS = 0.50f         // cincin luar untuk uji putih: 0,5R..0,95R
    private const val COLOR_MIN_FRACTION = 0.15f         // bukti warna minimum (anti glare)
    private const val BLACK_BODY_MIN = 0.50f

    // Bola 8: badan hitam dengan lingkaran nomor putih besar. Terukur di frame bersih: hitam 43-46%, putih
    // 37-39%, berwarna 0%. Hitam hanya sedikit di bawah BLACK_BODY_MIN, jadi bola 8 lolos atau tidak
    // tergantung selisih 1 px posisi pusat (dan sering jatuh ke "look-warna 0%"). Aturan tambahan: hitam
    // cukup + putih cukup + nyaris tanpa warna lain = bola 8. Bayangan / lubang poket tidak punya putih,
    // jadi tidak ikut lolos, dan cek kontras bayangan tidak perlu untuk bola 8.
    private const val EIGHT_BLACK_MIN = 0.30f
    private const val EIGHT_WHITE_MIN = 0.20f
    private const val EIGHT_COLORED_MAX = 0.10f
    private const val SOLID_WHITE_MAX = 0.20f
    private const val STRIPE_WHITE_MIN = 0.35f
    private const val UNKNOWN_FRACTION_MAX = 0.22f       // terlalu banyak piksel tak terklasifikasi (tertutup garis/stik)
    private const val SHADOW_STEP_MIN = 20               // selisih V cincin luar vs dalam untuk kandidat gelap

    // ---- Log diagnostik kandidat ditolak (hanya mengamati, tidak mengubah hasil deteksi) ----
    // Tag Logcat: PP2_TARGET. Matikan dengan LOG_REJECTS = false.
    // Koordinat = piksel frame capture (sama dengan skala screenshot overlay, mis. 1200x540).
    private const val LOG_TAG = "PP2_TARGET"
    private const val LOG_REJECTS = true
    private const val LOG_MIN_GAP_MS = 1000L        // satu dump per detik
    @Volatile private var lastDiagMs = 0L

    /** Satu kandidat yang ditolak (atau dilewati), untuk digambar di frame debug. Koordinat = piksel frame. */
    class DebugReject(val x: Float, val y: Float, val reason: String, val label: String)

    /** Hasil pemindaian diagnostik satu frame (hanya untuk gambar debug, tidak dipakai deteksi). */
    class DebugScan(
        val rejects: List<DebugReject>,
        val accepted: List<Pair<Float, Float>>,
        val summaryLines: List<String>,
        val ballRadiusPx: Float
    )

    /** Penampung log/diagnostik satu panggilan run(). */
    private class DiagLog(val step: Int, val toLogcat: Boolean) {
        val lines = ArrayList<String>()
        val counts = LinkedHashMap<String, Int>()
        val rejects = ArrayList<DebugReject>()
        val acceptedPts = ArrayList<Pair<Float, Float>>()
        val summary = ArrayList<String>()
        var skipAcc = 0
        var ballRpx = 0f
        private val cap = 70
        private val rejectCap = 250

        // Info sinar bidik (diisi runDetect) untuk menandai kandidat yang dekat sinar.
        var aimActive = false
        var aimCueX = 0f
        var aimCueY = 0f
        var aimDx = 0f
        var aimDy = 0f
        var aimNearCount = 0
        val aimNear = ArrayList<String>()

        fun add(
            reason: String,
            line: String,
            x: Float = Float.NaN,
            y: Float = Float.NaN,
            label: String = ""
        ) {
            counts[reason] = (counts[reason] ?: 0) + 1
            var tag = ""
            var star = ""
            if (aimActive && !x.isNaN() && !y.isNaN()) {
                val vx = x - aimCueX
                val vy = y - aimCueY
                val proj = vx * aimDx + vy * aimDy
                val perp = abs(vx * aimDy - vy * aimDx)
                if (proj > ballRpx && perp <= AIM_NEAR_PERP_RADII * ballRpx) {
                    tag = " [DEKAT-SINAR perp=" + String.format(java.util.Locale.US, "%.1f", perp) + "px]"
                    star = "*"
                    aimNearCount++
                    // Daftar alasan di frame debug: lewati duplikat "lewat-dekat", tampilkan % suara kandidat.
                    if (reason != "lewat-dekat-ditolak" && aimNear.size < 4) {
                        var sv = ""
                        val i0 = line.indexOf("suara=")
                        if (i0 >= 0) {
                            val i1 = line.indexOf('%', i0)
                            if (i1 > i0) sv = " s=" + line.substring(i0 + 6, i1) + "%"
                        }
                        aimNear.add("(" + x.toInt() + "," + y.toInt() + ") " + reason + sv)
                    }
                }
            }
            if (lines.size < cap) lines.add(line + tag)
            if (!x.isNaN() && !y.isNaN() && rejects.size < rejectCap) {
                rejects.add(DebugReject(x, y, reason, label + star))
            }
        }
    }

    private class Scan(
        val buf: ByteBuffer,
        val width: Int,
        val height: Int,
        val rowStride: Int,
        val pixelStride: Int,
        val roiL: Int,
        val roiT: Int,
        val gw: Int,
        val gh: Int,
        val fg: BooleanArray,
        val clothHue: Int,
        val ballR: Float,
        val rc: Float,
        val cueX: Float,
        val cueY: Float,
        val pockets: FloatArray,
        val aimActive: Boolean,
        val aimDx: Float,
        val aimDy: Float,
        val voteMin: Int
    )

    private class Look(
        val color: TargetBallColor,
        val argb: Int,
        val pattern: TargetBallPattern,
        val whiteRatio: Float,
        val colorRelaxed: Boolean = false
    )

    private class Accepted(
        val x: Float,       // piksel frame
        val y: Float,
        val confidence: Float,
        val look: Look,
        val relaxed: Boolean = false,  // lolos hanya karena relaksasi circ/radius/warna dekat-sinar
        val lowVote: Boolean = false,  // lolos hanya karena batas suara dekat-sinar (suara < voteMin global)
        val votePct: Int = 0           // suara kandidat (% dari lingkaran penuh)
    )

    private class Pt(val x: Float, val y: Float)

    /**
     * Cari bola target di dalam meja.
     *
     * @param table meja yang sudah terkunci (relatif frame 0..1)
     * @param cue   bola putih yang sudah ada; dipakai sebagai zona pengecualian, tidak dideteksi ulang
     */
    /**
     * Deteksi dari frame setengah resolusi tanpa membuat salinan bitmap.
     * Buffer tetap frame asli; stride efektif dilipatgandakan sehingga setiap sampel membaca
     * piksel pada koordinat (2x, 2y). Hasil posisi tetap NORMALIZED 0..1, jadi tidak perlu
     * dikalikan 2 lagi saat dipetakan ke ukuran layar/overlay.
     */
    fun detectHalfResolution(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        table: TableRegion,
        cue: CueBallState,
        aimAngleDeg: Float? = null
    ): TargetBallResult {
        val halfWidth = width / 2
        val halfHeight = height / 2
        if (halfWidth <= 0 || halfHeight <= 0) return emptyResult(0f)
        val nowMs = System.currentTimeMillis()
        val diag: DiagLog? =
            if (LOG_REJECTS && nowMs - lastDiagMs >= LOG_MIN_GAP_MS) DiagLog(STEP, true) else null
        return runDetect(
            buf, halfWidth, halfHeight, rowStride * 2, pixelStride * 2,
            table, cue, diag, aimAngleDeg
        )
    }

    fun detect(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        table: TableRegion,
        cue: CueBallState,
        aimAngleDeg: Float? = null
    ): TargetBallResult {
        val nowMs = System.nanoTime() / 1_000_000L
        val diag: DiagLog? =
            if (LOG_REJECTS && nowMs - lastDiagMs >= LOG_MIN_GAP_MS) DiagLog(STEP, true) else null
        return runDetect(buf, width, height, rowStride, pixelStride, table, cue, diag, aimAngleDeg)
    }

    /**
     * Pemindaian diagnostik untuk frame debug (tombol Simpan Frame). Menjalankan deteksi yang sama
     * pada buffer yang diberikan lalu mengembalikan kandidat yang ditolak beserta alasannya.
     * Tidak mengubah state detektor dan hasilnya tidak dipakai oleh pipeline deteksi.
     */
    fun debugScan(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        table: TableRegion,
        cue: CueBallState,
        aimAngleDeg: Float? = null
    ): DebugScan {
        val diag = DiagLog(STEP, false)
        runDetect(buf, width, height, rowStride, pixelStride, table, cue, diag, aimAngleDeg)
        return DebugScan(diag.rejects, diag.acceptedPts, diag.summary, diag.ballRpx)
    }

    /**
     * Logika deteksi. [diag] hanya mengamati. [aimAngleDeg] (opsional, konvensi layar: 0 = kanan,
     * 90 = bawah) dipakai untuk relaksasi dekat-sinar dan penandaan log; null = perilaku asli.
     */
    private fun runDetect(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        table: TableRegion,
        cue: CueBallState,
        diag: DiagLog?,
        aimAngleDeg: Float? = null
    ): TargetBallResult {
        val roiL = max(0, (table.left * width).toInt())
        val roiT = max(0, (table.top * height).toInt())
        val roiR = min(width, (table.right * width).toInt())
        val roiB = min(height, (table.bottom * height).toInt())
        if (width <= 0 || height <= 0 || roiR - roiL < 64 || roiB - roiT < 64) {
            return emptyResult(0f)
        }

        val tableW = (roiR - roiL).toFloat()
        val ballR = BALL_TABLE_FRACTION * tableW
        val rc = ballR / STEP
        val gw = (roiR - roiL) / STEP
        val gh = (roiB - roiT) / STEP
        val radiusRel = ballR / width
        if (diag != null) diag.ballRpx = ballR

        // Arah sinar bidik (piksel frame). Tanpa stik terbaca -> tidak ada relaksasi / penandaan.
        val aimOn = aimAngleDeg != null
        val aimRad = if (aimAngleDeg != null) Math.toRadians(aimAngleDeg.toDouble()) else 0.0
        val aimDx = if (aimOn) cos(aimRad).toFloat() else 0f
        val aimDy = if (aimOn) sin(aimRad).toFloat() else 0f
        if (diag != null) {
            diag.aimActive = aimOn
            diag.aimCueX = cue.x * width
            diag.aimCueY = cue.y * height
            diag.aimDx = aimDx
            diag.aimDy = aimDy
        }

        if (rc < 2.5f || gw < 16 || gh < 16) {
            diagExit(diag, "grid terlalu kecil rc=${f2(rc)} gw=$gw gh=$gh")
            return emptyResult(radiusRel)
        }

        // ---- 1. HSV grid ROI ----
        val cells = gw * gh
        val hsvGrid = IntArray(cells)
        for (gy in 0 until gh) {
            val y = roiT + gy * STEP
            for (gx in 0 until gw) {
                val x = roiL + gx * STEP
                hsvGrid[gy * gw + gx] = readHsv(buf, y * rowStride + x * pixelStride)
            }
        }

        // ---- 2. Hue kain = modus hue (jendela +-3 derajat) ----
        val hist = IntArray(360)
        for (p in hsvGrid) {
            if (p < 0) continue
            val s = (p shr 8) and 0xFF
            val v = p and 0xFF
            if (s >= CLOTH_SAT_MIN && v >= CLOTH_VAL_MIN) hist[p shr 16]++
        }
        var clothHue = -1
        var bestSum = 0
        for (i in 0 until 360) {
            var sum = 0
            for (k in -3..3) sum += hist[(i + k + 360) % 360]
            if (sum > bestSum) {
                bestSum = sum
                clothHue = i
            }
        }
        if (clothHue < 0 || bestSum < cells / 4) {
            diagExit(diag, "hue kain tidak jelas clothHue=$clothHue bestSum=$bestSum cells/4=${cells / 4}")
            return emptyResult(radiusRel)
        }

        // ---- Foreground = bukan kain ----
        val fg = BooleanArray(cells)
        var fgCount = 0
        for (i in 0 until cells) {
            val p = hsvGrid[i]
            if (p < 0) continue
            if (!isCloth(p shr 16, (p shr 8) and 0xFF, p and 0xFF, clothHue)) {
                fg[i] = true
                fgCount++
            }
        }
        if (fgCount < 20 || fgCount > MAX_FG_FRACTION * cells) {
            diagExit(diag, "foreground di luar batas fg=$fgCount cells=$cells maks=${(MAX_FG_FRACTION * cells).toInt()}")
            return emptyResult(radiusRel)
        }

        // ---- 3. Voting lingkaran dari kontur ----
        val acc = IntArray(cells)
        var contourCount = 0
        for (y in 2 until gh - 2) {
            for (x in 2 until gw - 2) {
                val i = y * gw + x
                if (!fg[i]) continue
                if (fg[i - 1] && fg[i + 1] && fg[i - gw] && fg[i + gw]) continue
                var nx = 0f
                var ny = 0f
                for (dy in -2..2) {
                    val row = (y + dy) * gw + x
                    for (dx in -2..2) {
                        val sgn = if (fg[row + dx]) 1f else -1f
                        nx += sgn * dx
                        ny += sgn * dy
                    }
                }
                val nl = hypot(nx, ny)
                if (nl < 1e-3f) continue
                nx /= nl
                ny /= nl
                contourCount++
                for (k in VOTE_RADII) {
                    val cx = Math.round(x + nx * k * rc)
                    val cy = Math.round(y + ny * k * rc)
                    if (cx in 0 until gw && cy in 0 until gh) acc[cy * gw + cx]++
                }
            }
        }
        if (contourCount < 10 || contourCount > MAX_CONTOUR_CELLS) {
            diagExit(diag, "kontur di luar batas kontur=$contourCount maks=$MAX_CONTOUR_CELLS")
            return emptyResult(radiusRel)
        }

        val votes = IntArray(cells)
        for (y in 1 until gh - 1) {
            for (x in 1 until gw - 1) {
                var s = 0
                for (dy in -1..1) {
                    val row = (y + dy) * gw + x
                    s += acc[row - 1] + acc[row] + acc[row + 1]
                }
                votes[y * gw + x] = s
            }
        }

        val fullVotes = VOTE_RADII.size * 2f * PI.toFloat() * rc
        val vFrac = voteMinFraction.coerceIn(VOTE_MIN_FRACTION_LOW, VOTE_MIN_FRACTION)
        val voteMin = (vFrac * fullVotes).toInt()
        lastVoteMin = voteMin
        lastVoteMinFraction = vFrac
        // Batas suara lebih rendah KHUSUS sel dekat sinar bidik (bola yang dibidik tertutup cincin ghost +
        // garis game, jadi busur konturnya sedikit). Sel yang jauh dari sinar tetap memakai voteMin.
        val aimVoteOn = (aimOn || relaxEverywhere) && aimRelaxEnabled
        val aimVoteMin = min(
            voteMin,
            (aimVoteMinFraction.coerceIn(AIM_VOTE_MIN_FRACTION_LOW, vFrac) * fullVotes).toInt()
        )
        val aimCueXpx = cue.x * width
        val aimCueYpx = cue.y * height
        var aimVoteExtra = 0
        val candidates = ArrayList<Int>()
        for (i in 0 until cells) {
            val v = votes[i]
            if (v >= voteMin) {
                candidates.add(i)
            } else if (aimVoteOn && v >= aimVoteMin &&
                (relaxEverywhere || isNearAimPx(
                    aimCueXpx, aimCueYpx, aimDx, aimDy, ballR,
                    (roiL + (i % gw) * STEP).toFloat(), (roiT + (i / gw) * STEP).toFloat()
                ))
            ) {
                candidates.add(i)
                aimVoteExtra++
            }
        }
        if (candidates.isEmpty()) {
            if (diag != null) {
                var maxVotes = 0
                for (v in votes) if (v > maxVotes) maxVotes = v
                diagExit(diag, "tidak ada kandidat suara voteMin=$voteMin suaraTertinggi=$maxVotes")
            }
            return emptyResult(radiusRel)
        }
        val order = candidates.sortedByDescending { votes[it] }

        // ---- 4. NMS + verifikasi ----
        val scan = Scan(
            buf, width, height, rowStride, pixelStride,
            roiL, roiT, gw, gh, fg, clothHue, ballR, rc,
            cue.x * width, cue.y * height,
            floatArrayOf(
                roiL.toFloat(), roiT.toFloat(),
                roiR.toFloat(), roiT.toFloat(),
                roiL.toFloat(), roiB.toFloat(),
                roiR.toFloat(), roiB.toFloat(),
                (roiL + roiR) / 2f, roiT.toFloat(),
                (roiL + roiR) / 2f, roiB.toFloat()
            ),
            aimOn, aimDx, aimDy, voteMin
        )

        val sepCells = MIN_SEPARATION_DIAMETERS * 2f * rc
        val rejectSepCells = 0.5f * 2f * rc
        val acceptedGrid = ArrayList<Pt>()
        val rejectedGrid = ArrayList<Pt>()
        val accepted = ArrayList<Accepted>()
        var checks = 0
        var stopReason = "kandidat habis"
        // Skip "lewat-dekat" mati (debug) -> jumlah kandidat yang dicek membengkak, longgarkan batasnya.
        val maxChecks = if (skipNearRejectedEnabled) MAX_CHECKS else MAX_CHECKS * 3
        for (idx in order) {
            if (accepted.size >= MAX_BALLS || checks >= maxChecks) {
                stopReason = if (accepted.size >= MAX_BALLS) "MAX_BALLS" else "MAX_CHECKS"
                break
            }
            val gx = idx % gw
            val gy = idx / gw
            if (nearAny(acceptedGrid, gx.toFloat(), gy.toFloat(), sepCells)) {
                if (diag != null) diag.skipAcc++
                continue
            }
            if (skipNearRejectedEnabled && nearAny(rejectedGrid, gx.toFloat(), gy.toFloat(), rejectSepCells)) {
                if (diag != null) {
                    diag.add(
                        "lewat-dekat-ditolak",
                        "LEWAT dekat kandidat ditolak cand=(${roiL + gx * STEP},${roiT + gy * STEP}) " +
                            "suara=${(100f * votes[idx] / fullVotes).toInt()}%",
                        (roiL + gx * STEP).toFloat(),
                        (roiT + gy * STEP).toFloat(),
                        "skip"
                    )
                }
                continue
            }
            checks++
            val ball = verify(scan, gx, gy, votes[idx], fullVotes, diag)
            if (ball == null) {
                rejectedGrid.add(Pt(gx.toFloat(), gy.toFloat()))
            } else {
                acceptedGrid.add(Pt(gx.toFloat(), gy.toFloat()))
                accepted.add(ball)
            }
        }
        if (diag != null) {
            diag.summary.add("kandidat=${candidates.size} dicek=$checks voteMin=$voteMin berhenti=$stopReason diterima=${accepted.size}")
            diag.summary.add(
                "ditolak: " + (
                    if (diag.counts.isEmpty()) "-"
                    else diag.counts.entries.joinToString(" ") { "${it.key}=${it.value}" }
                    )
            )
            diag.summary.add(
                "voteMin=$voteMin (frac=${f2(vFrac)}, asli=${f2(VOTE_MIN_FRACTION)}) " +
                    "suara-dekat-sinar=${if (aimVoteOn) aimVoteMin.toString() else "-"} " +
                    "(frac=${f2(aimVoteMinFraction)}) " +
                    "lewat-dekat=${if (skipNearRejectedEnabled) "ON" else "OFF"} " +
                    "relaks-sinar=${if (!aimOn) "tak-ada-stik" else if (aimRelaxEnabled) "ON" else "OFF"}"
            )
            if (aimOn) {
                diag.summary.add(
                    "dekat-sinar=${diag.aimNearCount} kandidat-suara-rendah=$aimVoteExtra " +
                        "lolos-relaksasi=${accepted.count { it.relaxed }} " +
                        "lolos-suara-rendah=${accepted.count { it.lowVote }}"
                )
                if (diag.aimNear.isNotEmpty()) {
                    diag.summary.add("alasan dekat-sinar: " + diag.aimNear.joinToString("; "))
                }
                val lows = accepted.filter { it.lowVote }
                if (lows.isNotEmpty()) {
                    diag.summary.add(
                        "diterima via suara-rendah: " +
                            lows.joinToString("; ") { "(${it.x.toInt()},${it.y.toInt()}) s=${it.votePct}%" }
                    )
                }
            }
            for (a in accepted) diag.acceptedPts.add(Pair(a.x, a.y))
            flushDiag(
                diag,
                "roi=($roiL,$roiT)-($roiR,$roiB) ballR=${f2(ballR)}px clothHue=$clothHue " +
                    "fg=$fgCount/$cells kontur=$contourCount kandidat=${candidates.size} voteMin=$voteMin " +
                    "dicek=$checks lewat-dekat-diterima=${diag.skipAcc} berhenti=$stopReason " +
                    "diterima=${accepted.size} relaksasi=${accepted.count { it.relaxed }} " +
                    "frac=${f2(vFrac)} aimVote=${if (aimVoteOn) aimVoteMin.toString() else "-"} " +
                    "kandidat-suara-rendah=$aimVoteExtra lolos-suara-rendah=${accepted.count { it.lowVote }} " +
                    "lewat-dekat=${if (skipNearRejectedEnabled) "ON" else "OFF"} " +
                    "alasan-ditolak=${diag.counts}",
                accepted
            )
        }
        if (accepted.isEmpty()) return emptyResult(radiusRel)

        // ---- 5. Susun hasil: urut kiri ke kanan, ID internal 100 + index ----
        val sorted = accepted.sortedWith(compareBy({ it.x }, { it.y }))
        val balls = ArrayList<ShotGeometry.BallState>(sorted.size)
        val appearances = LinkedHashMap<Int, TargetBallAppearance>()
        var confSum = 0f
        for (i in sorted.indices) {
            val b = sorted[i]
            val id = ID_BASE + i
            balls.add(
                ShotGeometry.BallState(
                    number = id,
                    position = ShotGeometry.Vec2(b.x / width, b.y / height),
                    isPocketed = false
                )
            )
            appearances[id] = TargetBallAppearance(
                color = b.look.color,
                colorArgb = b.look.argb,
                pattern = b.look.pattern,
                whiteRatio = b.look.whiteRatio,
                confidence = b.confidence
            )
            confSum += b.confidence
        }
        return TargetBallResult(
            balls = balls,
            appearances = appearances,
            confidence = confSum / sorted.size,
            ballRadius = radiusRel
        )
    }

    // =====================================================================================
    // Verifikasi satu kandidat
    // =====================================================================================

    private fun verify(
        sc: Scan,
        gx: Int,
        gy: Int,
        voteCount: Int,
        fullVotes: Float,
        dl: DiagLog? = null
    ): Accepted? {
        val gw = sc.gw
        val gh = sc.gh
        val fg = sc.fg
        val rc = sc.rc
        val ballR = sc.ballR

        // Kandidat dekat sinar bidik (bola yang dibidik tertimpa overlay game) -> batas circ/radius/warna
        // dilonggarkan. Kandidat lain tetap memakai batas asli.
        val aimRelax = aimRelaxEnabled &&
            isNearAim(sc, (sc.roiL + gx * STEP).toFloat(), (sc.roiT + gy * STEP).toFloat())

        // Kepadatan foreground di kotak dalam
        val hs = max(1, Math.round(INNER_BOX_HALF * rc))
        var fgN = 0
        var tot = 0
        for (y in max(0, gy - hs)..min(gh - 1, gy + hs)) {
            for (x in max(0, gx - hs)..min(gw - 1, gx + hs)) {
                tot++
                if (fg[y * gw + x]) fgN++
            }
        }
        if (tot == 0) return null
        val fill = fgN.toFloat() / tot
        if (fill < MIN_INNER_FILL) {
            if (dl != null) {
                dl.add("fill", "TOLAK fill ${candTxt(sc, gx, gy, voteCount, fullVotes)} fill=${f2(fill)} min=${f2(MIN_INNER_FILL)}", (sc.roiL + gx * STEP).toFloat(), (sc.roiT + gy * STEP).toFloat(), "fill ${f2(fill)}")
            }
            return null
        }

        // Sinar radial: jarak ke tepi (foreground -> kain). -1 = terhalang / keluar grid.
        val hits = FloatArray(NRAYS)
        val maxD = RAY_MAX_FACTOR * rc
        for (k in 0 until NRAYS) {
            val dx = RAY_COS[k]
            val dy = RAY_SIN[k]
            var dd = 0.5f
            var hit = -1f
            while (dd <= maxD) {
                val cx = Math.round(gx + dx * dd)
                val cy = Math.round(gy + dy * dd)
                if (cx < 0 || cy < 0 || cx >= gw || cy >= gh) break
                if (!fg[cy * gw + cx]) {
                    hit = dd
                    break
                }
                dd += 0.5f
            }
            hits[k] = hit
        }
        var free = 0
        for (k in 0 until NRAYS) if (hits[k] >= 0f) free++
        if (free < MIN_FREE_RAYS) {
            if (dl != null) {
                // Sinar k=0 ke kanan, naik searah jarum jam (k=4 bawah, 8 kiri, 12 atas). X = terhalang foreground.
                val mask = StringBuilder()
                for (k in 0 until NRAYS) mask.append(if (hits[k] < 0f) 'X' else '.')
                dl.add("rays", "TOLAK free-rays ${candTxt(sc, gx, gy, voteCount, fullVotes)} bebas=$free/$NRAYS min=$MIN_FREE_RAYS sinar=$mask", (sc.roiL + gx * STEP).toFloat(), (sc.roiT + gy * STEP).toFloat(), "rays $free/$NRAYS")
            }
            return null
        }

        val tmp = FloatArray(free)
        var n = 0
        var inRange = 0
        var inRangeStrict = 0
        val strictMinEdge = MIN_RADIUS_FACTOR * ballR
        val strictMaxEdge = MAX_RADIUS_FACTOR * ballR
        val minEdge = (if (aimRelax) AIM_MIN_RADIUS_FACTOR else MIN_RADIUS_FACTOR) * ballR
        val maxEdge = (if (aimRelax) AIM_MAX_RADIUS_FACTOR else MAX_RADIUS_FACTOR) * ballR
        val minCirc = if (aimRelax) AIM_MIN_CIRCULARITY else MIN_CIRCULARITY
        for (k in 0 until NRAYS) {
            val h = hits[k]
            if (h < 0f) continue
            tmp[n++] = h
            val px = h * STEP
            if (px >= minEdge && px <= maxEdge) inRange++
            if (px >= strictMinEdge && px <= strictMaxEdge) inRangeStrict++
        }
        tmp.sort()
        val radiusPx = tmp[free / 2] * STEP
        if (radiusPx < minEdge || radiusPx > maxEdge) {
            if (dl != null) {
                dl.add("radius", "TOLAK radius ${candTxt(sc, gx, gy, voteCount, fullVotes)} rMedian=${f2(radiusPx)}px rentang=${f2(minEdge)}..${f2(maxEdge)} bebas=$free/$NRAYS", (sc.roiL + gx * STEP).toFloat(), (sc.roiT + gy * STEP).toFloat(), "radius ${f1(radiusPx)} (${f1(minEdge)}-${f1(maxEdge)})")
            }
            return null
        }
        val circularity = inRange.toFloat() / free
        if (circularity < minCirc) {
            if (dl != null) {
                dl.add("circ", "TOLAK circularity ${candTxt(sc, gx, gy, voteCount, fullVotes)} circ=${f2(circularity)} min=${f2(minCirc)} bebas=$free/$NRAYS", (sc.roiL + gx * STEP).toFloat(), (sc.roiT + gy * STEP).toFloat(), "circ ${f2(circularity)}")
            }
            return null
        }
        // Lolos hanya karena batas dilonggarkan? (dipakai untuk log "lolos-relaksasi")
        var relaxUsed = false
        if (aimRelax) {
            val strictRadiusOk = radiusPx >= strictMinEdge && radiusPx <= strictMaxEdge
            val strictCirc = inRangeStrict.toFloat() / free
            if (!strictRadiusOk || strictCirc < MIN_CIRCULARITY) relaxUsed = true
        }

        // Haluskan pusat dari pasangan sinar berlawanan (k dan k + NRAYS/2).
        // Pusat sebenarnya bergeser s dari kandidat: s.d_k = (h_{k+8} - h_k) / 2.
        var sx = 0f
        var sy = 0f
        var pairs = 0
        val half = NRAYS / 2
        for (k in 0 until half) {
            val h1 = hits[k]
            val h2 = hits[k + half]
            if (h1 < 0f || h2 < 0f) continue
            val m = (h2 - h1) / 2f
            sx += m * RAY_COS[k]
            sy += m * RAY_SIN[k]
            pairs++
        }
        if (pairs >= 3) {
            sx *= 2f / pairs
            sy *= 2f / pairs
            val len = hypot(sx, sy)
            val cap = 0.5f * rc
            if (len > cap) {
                sx *= cap / len
                sy *= cap / len
            }
        } else {
            sx = 0f
            sy = 0f
        }
        val cxp = sc.roiL + (gx + sx) * STEP
        val cyp = sc.roiT + (gy + sy) * STEP

        // Filter pocket (4 sudut + 2 tengah sisi)
        val pocketR = POCKET_REJECT_RADII * ballR
        var i = 0
        while (i < sc.pockets.size) {
            val dPocket = hypot(cxp - sc.pockets[i], cyp - sc.pockets[i + 1])
            if (dPocket < pocketR) {
                if (dl != null) {
                    dl.add("pocket", "TOLAK pocket ctr=(${f1(cxp)},${f1(cyp)}) jarak=${f1(dPocket)}px batas=${f1(pocketR)}px", cxp, cyp, "pocket")
                }
                return null
            }
            i += 2
        }

        // Zona pengecualian cue ball
        val dCue = hypot(cxp - sc.cueX, cyp - sc.cueY)
        if (dCue < CUE_EXCLUSION_DIAMETERS * 2f * ballR) {
            if (dl != null) {
                dl.add("cue", "TOLAK cue ctr=(${f1(cxp)},${f1(cyp)}) jarak=${f1(dCue)}px batas=${f1(CUE_EXCLUSION_DIAMETERS * 2f * ballR)}px", cxp, cyp, "cue")
            }
            return null
        }

        // Warna dan pola
        val look = analyzeLook(sc, cxp, cyp, dl, aimRelax) ?: return null

        val voteFrac = min(1f, voteCount / fullVotes)
        val fillN = ((fill - FILL_CONF_BASE) / (1f - FILL_CONF_BASE)).coerceIn(0f, 1f)
        val conf = (0.5f * voteFrac + 0.3f * circularity + 0.2f * fillN).coerceIn(0f, 1f)
        return Accepted(
            cxp, cyp, conf, look,
            relaxUsed || look.colorRelaxed,
            voteCount < sc.voteMin,
            (100f * voteCount / fullVotes).toInt()
        )
    }

    // =====================================================================================
    // DETEKTOR HOUGH RADIUS TETAP (gradien). Kandidat utama; detektor kontur di atas jadi cadangan.
    //
    // Kenapa: detektor kontur memakai batas foreground-vs-kain, jadi bola yang berhimpitan (rack)
    // menyatu jadi satu gumpalan dan tepi di antara bola hilang. Di sini tepi diambil dari gradien
    // luma, termasuk garis gelap tipis di antara bola, lalu tiap tepi memberi suara ke pusat sejauh
    // radius bola (diketahui dari lebar meja). Bola yang berhimpitan tetap menghasilkan puncak sendiri-sendiri.
    //
    // Alur: luma ROI -> Sobel + voting (radius R-1, R, R+1, kedua arah gradien) -> jumlah 3x3 -> puncak lokal
    // -> NMS (1,45R) -> uji cincin (sinar radial yang punya tepi) -> klasifikasi warna/pola (analyzeLook,
    // yang juga menolak cincin kosong seperti ghost ring) -> filter bola putih / poket / tepi.
    // Resolusi penuh frame (tidak setengah). Hanya membaca buffer.
    // =====================================================================================

    private const val H_EDGE_MIN = 70             // ambang |gx|+|gy| (Sobel pada luma 0-255) untuk piksel tepi
    private const val H_PEAK_FRAC = 0.30f         // batas puncak = pecahan keliling lingkaran (2*pi*R)
    private const val H_MIN_SEP = 1.45f           // jarak minimum antar pusat (kali R); bola bersentuhan = 2R
    private const val H_FLAT_SKIP = 12            // |dx|+|dy| tengah di bawah ini = piksel rata, lewati Sobel
    private const val H_RING_RAYS = 24
    private const val H_RING_TOL = 2              // toleransi radius sinar (px)
    private const val H_RING_COV_MIN = 0.70f      // pecahan sinar yang wajib punya tepi radial
    private const val H_MAX_PEAKS = 160
    private const val H_CUE_EXCLUDE_RADII = 1.3f
    private const val H_POCKET_REJECT_RADII = 1.5f
    private const val H_MARGIN_RADII = 0.4f       // pusat bola minimal sejauh ini dari tepi ROI
    // Pada resolusi penuh, rasio putih cincin luar: solid 0,06-0,18, stripe 0,22-0,34 (diukur di rack nyata).
    private const val H_SOLID_WHITE_MAX = 0.19f
    private const val H_STRIPE_WHITE_MIN = 0.21f
    private const val H_EIGHT_NUMBER_MIN = 0.45f   // bola 8: lingkaran putih bernomor mengisi >= ini dari cakram 0,55R (lubang poket ~0,27)
    private const val H_BLACK_POCKET_RADII = 2.5f  // kandidat hitam harus sejauh ini dari poket
    private val H_COS = FloatArray(H_RING_RAYS) { cos(2.0 * PI * it / H_RING_RAYS).toFloat() }
    private val H_SIN = FloatArray(H_RING_RAYS) { sin(2.0 * PI * it / H_RING_RAYS).toFloat() }

    /** Ringkasan pemindaian Hough terakhir, untuk teks diagnostik. */
    @Volatile var lastHoughSummary = "-"

    // Buffer kerja dipakai ulang antar-pemanggilan (hindari alokasi ~5 MB per deteksi yang memicu GC dan patah-patah).
    private val houghLock = Any()
    private var hGray = IntArray(0)
    private var hAcc = IntArray(0)
    private var hTmp = IntArray(0)
    private var hSum = IntArray(0)

    fun detectHough(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        table: TableRegion,
        cue: CueBallState
    ): TargetBallResult = synchronized(houghLock) {
        detectHoughLocked(buf, width, height, rowStride, pixelStride, table, cue)
    }

    private fun detectHoughLocked(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        table: TableRegion,
        cue: CueBallState
    ): TargetBallResult {
        val t0 = System.nanoTime()
        val roiL = max(2, (table.left * width).toInt())
        val roiT = max(2, (table.top * height).toInt())
        val roiR = min(width - 2, (table.right * width).toInt())
        val roiB = min(height - 2, (table.bottom * height).toInt())
        val w = roiR - roiL
        val h = roiB - roiT
        if (width <= 0 || height <= 0 || w < 64 || h < 64) {
            lastHoughSummary = "ROI terlalu kecil"
            return emptyResult(0f)
        }
        val ballR = BALL_TABLE_FRACTION * w
        val radiusRel = ballR / width
        if (ballR < 4f) {
            lastHoughSummary = "radius bola terlalu kecil (${f1(ballR)}px)"
            return emptyResult(radiusRel)
        }
        val limit = buf.limit()

        // ---- 1. Luma ROI ----
        if (hGray.size != w * h) {
            hGray = IntArray(w * h)
            hAcc = IntArray(w * h)
            hTmp = IntArray(w * h)
            hSum = IntArray(w * h)
        }
        val gray = hGray
        for (y in 0 until h) {
            val rowBase = (roiT + y) * rowStride + roiL * pixelStride
            val o = y * w
            for (x in 0 until w) {
                val idx = rowBase + x * pixelStride
                if (idx < 0 || idx + 2 >= limit) continue
                val r = buf.get(idx).toInt() and 0xFF
                val g = buf.get(idx + 1).toInt() and 0xFF
                val b = buf.get(idx + 2).toInt() and 0xFF
                gray[o + x] = (r * 77 + g * 150 + b * 29) shr 8
            }
        }

        // ---- 2. Sobel + voting ke pusat ----
        val acc = hAcc
        java.util.Arrays.fill(acc, 0)
        val radii = floatArrayOf(ballR - 1f, ballR, ballR + 1f)
        var edgeCount = 0
        for (y in 1 until h - 1) {
            val o = y * w
            for (x in 1 until w - 1) {
                val i = o + x
                // Jalur cepat: daerah rata (kain) dilewati sebelum menghitung Sobel penuh.
                if (abs(gray[i + 1] - gray[i - 1]) + abs(gray[i + w] - gray[i - w]) < H_FLAT_SKIP) continue
                val gx = (gray[i - w + 1] + 2 * gray[i + 1] + gray[i + w + 1]) -
                    (gray[i - w - 1] + 2 * gray[i - 1] + gray[i + w - 1])
                val gy = (gray[i + w - 1] + 2 * gray[i + w] + gray[i + w + 1]) -
                    (gray[i - w - 1] + 2 * gray[i - w] + gray[i - w + 1])
                if (abs(gx) + abs(gy) <= H_EDGE_MIN) continue
                edgeCount++
                val inv = (1.0 / Math.sqrt((gx * gx + gy * gy).toDouble())).toFloat()
                val ux = gx * inv
                val uy = gy * inv
                for (rr in radii) {
                    val dx = ux * rr
                    val dy = uy * rr
                    var cx = Math.round(x + dx)
                    var cy = Math.round(y + dy)
                    if (cx in 0 until w && cy in 0 until h) acc[cy * w + cx]++
                    cx = Math.round(x - dx)
                    cy = Math.round(y - dy)
                    if (cx in 0 until w && cy in 0 until h) acc[cy * w + cx]++
                }
            }
        }

        // ---- 3. Jumlah 3x3 (pemisah) ----
        val tmp = hTmp
        for (y in 0 until h) {
            val o = y * w
            for (x in 1 until w - 1) tmp[o + x] = acc[o + x - 1] + acc[o + x] + acc[o + x + 1]
        }
        val sum = hSum
        java.util.Arrays.fill(sum, 0)
        for (y in 1 until h - 1) {
            val o = y * w
            for (x in 1 until w - 1) sum[o + x] = tmp[o + x - w] + tmp[o + x] + tmp[o + x + w]
        }

        // ---- 4. Puncak lokal (jendela 5x5) di atas batas ----
        val peakThr = (H_PEAK_FRAC * 2f * PI.toFloat() * ballR).toInt().coerceAtLeast(8)
        val peaks = ArrayList<IntArray>()
        for (y in 2 until h - 2) {
            for (x in 2 until w - 2) {
                val v = sum[y * w + x]
                if (v < peakThr) continue
                var isMax = true
                loop@ for (dy in -2..2) {
                    for (dx in -2..2) {
                        if (sum[(y + dy) * w + x + dx] > v) {
                            isMax = false
                            break@loop
                        }
                    }
                }
                if (isMax) peaks.add(intArrayOf(x, y, v))
            }
        }
        peaks.sortByDescending { it[2] }

        // ---- 5. NMS + uji cincin ----
        val minSep = H_MIN_SEP * ballR
        val kept = ArrayList<IntArray>()
        val covs = ArrayList<Float>()
        var checked = 0
        for (pk in peaks) {
            if (checked >= H_MAX_PEAKS) break
            var close = false
            for (k in kept) {
                if (hypot((pk[0] - k[0]).toDouble(), (pk[1] - k[1]).toDouble()) < minSep) {
                    close = true
                    break
                }
            }
            if (close) continue
            checked++
            val cov = ringCoverage(gray, w, h, pk[0], pk[1], ballR)
            if (cov < H_RING_COV_MIN) continue
            kept.add(pk)
            covs.add(cov)
        }

        // ---- 6. Hue kain (modus hue, jendela +-3 derajat), sampel setiap 3 px ----
        val hist = IntArray(360)
        var sampled = 0
        for (y in 0 until h step 3) {
            for (x in 0 until w step 3) {
                val p = readHsv(buf, (roiT + y) * rowStride + (roiL + x) * pixelStride)
                if (p < 0) continue
                sampled++
                val s = (p shr 8) and 0xFF
                val v = p and 0xFF
                if (s >= CLOTH_SAT_MIN && v >= CLOTH_VAL_MIN) hist[p shr 16]++
            }
        }
        var clothHue = -1
        var bestSum = 0
        for (i in 0 until 360) {
            var s3 = 0
            for (k in -3..3) s3 += hist[(i + k + 360) % 360]
            if (s3 > bestSum) {
                bestSum = s3
                clothHue = i
            }
        }
        if (clothHue < 0 || bestSum < sampled / 4) {
            lastHoughSummary = "hue kain tidak jelas"
            return emptyResult(radiusRel)
        }

        // ---- 7. Filter + klasifikasi warna/pola ----
        val scan = Scan(
            buf, width, height, rowStride, pixelStride, roiL, roiT, 0, 0, BooleanArray(0),
            clothHue, ballR, 1f, cue.x * width, cue.y * height, FloatArray(0), false, 0f, 0f, 0
        )
        val cueX = cue.x * width
        val cueY = cue.y * height
        val midX = (roiL + roiR) * 0.5f
        val pocketX = floatArrayOf(roiL.toFloat(), midX, roiR.toFloat(), roiL.toFloat(), midX, roiR.toFloat())
        val pocketY = floatArrayOf(roiT.toFloat(), roiT.toFloat(), roiT.toFloat(), roiB.toFloat(), roiB.toFloat(), roiB.toFloat())
        val cueRej = H_CUE_EXCLUDE_RADII * ballR
        val pocketRej = H_POCKET_REJECT_RADII * ballR
        val margin = H_MARGIN_RADII * ballR
        val fullVotes = 2f * PI.toFloat() * ballR
        val accepted = ArrayList<Accepted>()
        var nearCue = 0
        var nearPocket = 0
        var nearEdge = 0
        var noLook = 0
        for (idx in kept.indices) {
            val pk = kept[idx]
            val fx = (roiL + pk[0]).toFloat()
            val fy = (roiT + pk[1]).toFloat()
            if (pk[0] < margin || pk[1] < margin || pk[0] > w - margin || pk[1] > h - margin) {
                nearEdge++
                continue
            }
            if (hypot((fx - cueX).toDouble(), (fy - cueY).toDouble()) < cueRej) {
                nearCue++
                continue
            }
            var inPocket = false
            for (p in 0 until 6) {
                if (hypot((fx - pocketX[p]).toDouble(), (fy - pocketY[p]).toDouble()) < pocketRej) {
                    inPocket = true
                    break
                }
            }
            if (inPocket) {
                nearPocket++
                continue
            }
            val look = analyzeLook(scan, fx, fy, null, true, H_STRIPE_WHITE_MIN, H_SOLID_WHITE_MAX)
            if (look == null) {
                noLook++
                continue
            }
            if (look.color == TargetBallColor.BLACK) {
                // Lubang poket juga hitam. Bola 8 kadang menghadapkan nomornya ke belakang (hitam polos), jadi
                // yang dipakai hanya jarak ke poket: kandidat hitam dekat poket ditolak, di tengah meja diterima.
                // Dekat poket (< 2,5R) tetap boleh kalau lingkaran putih bernomornya terlihat jelas.
                var nearP = false
                for (p in 0 until 6) {
                    if (hypot((fx - pocketX[p]).toDouble(), (fy - pocketY[p]).toDouble()) < H_BLACK_POCKET_RADII * ballR) nearP = true
                }
                if (nearP && !blackHasNumber(scan, fx, fy)) {
                    nearPocket++
                    continue
                }
            }
            val conf = (0.5f * covs[idx] + 0.5f * min(1f, pk[2] / fullVotes)).coerceIn(0.3f, 1f)
            accepted.add(Accepted(fx, fy, conf, look))
        }
        if (accepted.size > MAX_BALLS) {
            accepted.sortByDescending { it.confidence }
            while (accepted.size > MAX_BALLS) accepted.removeAt(accepted.size - 1)
        }
        val ms = (System.nanoTime() - t0) / 1_000_000L
        lastHoughSummary = "H tepi=$edgeCount puncak=${peaks.size} bulat=${kept.size} " +
            "ditolak(putih=$nearCue poket=$nearPocket tepi=$nearEdge warna=$noLook) bola=${accepted.size} ${ms}ms"
        if (accepted.isEmpty()) return emptyResult(radiusRel)

        // ---- 8. Susun hasil: urut kiri ke kanan, ID internal 100 + index ----
        val sorted = accepted.sortedWith(compareBy({ it.x }, { it.y }))
        val balls = ArrayList<ShotGeometry.BallState>(sorted.size)
        val appearances = LinkedHashMap<Int, TargetBallAppearance>()
        var confSum = 0f
        for (i in sorted.indices) {
            val b = sorted[i]
            val id = ID_BASE + i
            balls.add(
                ShotGeometry.BallState(
                    number = id,
                    position = ShotGeometry.Vec2(b.x / width, b.y / height),
                    isPocketed = false
                )
            )
            appearances[id] = TargetBallAppearance(
                color = b.look.color,
                colorArgb = b.look.argb,
                pattern = b.look.pattern,
                whiteRatio = b.look.whiteRatio,
                confidence = b.confidence
            )
            confSum += b.confidence
        }
        return TargetBallResult(
            balls = balls,
            appearances = appearances,
            confidence = confSum / sorted.size,
            ballRadius = radiusRel
        )
    }

    /** Bola 8 punya lingkaran putih bernomor di tengah; lubang poket (hitam polos) tidak. */
    private fun blackHasNumber(sc: Scan, cx: Float, cy: Float): Boolean {
        val r = (0.55f * sc.ballR).toInt().coerceAtLeast(2)
        val icx = Math.round(cx)
        val icy = Math.round(cy)
        var white = 0
        var total = 0
        for (dy in -r..r) {
            for (dx in -r..r) {
                if (dx * dx + dy * dy > r * r) continue
                val p = readHsv(sc.buf, (icy + dy) * sc.rowStride + (icx + dx) * sc.pixelStride)
                if (p < 0) continue
                total++
                if (classify(p shr 16, (p shr 8) and 0xFF, p and 0xFF, sc.clothHue) == C_WHITE) white++
            }
        }
        return total > 0 && white.toFloat() / total >= H_EIGHT_NUMBER_MIN
    }

    /** Pecahan sinar radial (dari pusat) yang menemukan tepi searah radial pada radius r +- toleransi. */
    private fun ringCoverage(gray: IntArray, w: Int, h: Int, cx: Int, cy: Int, r: Float): Float {
        var hit = 0
        for (k in 0 until H_RING_RAYS) {
            val ca = H_COS[k]
            val sa = H_SIN[k]
            var ok = false
            for (dr in -H_RING_TOL..H_RING_TOL) {
                val x = Math.round(cx + (r + dr) * ca)
                val y = Math.round(cy + (r + dr) * sa)
                if (x < 1 || y < 1 || x >= w - 1 || y >= h - 1) continue
                val i = y * w + x
                val gx = (gray[i - w + 1] + 2 * gray[i + 1] + gray[i + w + 1]) -
                    (gray[i - w - 1] + 2 * gray[i - 1] + gray[i + w - 1])
                val gy = (gray[i + w - 1] + 2 * gray[i + w] + gray[i + w + 1]) -
                    (gray[i - w - 1] + 2 * gray[i - w] + gray[i - w + 1])
                if (abs(gx) + abs(gy) > H_EDGE_MIN) {
                    val g = Math.sqrt((gx * gx + gy * gy).toDouble()).toFloat() + 1e-6f
                    if (abs((gx * ca + gy * sa) / g) > 0.6f) {
                        ok = true
                        break
                    }
                }
            }
            if (ok) hit++
        }
        return hit.toFloat() / H_RING_RAYS
    }

    // =====================================================================================
    // Warna dan pola dari distribusi piksel
    // =====================================================================================

    private fun analyzeLook(
        sc: Scan,
        cxp: Float,
        cyp: Float,
        dl: DiagLog? = null,
        relaxColor: Boolean = false,
        stripeMin: Float = STRIPE_WHITE_MIN,
        solidMax: Float = SOLID_WHITE_MAX
    ): Look? {
        val ballR = sc.ballR
        val ix = Math.round(cxp)
        val iy = Math.round(cyp)
        val ringOuter = 1.35f * ballR
        val ri = Math.ceil(ringOuter.toDouble()).toInt()
        if (ix - ri < 0 || iy - ri < 0 || ix + ri >= sc.width || iy + ri >= sc.height) {
            if (dl != null) dl.add("look-tepi-frame", "TOLAK look-tepi-frame ctr=($ix,$iy)", ix.toFloat(), iy.toFloat(), "look-tepi")
            return null
        }

        val limit = sc.buf.limit()
        val bodyR2 = (BODY_RADIUS * ballR) * (BODY_RADIUS * ballR)
        val diskR2 = (DISK_RADIUS * ballR) * (DISK_RADIUS * ballR)
        val outerIn2 = (OUTER_INNER_RADIUS * ballR) * (OUTER_INNER_RADIUS * ballR)
        val ringIn2 = (1.15f * ballR) * (1.15f * ballR)
        val ringOut2 = ringOuter * ringOuter

        val counts = IntArray(N_CLASSES)
        val sumR = IntArray(N_CLASSES)
        val sumG = IntArray(N_CLASSES)
        val sumB = IntArray(N_CLASSES)
        var bodyTotal = 0
        var bodyVSum = 0L
        var outerTotal = 0
        var outerWhite = 0
        var ringTotal = 0
        var ringVSum = 0L

        for (dy in -ri..ri) {
            for (dx in -ri..ri) {
                val d2 = (dx * dx + dy * dy).toFloat()
                if (d2 > ringOut2) continue
                val idx = (iy + dy) * sc.rowStride + (ix + dx) * sc.pixelStride
                if (idx < 0 || idx + 2 >= limit) continue
                val r = sc.buf.get(idx).toInt() and 0xFF
                val g = sc.buf.get(idx + 1).toInt() and 0xFF
                val b = sc.buf.get(idx + 2).toInt() and 0xFF
                val p = packHsv(r, g, b)
                val h = p shr 16
                val s = (p shr 8) and 0xFF
                val v = p and 0xFF

                if (d2 >= ringIn2) {
                    ringTotal++
                    ringVSum += v
                    continue
                }
                if (d2 > diskR2) continue

                val cls = classify(h, s, v, sc.clothHue)
                if (d2 >= outerIn2) {
                    outerTotal++
                    if (cls == C_WHITE) outerWhite++
                }
                if (d2 <= bodyR2) {
                    bodyTotal++
                    bodyVSum += v
                    counts[cls]++
                    sumR[cls] += r
                    sumG[cls] += g
                    sumB[cls] += b
                }
            }
        }
        if (bodyTotal < 20) {
            if (dl != null) dl.add("look-body-kecil", "TOLAK look-body-kecil ctr=($ix,$iy) body=$bodyTotal min=20", ix.toFloat(), iy.toFloat(), "look-body $bodyTotal")
            return null
        }
        val bodyF = bodyTotal.toFloat()

        // Warna dominan
        var colorCls = -1
        var colorRelaxed = false
        val colorMin = if (relaxColor) AIM_COLOR_MIN_FRACTION else COLOR_MIN_FRACTION
        val blackF = counts[C_BLACK] / bodyF
        val whiteF = counts[C_WHITE] / bodyF
        var coloredF = 0f
        for (c in C_RED..C_MAROON) coloredF += counts[c] / bodyF
        val eightBall = blackF >= EIGHT_BLACK_MIN && whiteF >= EIGHT_WHITE_MIN && coloredF < EIGHT_COLORED_MAX
        if (blackF >= BLACK_BODY_MIN || eightBall) {
            colorCls = C_BLACK
        } else {
            var bestCount = 0
            for (c in C_RED..C_MAROON) {
                if (counts[c] > bestCount) {
                    bestCount = counts[c]
                    colorCls = c
                }
            }
            // Tidak ada bukti warna bola (mis. glare / putih saja): bukan bola.
            if (colorCls < 0 || bestCount / bodyF < colorMin) {
                if (dl != null) {
                    dl.add(
                        "look-warna",
                        "TOLAK look-warna ctr=($ix,$iy) terbaik=${if (colorCls >= 0) toColor(colorCls).name else "-"} " +
                            "${pct(bestCount / bodyF)}% min=${pct(colorMin)}% | " +
                            "merah=${pct(counts[C_RED] / bodyF)}% maroon=${pct(counts[C_MAROON] / bodyF)}% " +
                            "putih=${pct(counts[C_WHITE] / bodyF)}% hitam=${pct(counts[C_BLACK] / bodyF)}% " +
                            "kain=${pct(counts[C_CLOTH] / bodyF)}% lain=${pct(counts[C_OTHER] / bodyF)}%",
                        ix.toFloat(),
                        iy.toFloat(),
                        "look-warna ${pct(bestCount / bodyF)}%"
                    )
                }
                return null
            }
            // Lolos hanya karena batas warna dekat-sinar yang lebih longgar (untuk log).
            if (bestCount / bodyF < COLOR_MIN_FRACTION) colorRelaxed = true
        }

        // Bayangan / area gelap: bola hitam harus punya tepi yang jelas terhadap kain di sekitarnya.
        // Bola 8 (ada putih besar) dilewati: bayangan tidak punya putih.
        if (colorCls == C_BLACK && !eightBall) {
            if (ringTotal < 10) {
                if (dl != null) dl.add("look-hitam-ring", "TOLAK look-hitam-ring ctr=($ix,$iy) ring=$ringTotal min=10", ix.toFloat(), iy.toFloat(), "hitam-ring $ringTotal")
                return null
            }
            val bodyMeanV = bodyVSum.toFloat() / bodyTotal
            val ringMeanV = ringVSum.toFloat() / ringTotal
            if (ringMeanV - bodyMeanV < SHADOW_STEP_MIN) {
                if (dl != null) {
                    dl.add("look-hitam-bayangan", "TOLAK look-hitam-bayangan ctr=($ix,$iy) selisihV=${f1(ringMeanV - bodyMeanV)} min=$SHADOW_STEP_MIN", ix.toFloat(), iy.toFloat(), "hitam-bayangan ${f1(ringMeanV - bodyMeanV)}")
                }
                return null
            }
        }

        val n = counts[colorCls]
        val argb = (0xFF shl 24) or
            ((sumR[colorCls] / n) shl 16) or
            ((sumG[colorCls] / n) shl 8) or
            (sumB[colorCls] / n)

        // Solid vs Stripe: putih di cincin luar (nomor bola ada di tengah, jadi tidak ikut terhitung)
        val whiteRatio = if (outerTotal > 0) outerWhite.toFloat() / outerTotal else 0f
        val otherF = counts[C_OTHER] / bodyF
        val pattern = when {
            colorCls != C_BLACK && otherF > UNKNOWN_FRACTION_MAX -> TargetBallPattern.UNKNOWN
            whiteRatio >= stripeMin -> TargetBallPattern.STRIPE
            whiteRatio <= solidMax -> TargetBallPattern.SOLID
            else -> TargetBallPattern.UNKNOWN
        }

        return Look(toColor(colorCls), argb, pattern, whiteRatio, colorRelaxed)
    }

    // =====================================================================================
    // Util
    // =====================================================================================

    private fun toColor(cls: Int): TargetBallColor = when (cls) {
        C_RED -> TargetBallColor.RED
        C_ORANGE -> TargetBallColor.ORANGE
        C_YELLOW -> TargetBallColor.YELLOW
        C_GREEN -> TargetBallColor.GREEN
        C_BLUE -> TargetBallColor.BLUE
        C_PURPLE -> TargetBallColor.PURPLE
        C_MAROON -> TargetBallColor.MAROON
        C_BLACK -> TargetBallColor.BLACK
        else -> TargetBallColor.UNKNOWN
    }

    /**
     * Klasifikasi satu piksel (H 0-359, S 0-100, V 0-100).
     * Merah vs maroon dibedakan lewat Value: merah V > 45, maroon V 10-45.
     */
    private fun classify(h: Int, s: Int, v: Int, clothHue: Int): Int {
        if (isCloth(h, s, v, clothHue)) return C_CLOTH
        if (v <= BLACK_V_MAX) return C_BLACK
        if (s <= WHITE_S_MAX && v >= WHITE_V_MIN) return C_WHITE
        if (h <= 12 || h >= 345) {
            if (s >= 45 && v > 45) return C_RED
            if (s >= 30 && v in 10..45) return C_MAROON
            return C_OTHER
        }
        if (h in 13..38 && s >= 45 && v >= 30) return C_ORANGE
        if (h in 39..65 && s >= 40 && v >= 35) return C_YELLOW
        if (h in 70..165 && s >= 35 && v >= 20) return C_GREEN
        if (h in 190..250 && s >= 40 && v >= 20) return C_BLUE
        if (h in 255..300 && s >= 35 && v >= 20) return C_PURPLE
        return C_OTHER
    }

    private fun isCloth(h: Int, s: Int, v: Int, clothHue: Int): Boolean {
        return hueDist(h, clothHue) <= CLOTH_HUE_TOL && s >= CLOTH_SAT_MIN && v >= CLOTH_VAL_MIN
    }

    private fun hueDist(a: Int, b: Int): Int {
        val d = abs(a - b)
        return if (d > 180) 360 - d else d
    }

    private fun readHsv(buf: ByteBuffer, idx: Int): Int {
        if (idx < 0 || idx + 2 >= buf.limit()) return -1
        val r = buf.get(idx).toInt() and 0xFF
        val g = buf.get(idx + 1).toInt() and 0xFF
        val b = buf.get(idx + 2).toInt() and 0xFF
        return packHsv(r, g, b)
    }

    /** Kemas HSV integer: (H shl 16) or (S shl 8) or V. Selalu >= 0. */
    private fun packHsv(r: Int, g: Int, b: Int): Int {
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val d = mx - mn
        val v = mx * 100 / 255
        val s = if (mx == 0) 0 else d * 100 / mx
        var h = 0
        if (d != 0) {
            h = when (mx) {
                r -> (g - b) * 60 / d
                g -> 120 + (b - r) * 60 / d
                else -> 240 + (r - g) * 60 / d
            }
            if (h < 0) h += 360
            if (h >= 360) h -= 360
        }
        return (h shl 16) or (s shl 8) or v
    }

    /** Titik (piksel frame) berada di depan bola putih dan dekat sinar bidik (jarak tegak lurus <= 2,5R). */
    private fun isNearAimPx(
        cueX: Float,
        cueY: Float,
        dx: Float,
        dy: Float,
        ballR: Float,
        x: Float,
        y: Float
    ): Boolean {
        val vx = x - cueX
        val vy = y - cueY
        val proj = vx * dx + vy * dy
        if (proj <= ballR) return false
        val perp = abs(vx * dy - vy * dx)
        return perp <= AIM_NEAR_PERP_RADII * ballR
    }

    private fun isNearAim(sc: Scan, x: Float, y: Float): Boolean {
        if (relaxEverywhere) return true
        if (!sc.aimActive) return false
        return isNearAimPx(sc.cueX, sc.cueY, sc.aimDx, sc.aimDy, sc.ballR, x, y)
    }

    private fun nearAny(list: List<Pt>, x: Float, y: Float, minDist: Float): Boolean {
        val m2 = minDist * minDist
        for (p in list) {
            val dx = p.x - x
            val dy = p.y - y
            if (dx * dx + dy * dy < m2) return true
        }
        return false
    }

    // ---- Helper log ----

    private fun f1(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)

    private fun f2(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)

    private fun pct(v: Float): Int = (v * 100f).toInt()

    private fun candTxt(sc: Scan, gx: Int, gy: Int, voteCount: Int, fullVotes: Float): String =
        "cand=(${sc.roiL + gx * STEP},${sc.roiT + gy * STEP}) suara=${(100f * voteCount / fullVotes).toInt()}%"

    private fun diagExit(dl: DiagLog?, reason: String) {
        if (dl == null) return
        dl.summary.add("EXIT $reason")
        flushDiag(dl, "EXIT $reason", null)
    }

    private fun flushDiag(dl: DiagLog, head: String, accepted: List<Accepted>?) {
        if (!dl.toLogcat) return
        lastDiagMs = System.nanoTime() / 1_000_000L
        diagLine("==== target-detect $head")
        if (accepted != null) {
            val sb = StringBuilder()
            for (a in accepted.sortedWith(compareBy({ it.x }, { it.y }))) {
                sb.append(" (").append(a.x.toInt()).append(',').append(a.y.toInt()).append(')')
                    .append(a.look.color.name.substring(0, 3)).append('/')
                    .append(a.look.pattern.name.substring(0, 1))
            }
            diagLine("DITERIMA${sb}")
        }
        for (line in dl.lines) diagLine(line)
    }

    private fun diagLine(msg: String) {
        try {
            Log.d(LOG_TAG, msg)
        } catch (_: RuntimeException) {
            // lingkungan tanpa android.util.Log (mis. unit test JVM): abaikan
        }
    }

    private fun emptyResult(radiusRel: Float): TargetBallResult {
        return TargetBallResult(
            balls = emptyList(),
            appearances = emptyMap(),
            confidence = 0f,
            ballRadius = radiusRel
        )
    }
}
