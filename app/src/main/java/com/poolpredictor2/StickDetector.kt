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
 * tipX/tipY = posisi ujung stik terdekat dari cue (piksel frame). 0,0 kalau tidak ketemu.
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
 * Perbaikan dari versi lama:
 * 1. Cari TIP dulu (piksel stik paling dekat cue) - tip yang paling akurat.
 * 2. Hanya piksel yang sejalur < 12 derajat dari arah cue->tip yang dihitung,
 *    rel meja / bola oranye / maroon yang warnanya mirip stik langsung dibuang.
 * 3. Bobot jarak: piksel dekat tip bobot gede, piksel jauh bobot kecil.
 * 4. Rata-rata sudut pake vector cos/sin, bukan rata-rata angka, jadi aman di +-180.
 *
 * Arah bidik = kebalikan arah stik (stik ada di belakang bola).
 * Hanya membaca buffer; tidak mengubah apa pun.
 */
object StickDetector {

    private const val BALL_TABLE_FRACTION = 0.0145f
    private const val STEP = 2
    private const val MIN_VOTES = 25
    private const val TIP_TOL_DEG = 12f
    private const val TIP_SEARCH_MAX = 0.45f // tip dicari maksimal 45% lebar meja dari cue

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

        // Area pencarian: dari sedikit di kiri meja sampai tepi kanan frame (stik bisa keluar
        // meja di sisi kanan), tanpa baris di atas meja agar ikon HUD tidak ikut terhitung.
        val x0 = max(0, (tableLeft - 0.12f * tableW).toInt())
        val x1 = width
        val y0 = max(0, tableTop)
        val y1 = min(height, (tableBottom + 0.05f * tableW).toInt())

        val ballR = BALL_TABLE_FRACTION * tableW
        val minDist = 1.6f * ballR
        val maxDist = 1.3f * tableW
        val tipMaxDist = TIP_SEARCH_MAX * tableW

        // ---- Pass 1: cari TIP, piksel stik paling dekat cue ----
        var tipX = 0f
        var tipY = 0f
        var tipDist = Float.MAX_VALUE
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val idx = y * rowStride + x * pixelStride
                if (idx >= 0 && idx + 2 < buf.limit() && isStick(buf, idx)) {
                    val dx = x - cueX
                    val dy = y - cueY
                    val d = hypot(dx, dy)
                    if (d > minDist && d < tipMaxDist && d < tipDist) {
                        tipDist = d
                        tipX = x.toFloat()
                        tipY = y.toFloat()
                    }
                }
                x += STEP
            }
            y += STEP
        }
        if (tipDist == Float.MAX_VALUE) return null

        // Arah cue -> tip, ini patokan utama. Semua piksel lain harus sejalur dengan ini.
        val tipDirRad = atan2((tipY - cueY).toDouble(), (tipX - cueX).toDouble())
        val tipDirDeg = Math.toDegrees(tipDirRad).toFloat()

        // ---- Pass 2: kumpulin hanya piksel sejalur, bobot jarak ----
        var sumCos = 0.0
        var sumSin = 0.0
        var sumWeight = 0.0
        var inliers = 0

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
                        var diff = ang - tipDirDeg
                        while (diff > 180f) diff -= 360f
                        while (diff < -180f) diff += 360f
                        if (kotlin.math.abs(diff) <= TIP_TOL_DEG) {
                            // Bobot: dekat tip = 1.0, jauh = mengecil. Biar rel / ujung stik jauh gak ngalahin tip.
                            val w = 1.0 / (1.0 + (d / (4f * ballR)).toDouble())
                            val rad = Math.toRadians(ang.toDouble())
                            sumCos += w * cos(rad)
                            sumSin += w * sin(rad)
                            sumWeight += w
                            inliers++
                        }
                    }
                }
                x += STEP
            }
            y += STEP
        }
        if (inliers < MIN_VOTES || sumWeight <= 0.0) return null

        // Rata-rata circular: aman di -180 / +180, gak loncat ke 0.
        val stickDirRad = atan2(sumSin / sumWeight, sumCos / sumWeight)
        var stickDir = Math.toDegrees(stickDirRad).toFloat()
        var aim = stickDir + 180f // arah bidik = berlawanan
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
