package com.poolpredictor2.vision

import java.nio.ByteBuffer
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Arah bidik dari stik biliar asli.
 * aimAngleDeg memakai konvensi yang sama dengan slider Angle: atan2(dy, dx) pada koordinat
 * layar (sumbu y ke bawah), 0 = ke kanan, 90 = ke bawah, rentang -180..180.
 */
data class StickState(
    val aimAngleDeg: Float,
    val votes: Int,
    val tipX: Float = 0f,
    val tipY: Float = 0f
)

/**
 * Deteksi stik biliar (kayu/krem-oranye) dan arah bidiknya.
 *
 * VERSI PERBAIKAN v3 - BALIK KE HISTOGRAM, BUKAN TIP 1 PIKSEL.
 * v2 gagal karena tip = 1 piksel terdekat cue. Pas cue nempel rel, tip keambil
 * rel yang warnanya mirip stik, sudut langsung ngaco 40-120 derajat (foto 1: -99.8).
 *
 * v3 ini:
 * 1. Voting histogram semua piksel stik (kayak v1 yang stabil) - rel yang nyebar kalah voting.
 * 2. Bobot jarak: piksel dekat cue bobot gede, jauh bobot kecil.
 * 3. Setelah dapet puncak, hanya piksel sejalur +-12 derajat dari puncak yang dipake
 *    buat rata-rata akhir, rel / bola oranye yang nyasar kebuang.
 * 4. Rata-rata pake vector cos/sin, aman di +-180, gak loncat ke 0.
 */
object StickDetector {

    private const val BALL_TABLE_FRACTION = 0.0145f
    private const val STEP = 2
    private const val BINS = 720              // 0,5 derajat per bin
    private const val MIN_VOTES = 25
    private const val INLIER_TOL_DEG = 12f

    // ---- Stik yang hanya terlihat sebagian (mis. stik keluar layar di bawah meja) ----
    // Jalur normal (MIN_VOTES) tidak berubah. Kalau suara puncak kurang dari MIN_VOTES, stik tetap
    // diterima hanya jika BERSIH: suara puncak >= PARTIAL_MIN_VOTES, >= 60% semua piksel warna-stik di
    // jendela sejalur dengan puncak, inlier >= PARTIAL_MIN_INLIERS, dan ujung stik dekat bola putih.
    private const val PARTIAL_MIN_VOTES = 8f
    private const val PARTIAL_CONCENTRATION = 0.6f
    private const val PARTIAL_MIN_INLIERS = 18
    private const val PARTIAL_MAX_TIP_BALLR = 3.0f

    fun detect(
        buf: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        cueX: Float,
        cueY: Float,
        tableLeft: Int,
        tableTop: Int,
        tableRight: Int,
        tableBottom: Int
    ): StickState? {
        val tableW = (tableRight - tableLeft).toFloat()
        if (tableW < 64f) return null

        val x0 = max(0, (tableLeft - 0.12f * tableW).toInt())
        val x1 = width
        val y0 = max(0, tableTop)
        val y1 = min(height, (tableBottom + 0.05f * tableW).toInt())

        val ballR = BALL_TABLE_FRACTION * tableW
        val minDist = 1.6f * ballR
        val maxDist = 1.3f * tableW

        // ---- Pass 1: histogram berbobot ----
        val counts = FloatArray(BINS)
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val idx = y * rowStride + x * pixelStride
                if (idx >= 0 && idx + 2 < buf.limit() && isStick(buf, idx)) {
                    val dx = x - cueX
                    val dy = y - cueY
                    val d = hypot(dx, dy)
                    if (d > minDist && d < maxDist) {
                        var ang = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                        if (ang >= 180f) ang -= 360f
                        var bin = ((ang + 180f) / 0.5f).toInt()
                        if (bin >= BINS) bin -= BINS
                        if (bin < 0) bin = 0
                        // Bobot jarak: dekat = 1.0, jauh mengecil. Biar ujung stik jauh gak ngalahin dekat.
                        val w = (1.0 / (1.0 + (d / (4f * ballR)).toDouble())).toFloat()
                        counts[bin] += w
                    }
                }
                x += STEP
            }
            y += STEP
        }

        // ---- Puncak histogram (jendela 5 bin, melingkar) ----
        var peak = -1
        var peakVotes = 0f
        for (i in 0 until BINS) {
            var s = 0f
            for (k in -2..2) s += counts[(i + k + BINS) % BINS]
            if (s > peakVotes) {
                peakVotes = s
                peak = i
            }
        }
        if (peak < 0 || peakVotes < PARTIAL_MIN_VOTES) return null
        val partial = peakVotes < MIN_VOTES
        if (partial) {
            var total = 0f
            for (i in 0 until BINS) total += counts[i]
            if (total <= 0f || peakVotes / total < PARTIAL_CONCENTRATION) return null
        }
        val peakCenter = peak * 0.5f - 180f + 0.25f

        // ---- Pass 2: hanya inlier sejalur +-12 deg dari puncak, rata-rata circular ----
        var sumCos = 0.0
        var sumSin = 0.0
        var sumWeight = 0.0
        var inliers = 0
        var tipX = 0f
        var tipY = 0f
        var tipDist = Float.MAX_VALUE

        y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val idx = y * rowStride + x * pixelStride
                if (idx >= 0 && idx + 2 < buf.limit() && isStick(buf, idx)) {
                    val dx = x - cueX
                    val dy = y - cueY
                    val d = hypot(dx, dy)
                    if (d > minDist && d < maxDist) {
                        val ang = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                        var diff = ang - peakCenter
                        while (diff > 180f) diff -= 360f
                        while (diff < -180f) diff += 360f
                        if (kotlin.math.abs(diff) <= INLIER_TOL_DEG) {
                            val w = 1.0 / (1.0 + (d / (4f * ballR)).toDouble())
                            val rad = Math.toRadians(ang.toDouble())
                            sumCos += w * cos(rad)
                            sumSin += w * sin(rad)
                            sumWeight += w
                            inliers++
                            // Tip buat debug: piksel inlier paling deket cue, bukan patokan sudut.
                            if (d < tipDist) {
                                tipDist = d
                                tipX = x.toFloat()
                                tipY = y.toFloat()
                            }
                        }
                    }
                }
                x += STEP
            }
            y += STEP
        }
        if (sumWeight <= 0.0) return null
        if (partial) {
            if (inliers < PARTIAL_MIN_INLIERS || tipDist > PARTIAL_MAX_TIP_BALLR * ballR) return null
        } else if (inliers < MIN_VOTES) {
            return null
        }

        val stickDirRad = atan2(sumSin / sumWeight, sumCos / sumWeight)
        var stickDir = Math.toDegrees(stickDirRad).toFloat()
        var aim = stickDir + 180f
        while (aim > 180f) aim -= 360f
        while (aim <= -180f) aim += 360f
        return StickState(aimAngleDeg = aim, votes = inliers, tipX = tipX, tipY = tipY)
    }

    /** Warna krem-oranye stik: r > g > b dengan rasio tertentu (membedakan dari bola dan rel). */
    private fun isStick(buf: ByteBuffer, idx: Int): Boolean {
        val r = buf.get(idx).toInt() and 0xFF
        val g = buf.get(idx + 1).toInt() and 0xFF
        val b = buf.get(idx + 2).toInt() and 0xFF
        if (r < 150 || r > 235) return false
        if (g * 100 < r * 66 || g * 100 > r * 88) return false
        if (b * 100 < r * 42 || b * 100 > r * 76) return false
        return true
    }
}
