package com.poolpredictor2.vision

import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Posisi bola putih dalam koordinat RELATIF frame (0..1).
 * radius dinyatakan relatif terhadap LEBAR frame.
 */
data class CueBallState(
    val x: Float,
    val y: Float,
    val radius: Float,
    val score: Float
)

/**
 * Hasil pelacakan bola putih dari posisi sebelumnya.
 * state  : posisi baru/ditahan, atau null jika bola tidak terlihat cukup.
 * occupied : true jika di posisi lama masih ada sesuatu (bola yang tertutup cincin/garis game),
 *            false jika sudah kosong (kain biru) berarti bola sudah pindah/hilang.
 */
data class CueTrack(
    val state: CueBallState?,
    val occupied: Boolean,
    /** true hanya jika piksel frame ini benar-benar mengobservasi posisi cue. */
    val isFresh: Boolean = false
)

/**
 * Deteksi dan pelacakan bola putih (cue ball) di dalam area meja.
 *
 * Kunci: bola putih berwarna KREM (r > b sekitar 15-70), sedangkan teks putih game,
 * garis, dan bagian putih bola belang berwarna putih netral (r ~ b). Dengan topeng krem,
 * bola belang dan teks tidak pernah menjadi kandidat.
 *
 * - acquire(): cari di seluruh meja (integral image + verifikasi tanpa warna jenuh).
 * - track(): cari di sekitar posisi terakhir dengan syarat lebih longgar, supaya bola yang
 *   sebagian tertutup cincin bidik game tetap terlacak. Jika tertutup terlalu banyak tetapi
 *   posisi lama masih terisi, pemanggil menahan posisi terakhir.
 *
 * Hanya membaca buffer; tidak mengubah apa pun.
 */
object CueBallDetector {

    // Radius bagian krem bola dan radius visual bola, relatif terhadap lebar meja
    private const val RADIUS_TABLE_FRACTION = 0.0122f
    private const val BALL_TABLE_FRACTION = 0.0145f

    private const val INNER_MIN = 0.45f
    private const val RING_MAX = 0.20f
    private const val COLORED_MAX = 0.06f
    private const val COLOR_SPREAD_MIN = 85
    private const val MAX_VERIFIED = 8
    private const val STEP = 2

    // Pelacakan
    private const val TRACK_REACH = 3.5f       // jangkauan jendela, kelipatan radius bola
    private const val FULL_VISIBLE = 0.60f     // >= ini dari luas krem ideal: posisi diperbarui
    private const val PARTIAL_VISIBLE = 0.15f  // >= ini: terlihat sebagian
    private const val MOVED_SHIFT = 0.8f       // pergeseran (kelipatan radius) yang dianggap bola bergerak
    private const val OCCUPIED_CLOTH_MAX = 0.45f

