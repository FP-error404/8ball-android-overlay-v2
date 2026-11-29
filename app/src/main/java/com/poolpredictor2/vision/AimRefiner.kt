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
    private const val MIN_HITS_WITH_HINT = 60  // garis min ~60 px (skala capture) kalau ada sudut stik
    private const val MIN_HITS_GLOBAL = 100    // lebih ketat kalau tanpa sudut stik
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
    ): Float? {
        if (width < 64 || height < 64 || cueRadius <= 0f) return null
        val frame = Frame(buf, width, height, rowStride, pixelStride)
        val cx = cueX.toDouble()
        val cy = cueY.toDouble()
        val r0 = max(cueRadius * 1.7f, 12f).toDouble()

        val bestDeg: Double
        if (hintDeg != null) {
            val found = bestInWindow(frame, cx, cy, r0, hintDeg.toDouble(), WINDOW_DEG)
            if (found.second < MIN_HITS_WITH_HINT) return null
            bestDeg = found.first
        } else {
            var gDeg = 0.0
            var gScore = 0
            var d = -180.0
            while (d < 180.0) {
                val s = scoreRay(frame, cx, cy, r0, d)
                if (s > gScore) {
                    gScore = s
                    gDeg = d
                }
                d += GLOBAL_STEP_DEG
            }
            if (gScore < MIN_HITS_GLOBAL) return null
            val found = bestInWindow(frame, cx, cy, r0, gDeg, 1.5)
            bestDeg = found.first
        }

        var a = bestDeg
        while (a > 180.0) a -= 360.0
        while (a <= -180.0) a += 360.0
        return a.toFloat()
    }

    /** Cari sudut terbaik di sekitar centerDeg, lalu rata-ratakan puncaknya (bobot = skor). */
    private fun bestInWindow(
        frame: Frame,
        cx: Double,
        cy: Double,
        r0: Double,
        centerDeg: Double,
        halfWidthDeg: Double
    ): Pair<Double, Int> {
        val n = (halfWidthDeg * 2.0 / FINE_STEP_DEG).roundToInt() + 1
        val degs = DoubleArray(n)
        val scores = IntArray(n)
        var bestI = 0
        for (i in 0 until n) {
            degs[i] = centerDeg - halfWidthDeg + i * FINE_STEP_DEG
            scores[i] = scoreRay(frame, cx, cy, r0, degs[i])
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

    /** Jumlah piksel putih menyambung dari bola putih sepanjang sinar deg (toleransi 1 px ke samping). */
    private fun scoreRay(frame: Frame, cx: Double, cy: Double, r0: Double, deg: Double): Int {
        val t = Math.toRadians(deg)
        val c = cos(t)
        val s = sin(t)
        val nx = -s
        val ny = c
        val maxR = hypot(frame.width.toDouble(), frame.height.toDouble())
        var hits = 0
        var miss = 0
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
            } else {
                miss++
                if (miss > GAP_LIMIT) break
            }
            k += 1.0
        }
        return hits
    }
}
