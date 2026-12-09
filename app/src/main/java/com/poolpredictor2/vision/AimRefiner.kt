package com.poolpredictor2.vision

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Memperhalus sudut bidik memakai GARIS PUTIH PANDUAN bawaan game (dari bola putih ke ring).
 *
 * Kenapa: sudut dari stik (histogram) meleset sampai +-1,5 derajat. Di jarak 700 px itu
 * +-18 px, hampir setengah diameter bola, sehingga ghost ball dan arah bola target salah
 * jauh. Garis putih bawaan game lurus dan panjang, jadi sudutnya bisa diukur sampai ~0,1 derajat.
 *
 * Cara: untuk tiap sudut kandidat, hitung berapa piksel putih yang berjalan menyambung dari
 * bola putih sepanjang sinar itu. Sudut dengan garis putih terpanjang adalah arah bidik.
 *
 * PENTING: garis cue milik overlay sendiri TIDAK boleh putih, karena overlay ikut tertangkap
 * capture layar dan akan dianggap garis game (umpan balik, sudutnya macet di nilai lama).
 */
object AimRefiner {

    private const val WHITE_MIN = 180          // kanal terendah (R,G,B) minimal segini
    private const val WHITE_SPREAD = 70        // selisih kanal tertinggi - terendah maksimal segini
    private const val GAP_LIMIT = 6            // putus lebih dari ini = garis berakhir
    // Garis cue overlay (pink) ikut tertangkap dan menutupi awal garis putih game selama keduanya masih
    // berdekatan. Kalau garis game baru bergeser sedikit (1-2 derajat), bagian dekat bola putih tertutup
    // sampai sekitar 75-200 px, sehingga jalur "menyambung dari bola putih" gagal dan sudut basi terkunci.
    // Dengan hint stik, awal jalur boleh tertutup sampai sekian px; setelah piksel putih pertama, aturan
    // GAP_LIMIT biasa berlaku dan jalur tetap wajib menyambung >= MIN_HITS_WITH_HINT piksel.
    private const val START_GAP_MAX = 260
    private const val MIN_HITS_WITH_HINT = 60  // garis min ~60 px; yang lebih pendek biasanya tick/pantulan ring game, bukan garis bidik
    private const val MIN_HITS_GLOBAL = 60     // tanpa sudut stik: garis min ~60 px DAN harus unik
    private const val UNIQUE_EXCLUDE_DEG = 6.0 // puncak lain di luar +-6 derajat dianggap pesaing
    private const val WINDOW_DEG = 3.5
    private const val FINE_STEP_DEG = 0.1
    private const val GLOBAL_STEP_DEG = 1.0
    private const val CENTROID_SPAN_DEG = 1.0

    private class Frame(
        val buf: ByteBuffer,
        val width: Int,
        val height: Int,
        val rowStride: Int,
        val pixelStride: Int
    ) {
        fun isWhite(x: Int, y: Int): Boolean {
            if (x < 0 || y < 0 || x >= width || y >= height) return false
            val idx = y * rowStride + x * pixelStride
            val r = buf.get(idx).toInt() and 0xFF
            val g = buf.get(idx + 1).toInt() and 0xFF
            val b = buf.get(idx + 2).toInt() and 0xFF
            val lo = min(r, min(g, b))
            val hi = max(r, max(g, b))
            return lo >= WHITE_MIN && (hi - lo) <= WHITE_SPREAD
        }
    }

    /** Hasil pembacaan garis putih game: sudut (-180..180) dan panjang dari pusat bola putih sampai ujung garis (px frame). */
    class Result(val angleDeg: Float, val lengthPx: Float)

    /**
     * @param hintDeg sudut dari StickDetector (boleh null kalau stik tidak terbaca)
     * @return sudut hasil (-180..180) atau null kalau garis putih tidak cukup panjang/jelas
     */
    fun refine(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        cueX: Float,
        cueY: Float,
        cueRadius: Float,
        hintDeg: Float?
    ): Float? = refineDetailed(buf, width, height, rowStride, pixelStride, cueX, cueY, cueRadius, hintDeg)?.angleDeg