    /** Cari bola putih di seluruh area meja. */
    fun acquire(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        roiLeft: Int,
        roiTop: Int,
        roiRight: Int,
        roiBottom: Int
    ): CueBallState? {
        val l = max(0, roiLeft)
        val t = max(0, roiTop)
        val r = min(width, roiRight)
        val b = min(height, roiBottom)
        if (r - l < 64 || b - t < 64) return null

        val gw = (r - l) / STEP
        val gh = (b - t) / STEP

        // ---- Integral image dari mask krem ----
        val iw = gw + 1
        val integral = IntArray((gh + 1) * iw)
        for (gy in 0 until gh) {
            var rowSum = 0
            val y = t + gy * STEP
            for (gx in 0 until gw) {
                val x = l + gx * STEP
                if (isCream(buf, y * rowStride + x * pixelStride)) rowSum++
                integral[(gy + 1) * iw + (gx + 1)] = integral[gy * iw + (gx + 1)] + rowSum
            }
        }

        fun boxSum(y0: Int, x0: Int, side: Int): Int {
            val y1 = y0 + side
            val x1 = x0 + side
            return integral[y1 * iw + x1] - integral[y0 * iw + x1] -
                integral[y1 * iw + x0] + integral[y0 * iw + x0]
        }

        val tableW = (r - l).toFloat()
        val creamRadiusPx = RADIUS_TABLE_FRACTION * tableW
        val ballRadiusPx = BALL_TABLE_FRACTION * tableW
        val si = max(2, Math.round(1.4f * creamRadiusPx / STEP))
        val sm = max(si + 2, Math.round(2.2f * creamRadiusPx / STEP))
        val so = max(sm + 2, Math.round(3.4f * creamRadiusPx / STEP))
        val margin = so / 2
        if (gw <= so || gh <= so) return null

        val innerArea = (si * si).toFloat()
        val ringArea = (so * so - sm * sm).toFloat()

        // ---- Kandidat yang lolos skor cakram ----
        val candCx = ArrayList<Int>()
        val candCy = ArrayList<Int>()
        val candScore = ArrayList<Float>()
        for (cy in margin until gh - margin) {
            for (cx in margin until gw - margin) {
                val inner = boxSum(cy - si / 2, cx - si / 2, si) / innerArea
                if (inner < INNER_MIN) continue
                val wm = boxSum(cy - sm / 2, cx - sm / 2, sm)
                val wo = boxSum(cy - so / 2, cx - so / 2, so)
                val ring = (wo - wm) / ringArea
                if (ring > RING_MAX) continue
                candCx.add(cx)
                candCy.add(cy)
                candScore.add(inner - ring)
            }
        }
        if (candScore.isEmpty()) return null

        val order = candScore.indices.sortedByDescending { candScore[it] }

        // ---- Non-max suppression + verifikasi warna ----
        val minSep = 2f * ballRadiusPx
        val minSep2 = minSep * minSep
        val keptX = ArrayList<Int>()
        val keptY = ArrayList<Int>()
        val verifyR = Math.round(0.85f * ballRadiusPx)

        var bestRank = -1f
        var bestPx = -1
        var bestPy = -1
        var bestScore = 0f

        for (i in order) {
            val px = l + candCx[i] * STEP
            val py = t + candCy[i] * STEP
            var near = false
            for (k in keptX.indices) {
                val dx = (px - keptX[k]).toFloat()
                val dy = (py - keptY[k]).toFloat()
                if (dx * dx + dy * dy < minSep2) { near = true; break }
            }
            if (near) continue
            keptX.add(px)
            keptY.add(py)

            val colored = coloredFraction(buf, width, height, rowStride, pixelStride, px, py, verifyR)
            if (colored >= 0f && colored <= COLORED_MAX) {
                val rank = candScore[i] - 2f * colored
                if (rank > bestRank) {
                    bestRank = rank
                    bestPx = px
                    bestPy = py
                    bestScore = candScore[i]
                }
            }
            if (keptX.size >= MAX_VERIFIED) break
        }
        if (bestPx < 0) return null

        // ---- Haluskan: titik berat piksel krem di sekitar kandidat (piksel penuh) ----
        val win = Math.round(creamRadiusPx * 1.1f)
        var sumX = 0L
        var sumY = 0L
        var count = 0
        val y0 = max(t, bestPy - win)
        val y1 = min(b - 1, bestPy + win)
        val x0 = max(l, bestPx - win)
        val x1 = min(r - 1, bestPx + win)
        val win2 = win.toLong() * win
        for (y in y0..y1) {
            for (x in x0..x1) {
                val dx = (x - bestPx).toLong()
                val dy = (y - bestPy).toLong()
                if (dx * dx + dy * dy > win2) continue
                if (isCream(buf, y * rowStride + x * pixelStride)) {
                    sumX += x
                    sumY += y
                    count++
                }
            }
        }
        if (count < 10) return null

        return CueBallState(
            x = (sumX.toFloat() / count) / width,
            y = (sumY.toFloat() / count) / height,
            radius = creamRadiusPx / width,
            score = bestScore
        )
    }

    /** Lacak bola putih dari posisi terakhir (syarat longgar, jendela kecil). */
    fun track(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        last: CueBallState,
        tableLeft: Int,
        tableRight: Int,
        tableTop: Int,
        tableBottom: Int
    ): CueTrack {
        val tableW = (tableRight - tableLeft).toFloat()
        if (tableW < 64f) return CueTrack(null, false)
        val creamRadiusPx = RADIUS_TABLE_FRACTION * tableW
        val ballRadiusPx = BALL_TABLE_FRACTION * tableW
        val expected = 0.7f * Math.PI.toFloat() * creamRadiusPx * creamRadiusPx

        val lx = last.x * width
        val ly = last.y * height
        val reach = (TRACK_REACH * ballRadiusPx).toInt()
        // ROI tracking wajib tetap berada di dalam batas meja, bukan seluruh frame.
        val roiLeft = tableLeft.coerceIn(0, width - 1)
        val roiRight = tableRight.coerceIn(0, width - 1)
        val roiTop = tableTop.coerceIn(0, height - 1)
        val roiBottom = tableBottom.coerceIn(0, height - 1)
        if (roiRight <= roiLeft || roiBottom <= roiTop) return CueTrack(null, false)
        val x0 = max(roiLeft, (lx - reach).toInt())
        val x1 = min(roiRight, (lx + reach).toInt())
        val y0 = max(roiTop, (ly - reach).toInt())
        val y1 = min(roiBottom, (ly + reach).toInt())
        if (x1 <= x0 || y1 <= y0) return CueTrack(null, false)

        // Kumpulkan piksel krem di jendela
        val capacity = (x1 - x0 + 1) * (y1 - y0 + 1)
        val xs = IntArray(capacity)
        val ys = IntArray(capacity)
        var n = 0
        for (y in y0..y1) {
            for (x in x0..x1) {
                if (isCream(buf, y * rowStride + x * pixelStride)) {
                    xs[n] = x
                    ys[n] = y
                    n++
                }
            }
        }

        // Mean-shift: titik berat piksel krem dalam radius sekitar pusat
        var px = lx
        var py = ly
        var inCount = 0
        val rr = 1.2f * ballRadiusPx
        val rr2 = rr * rr
        for (iter in 0 until 4) {
            var sx = 0f
            var sy = 0f
            var c = 0
            for (i in 0 until n) {
                val dx = xs[i] - px
                val dy = ys[i] - py
                if (dx * dx + dy * dy <= rr2) {
                    sx += xs[i]
                    sy += ys[i]
                    c++
                }
            }
            inCount = c
            if (c == 0) break
            px = sx / c
            py = sy / c
        }

        // Apakah posisi lama masih terisi (bukan kain biru kosong)?
        val occupied = isOccupied(buf, width, height, rowStride, pixelStride, lx, ly, ballRadiusPx)

        val full = FULL_VISIBLE * expected
        val partial = PARTIAL_VISIBLE * expected
        val shift = Math.hypot((px - lx).toDouble(), (py - ly).toDouble()).toFloat()
        val score = min(1f, inCount / expected)
        val moved = CueBallState(px / width, py / height, creamRadiusPx / width, score)

        val state: CueBallState?
        val isFresh: Boolean
        when {
            inCount >= full -> { state = moved; isFresh = true }
            inCount >= partial && shift > MOVED_SHIFT * ballRadiusPx -> { state = moved; isFresh = true }
            inCount >= partial -> {
                state = last // tertutup sebagian dan tidak bergeser: posisi hanya di-hold
                isFresh = false
            }
            else -> { state = null; isFresh = false }
        }
        return CueTrack(state, occupied, isFresh)
    }

