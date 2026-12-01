package com.poolpredictor2.vision

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Arah bola target menurut garis putih pendek bawaan game.
 *
 * @param angleDeg  sudut (derajat, konvensi layar: 0 = kanan, 90 = bawah)
 * @param lengthPx  panjang garis putih dari pusat bola (px frame)
 * @param rmsPx     simpangan hasil fit garis (px); makin kecil makin lurus/bersih
 */
data class TargetStub(
    val angleDeg: Float,
    val lengthPx: Float,
    val rmsPx: Float
)

/**
 * Membaca garis putih pendek yang digambar game dari tengah bola target ke arah bola itu akan
 * bergerak (bergaris tepi hitam, lebar inti sekitar 2-3 px, panjang sekitar 35-50 px).
 * Garis ini dihitung oleh mesin game, jadi jauh lebih akurat daripada arah hasil hitungan
 * ghost ball dari gambar: pada tembakan hampir lurus, selisih 1 px posisi bola saja menggeser
 * arah sekitar 2,6 derajat.
 *
 * Cara:
 * 1. Untuk tiap sudut di sekitar arah perkiraan (+-30 derajat), ukur panjang jalur piksel putih
 *    yang menyambung dari tepi bola (toleransi lateral +-3 px supaya tahan error pusat bola).
 * 2. Ambil sudut dengan jalur terpanjang. Wajib cukup panjang (>= 12 px di luar tepi bola) dan
 *    UNIK; kalau ada puncak lain yang sama panjang di sudut berbeda -> menyerah (null).
 * 3. Haluskan: tiap jarak r dari bola, cari titik tengah garis putih secara lateral, lalu fit garis
 *    lurus. Baris yang melebar (> 4 px, menyatu dengan putih lain) dibuang.
 *
 * Tidak tertipu garis putus-putus milik overlay sendiri: garis itu putus tiap 18 px, sedangkan
 * jalur wajib bersambung dari tepi bola.
 *
 * Hanya membaca buffer. Mengembalikan null kalau tidak yakin; pemanggil kembali ke hitungan ghost.
 */
object TargetStubDetector {

    private const val WHITE_MIN = 225          // kanal terendah (R,G,B) minimal segini
    private const val WHITE_SPREAD = 40        // selisih kanal tertinggi - terendah maksimal segini

    private const val WINDOW_DEG = 30.0        // jendela pencarian di sekitar arah perkiraan
    private const val STEP_DEG = 0.5
    private const val CORR = 3                 // toleransi lateral tes putih (px)
    private const val START_OFFSET = 3         // mulai dari tepi bola + sekian px
    private const val R_MAX = 64               // jarak maksimal dari pusat bola yang diperiksa
    private const val L_MIN = 12               // panjang jalur minimal (px) dari titik mulai
    private const val PLATEAU_FRAC = 0.9       // sudut dengan jalur >= 90% puncak dianggap satu puncak
    private const val UNIQ_EXCL_DEG = 8.0      // puncak lain di luar +-8 derajat = pesaing
    private const val UNIQ_FRAC = 0.85