    /**
     * Sama seperti [refine] tetapi juga mengembalikan panjang garis putih. Ujung garis game = titik tabrakan
     * pertama menurut game (ghost ball), dipakai ShotGeometry untuk memastikan bola mana yang dikenai.
     */
    fun refineDetailed(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        cueX: Float,
        cueY: Float,
        cueRadius: Float,
        hintDeg: Float?
    ): Result? {
        if (width < 64 || height < 64 || cueRadius <= 0f) return null
        val frame = Frame(buf, width, height, rowStride, pixelStride)
        val cx = cueX.toDouble()
        val cy = cueY.toDouble()
        val r0 = max(cueRadius * 1.7f, 12f).toDouble()

        val bestDeg: Double
        if (hintDeg != null) {
            val found = bestInWindow(frame, cx, cy, r0, hintDeg.toDouble(), WINDOW_DEG, START_GAP_MAX)
            if (found.second < MIN_HITS_WITH_HINT) return null
            bestDeg = found.first
        } else {
            val n = (360.0 / GLOBAL_STEP_DEG).roundToInt()
            val gScores = IntArray(n)
            var gBest = 0
            for (i in 0 until n) {
                gScores[i] = scoreRay(frame, cx, cy, r0, -180.0 + i * GLOBAL_STEP_DEG)
                if (gScores[i] > gScores[gBest]) gBest = i
            }
            val gScore = gScores[gBest]
            if (gScore < MIN_HITS_GLOBAL) return null

            // Harus ada satu garis yang jelas menang; kalau ada pesaing kuat, jangan percaya.
            var second = 0
            for (i in 0 until n) {
                var diff = abs(i - gBest) * GLOBAL_STEP_DEG
                if (diff > 180.0) diff = 360.0 - diff
                if (diff > UNIQUE_EXCLUDE_DEG && gScores[i] > second) second = gScores[i]
            }
            if (second * 3 > gScore) return null

            val gDeg = -180.0 + gBest * GLOBAL_STEP_DEG
            val found = bestInWindow(frame, cx, cy, r0, gDeg, 1.5)
            bestDeg = found.first
        }

        var a = bestDeg
        while (a > 180.0) a -= 360.0
        while (a <= -180.0) a += 360.0
        // Panjang garis: jarak dari pusat bola putih sampai piksel putih terakhir yang menyambung.
        val startGap = if (hintDeg != null) START_GAP_MAX else GAP_LIMIT
        val end = scoreRayFull(frame, cx, cy, r0, a, startGap)
        val length = if (end.hits > 0) end.lastK + 1.0 else r0
        return Result(a.toFloat(), length.toFloat())
    }

    /** Cari sudut terbaik di sekitar centerDeg, lalu rata-ratakan puncaknya (bobot = skor). */
    private fun bestInWindow(
        frame: Frame,
        cx: Double,
        cy: Double,
        r0: Double,
        centerDeg: Double,
        halfWidthDeg: Double,
        startGapMax: Int = GAP_LIMIT
    ): Pair<Double, Int> {
        val n = (halfWidthDeg * 2.0 / FINE_STEP_DEG).roundToInt() + 1
        val degs = DoubleArray(n)
        val scores = IntArray(n)
        var bestI = 0
        for (i in 0 until n) {
            degs[i] = centerDeg - halfWidthDeg + i * FINE_STEP_DEG
            scores[i] = scoreRayFull(frame, cx, cy, r0, degs[i], startGapMax).hits
            if (scores[i] > scores[bestI]) bestI = i
        }
        val best = scores[bestI]
        if (best <= 0) return Pair(centerDeg, 0)

        var sumW = 0.0
        var sumD = 0.0
        for (i in 0 until n) {
            val close = abs(degs[i] - degs[bestI]) <= CENTROID_SPAN_DEG
            if (close && scores[i].toDouble() >= best * 0.9) {
                sumW += scores[i].toDouble()
                sumD += scores[i].toDouble() * degs[i]
            }
        }
        return Pair(sumD / sumW, best)
    }

    private class RayScore(val hits: Int, val lastK: Double)

    /** Jumlah piksel putih menyambung dari bola putih sepanjang sinar deg (toleransi 1 px ke samping). */
    private fun scoreRay(frame: Frame, cx: Double, cy: Double, r0: Double, deg: Double): Int =
        scoreRayFull(frame, cx, cy, r0, deg, GAP_LIMIT).hits

    /**
     * Seperti [scoreRay], tapi sebelum piksel putih PERTAMA sinar boleh kosong sampai [startGapMax] px
     * (awal garis game bisa tertutup garis overlay). Mengembalikan juga jarak (px dari pusat bola putih)
     * piksel putih terakhir yang menyambung.
     */
    private fun scoreRayFull(
        frame: Frame,
        cx: Double,
        cy: Double,
        r0: Double,
        deg: Double,
        startGapMax: Int
    ): RayScore {
        val t = Math.toRadians(deg)
        val c = cos(t)
        val s = sin(t)
        val nx = -s
        val ny = c
        val maxR = hypot(frame.width.toDouble(), frame.height.toDouble())
        var hits = 0
        var miss = 0
        var lastK = -1.0
        var k = r0
        while (k < maxR) {
            val x = cx + k * c
            val y = cy + k * s
            val xi = x.roundToInt()
            val yi = y.roundToInt()
            if (xi < 1 || yi < 1 || xi >= frame.width - 1 || yi >= frame.height - 1) break
            val hit = frame.isWhite(xi, yi) ||
                frame.isWhite((x + nx).roundToInt(), (y + ny).roundToInt()) ||
                frame.isWhite((x - nx).roundToInt(), (y - ny).roundToInt())
            if (hit) {
                hits++
                miss = 0
                lastK = k
            } else {
                miss++
                if (miss > (if (hits == 0) startGapMax else GAP_LIMIT)) break
            }
            k += 1.0
        }
        return RayScore(hits, lastK)
    }
}