    private fun isOccupied(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        cx: Float,
        cy: Float,
        ballRadiusPx: Float
    ): Boolean {
        val rd = Math.round(0.85f * ballRadiusPx)
        val ix = Math.round(cx)
        val iy = Math.round(cy)
        if (ix - rd < 0 || iy - rd < 0 || ix + rd >= width || iy + rd >= height) return false
        var total = 0
        var cloth = 0
        val rd2 = rd * rd
        for (dy in -rd..rd) {
            for (dx in -rd..rd) {
                if (dx * dx + dy * dy > rd2) continue
                val idx = (iy + dy) * rowStride + (ix + dx) * pixelStride
                if (idx < 0 || idx + 2 >= buf.limit()) continue
                total++
                if (isCloth(buf, idx)) cloth++
            }
        }
        if (total == 0) return false
        return cloth.toFloat() / total < OCCUPIED_CLOTH_MAX
    }

    /** Pecahan piksel berwarna jenuh di dalam cakram. -1 jika cakram keluar dari frame. */
    private fun coloredFraction(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        cx: Int,
        cy: Int,
        rd: Int
    ): Float {
        if (cx - rd < 0 || cy - rd < 0 || cx + rd >= width || cy + rd >= height) return -1f
        var total = 0
        var colored = 0
        val rd2 = rd * rd
        for (dy in -rd..rd) {
            for (dx in -rd..rd) {
                if (dx * dx + dy * dy > rd2) continue
                val idx = (cy + dy) * rowStride + (cx + dx) * pixelStride
                if (idx < 0 || idx + 2 >= buf.limit()) continue
                val rr = buf.get(idx).toInt() and 0xFF
                val gg = buf.get(idx + 1).toInt() and 0xFF
                val bb = buf.get(idx + 2).toInt() and 0xFF
                total++
                if (max(rr, max(gg, bb)) - min(rr, min(gg, bb)) > COLOR_SPREAD_MIN) colored++
            }
        }
        return if (total == 0) -1f else colored.toFloat() / total
    }

    /** Krem bola putih: terang, g dekat r, dan b lebih rendah 14-70 dari r. */
    private fun isCream(buf: ByteBuffer, idx: Int): Boolean {
        if (idx < 0 || idx + 2 >= buf.limit()) return false
        val r = buf.get(idx).toInt() and 0xFF
        val g = buf.get(idx + 1).toInt() and 0xFF
        val b = buf.get(idx + 2).toInt() and 0xFF
        if (r < 200 || g < 190) return false
        if (g < r - 25) return false
        val d = r - b
        return d in 14..70
    }

    /** Kain biru meja (sama dengan TableDetector). */
    private fun isCloth(buf: ByteBuffer, idx: Int): Boolean {
        val r = buf.get(idx).toInt() and 0xFF
        val g = buf.get(idx + 1).toInt() and 0xFF
        val b = buf.get(idx + 2).toInt() and 0xFF
        return b >= 110 && (b - r) >= 50 && (g - r) >= 25 && b >= g
    }
}