    private const val FIT_HALF = 5             // lebar cari titik tengah garis (+-px)
    private const val MAX_SEG_WIDTH = 4        // segmen putih lebih lebar dari ini dibuang dari fit
    private const val MIN_FIT_POINTS = 8
    private const val MAX_RMS = 0.8f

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
            if (idx < 0 || idx + 2 >= buf.limit()) return false
            val r = buf.get(idx).toInt() and 0xFF
            val g = buf.get(idx + 1).toInt() and 0xFF
            val b = buf.get(idx + 2).toInt() and 0xFF
            val lo = min(r, min(g, b))
            val hi = max(r, max(g, b))
            return lo >= WHITE_MIN && (hi - lo) <= WHITE_SPREAD
        }
    }

    /**
     * @param cx,cy      pusat bola target (px frame)
     * @param ballR      radius bola (px frame)
     * @param priorDeg   arah perkiraan (hasil hitungan ghost), pusat jendela pencarian
     */
    fun detect(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        cx: Float,
        cy: Float,
        ballR: Float,
        priorDeg: Float
    ): TargetStub? {
        if (!cx.isFinite() || !cy.isFinite() || !priorDeg.isFinite() || ballR < 3f) return null
        val frame = Frame(buf, width, height, rowStride, pixelStride)
        val r0 = ballR.roundToInt() + START_OFFSET

        // ---- 1. panjang jalur putih untuk tiap sudut ----
        val n = (2 * WINDOW_DEG / STEP_DEG).roundToInt() + 1
        val angles = DoubleArray(n) { priorDeg - WINDOW_DEG + it * STEP_DEG }
        val runs = IntArray(n)
        var best = 0
        var bestIdx = 0
        for (i in 0 until n) {
            val len = runLength(frame, cx, cy, r0, Math.toRadians(angles[i]))
            runs[i] = len
            if (len > best) {
                best = len
                bestIdx = i
            }
        }
        if (best < L_MIN) return null

        // ---- 2. puncak: rata-rata sudut pada dataran puncak yang menyambung ----
        val plateauMin = best * PLATEAU_FRAC
        var lo = bestIdx
        while (lo - 1 >= 0 && runs[lo - 1] >= plateauMin) lo--
        var hi = bestIdx
        while (hi + 1 < n && runs[hi + 1] >= plateauMin) hi++
        var sum = 0.0
        for (i in lo..hi) sum += angles[i]
        val th0 = sum / (hi - lo + 1)

        // keunikan: puncak setinggi itu di sudut lain = ambigu
        for (i in 0 until n) {
            if (abs(angles[i] - th0) > UNIQ_EXCL_DEG && runs[i] >= UNIQ_FRAC * best) return null
        }

        // ---- 3. fit garis lurus: posisi lateral titik tengah garis putih tiap jarak r ----
        val a = Math.toRadians(th0)
        val dx = cos(a)
        val dy = sin(a)
        val nx = -dy
        val ny = dx
        var cnt = 0
        var sr = 0.0
        var sl = 0.0
        var srr = 0.0
        var srl = 0.0
        val rs = DoubleArray(best)
        val ls = DoubleArray(best)
        for (r in r0 until r0 + best) {
            var segSum = 0.0
            var segCnt = 0
            var segBestMean = 0.0
            var segBestWidth = 0
            var haveSeg = false
            var k = -FIT_HALF
            while (k <= FIT_HALF + 1) {
                val x = (cx + dx * r + nx * k).roundToInt()
                val y = (cy + dy * r + ny * k).roundToInt()
                val white = k <= FIT_HALF && frame.isWhite(x, y)
                if (white) {
                    segSum += k
                    segCnt++
                } else if (segCnt > 0) {
                    val mean = segSum / segCnt
                    if (!haveSeg || abs(mean) < abs(segBestMean)) {
                        segBestMean = mean
                        segBestWidth = segCnt
                        haveSeg = true
                    }
                    segSum = 0.0
                    segCnt = 0
                }
                k++
            }
            if (!haveSeg || segBestWidth > MAX_SEG_WIDTH) continue
            rs[cnt] = r.toDouble()
            ls[cnt] = segBestMean
            sr += r
            sl += segBestMean
            srr += r.toDouble() * r
            srl += r * segBestMean
            cnt++
        }
        if (cnt < MIN_FIT_POINTS) return null
        val denom = cnt * srr - sr * sr
        if (abs(denom) < 1e-9) return null
        val slope = (cnt * srl - sr * sl) / denom
        val icpt = (sl - slope * sr) / cnt
        var sse = 0.0
        for (i in 0 until cnt) {
            val e = icpt + slope * rs[i] - ls[i]
            sse += e * e
        }
        val rms = sqrt(sse / cnt).toFloat()
        if (rms > MAX_RMS) return null

        val angleDeg = th0 + Math.toDegrees(atan(slope))
        return TargetStub(angleDeg.toFloat(), (r0 + best).toFloat(), rms)
    }

    /** Panjang jalur putih menyambung (px) dari r0 sepanjang sudut [angRad]; putus 2 sampel = berakhir. */
    private fun runLength(f: Frame, cx: Float, cy: Float, r0: Int, angRad: Double): Int {
        val dx = cos(angRad)
        val dy = sin(angRad)
        val nx = -dy
        val ny = dx
        var miss = 0
        var lastOk = r0 - 1
        var r = r0
        while (r <= R_MAX) {
            var ok = false
            var k = -CORR
            while (k <= CORR) {
                val x = (cx + dx * r + nx * k).roundToInt()
                val y = (cy + dy * r + ny * k).roundToInt()
                if (f.isWhite(x, y)) {
                    ok = true
                    break
                }
                k++
            }
            if (ok) {
                miss = 0
                lastOk = r
            } else {
                miss++
                if (miss >= 2) break
            }
            r++
        }
        return if (lastOk >= r0) lastOk - r0 + 1 else 0
    }
}
