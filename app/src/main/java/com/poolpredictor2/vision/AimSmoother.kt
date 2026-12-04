package com.poolpredictor2.vision

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Perhalus sudut bidik (derajat) supaya getaran mikro 1-2 px dari stik/bola tidak ikut menggoyang
 * garis pantul (error kecil di sudut dikali panjang garis = ujung garis loncat jauh).
 *
 * 1) Moving average melingkar (aman di sekitar +-180) dari [windowSize] sudut terakhir.
 * 2) Deadzone: output hanya pindah kalau rata-rata menyimpang lebih dari [deadzoneDeg] dari output
 *    sebelumnya; selain itu sudut sebelumnya dipakai terus.
 * 3) Lompatan besar (> [snapJumpDeg], pemain memang menggeser bidikan): buang riwayat dan langsung
 *    ikuti, supaya garis tidak terasa lambat saat dibidik.
 *
 * Hanya dipakai dari satu thread (thread capture).
 */
class AimSmoother(
    private val windowSize: Int = 5,
    private val deadzoneDeg: Float = 0.5f,
    private val snapJumpDeg: Float = 3.0f
) {
    private val sinBuf = FloatArray(windowSize)
    private val cosBuf = FloatArray(windowSize)
    private var count = 0
    private var head = 0
    private var output = Float.NaN

    /** Lupakan riwayat (bola putih pindah / bidikan hilang / giliran baru). */
    fun reset() {
        count = 0
        head = 0
        output = Float.NaN
    }

    /** Masukkan sudut baru (derajat), kembalikan sudut yang sudah diperhalus (-180..180). */
    fun push(angleDeg: Float): Float {
        if (!angleDeg.isFinite()) return angleDeg

        if (output.isNaN() || angleDiff(angleDeg, output) > snapJumpDeg) {
            // Awal bidikan atau lompatan besar: mulai bersih dari sudut ini.
            count = 0
            head = 0
            add(angleDeg)
            output = angleDeg
            return output
        }

        add(angleDeg)
        var sx = 0f
        var sy = 0f
        for (i in 0 until count) {
            sx += cosBuf[i]
            sy += sinBuf[i]
        }
        val mean = Math.toDegrees(atan2(sy.toDouble(), sx.toDouble())).toFloat()
        if (angleDiff(mean, output) > deadzoneDeg) output = mean
        return output
    }

    private fun add(angleDeg: Float) {
        val rad = Math.toRadians(angleDeg.toDouble())
        cosBuf[head] = cos(rad).toFloat()
        sinBuf[head] = sin(rad).toFloat()
        head = (head + 1) % windowSize
        if (count < windowSize) count++
    }

    /** Selisih mutlak dua sudut dalam derajat (0..180). */
    private fun angleDiff(a: Float, b: Float): Float {
        var d = a - b
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        return abs(d)
    }
}
